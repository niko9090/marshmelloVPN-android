package io.github.niko9090.marshmellovpn.data

import io.github.niko9090.marshmellovpn.core.AccountSession
import io.github.niko9090.marshmellovpn.core.AccountVault
import io.github.niko9090.marshmellovpn.core.DeviceNames
import io.github.niko9090.marshmellovpn.core.ImportKind
import io.github.niko9090.marshmellovpn.core.ImportSummary
import io.github.niko9090.marshmellovpn.core.OldRegistration
import io.github.niko9090.marshmellovpn.core.PcList
import io.github.niko9090.marshmellovpn.core.RdpmConfigFile
import io.github.niko9090.marshmellovpn.core.ServerUrl
import io.github.niko9090.marshmellovpn.core.SyncClient
import io.github.niko9090.marshmellovpn.core.SyncCrypto
import io.github.niko9090.marshmellovpn.core.SyncErrorText
import io.github.niko9090.marshmellovpn.core.SyncServerException
import io.github.niko9090.marshmellovpn.core.SyncUnreachableException
import io.github.niko9090.marshmellovpn.core.VpnProfile
import io.github.niko9090.marshmellovpn.core.WireGuardKeys

/** Cosa scrive l'utente (o il file di configurazione) per entrare. */
data class SignInRequest(
    val serverUrl: String,
    val username: String,
    val password: String,
    val phoneName: String,
    val register: Boolean = false,
    val registrationCode: String? = null,
    /** L'indirizzo interno del server (dal file): solo ripiego con la VPN accesa, mai salvato come principale. */
    val serverUrlInside: String = "",
)

/** Esito dell'importazione di un file di configurazione. */
sealed interface ImportResult {
    /** Il telefono è pronto (account e VPN, oppure solo VPN da un .conf). */
    data class Ready(val message: String) : ImportResult

    /** Il file dice solo dove e come registrarsi: si riempie il modulo e l'utente completa. */
    data class Prefill(val serverUrl: String, val registrationCode: String, val username: String, val message: String) : ImportResult
}

/**
 * Il nome scelto per il telefono c'è già nell'account con un'altra chiave (un altro dispositivo): il server lo
 * sostituirebbe in silenzio, quindi ci si ferma e si propone [suggestion], il primo nome libero.
 */
class NameTakenException(val wanted: String, val suggestion: String) : IllegalStateException(
    "Nel tuo account c'è già un dispositivo che si chiama «$wanted». Ti propongo «$suggestion»: cambialo se vuoi e " +
        "riprova. Se «$wanted» è proprio questo telefono reinstallato, toglilo prima dalla rete da un PC.",
)

/**
 * Accesso, registrazione, importazione, cambio account e uscita. Le chiavi WireGuard nascono sul telefono: al server va
 * solo la pubblica. Tutto bloccante: si chiama fuori dal thread principale. Gli errori sono eccezioni con testo italiano.
 */
class Accounts(private val store: Store, private val session: AccountSession) {

    /**
     * Accede (registrandosi prima se chiesto), registra il telefono nella VPN con chiavi nuove e salva tutto.
     * @throws NameTakenException se il nome è di un altro dispositivo dell'account.
     */
    fun signIn(req: SignInRequest) {
        val name = req.phoneName.trim()
        require(DeviceNames.isValid(name)) { "Nome del telefono non valido: lettere senza accenti, numeri, spazi, - _ . (al massimo 64)." }
        require(req.username.isNotBlank()) { "Scrivi il nome utente." }
        require(req.password.isNotEmpty()) { "Scrivi la password." }
        // Si entra solo con l'indirizzo «https://»: password e segreto di accesso non viaggiano mai in chiaro (N1-bis).
        val url = ServerUrl.requireHttps(req.serverUrl)
        // L'indirizzo interno arriva dal file (anche passando dal modulo riempito dal file, se il server è lo stesso).
        val insideText = req.serverUrlInside.ifBlank {
            if (store.setupServerHint.isNotBlank() && sameServer(store.setupServerHint, url)) store.setupInsideHint else ""
        }
        val inside = insideText.takeIf { it.isNotBlank() }?.let { runCatching { ServerUrl.requireAllowed(it) }.getOrNull() }
            ?.takeIf { it != url } ?: ""
        // Senza file, per lo stesso server del profilo di adesso, il ripiego è l'indirizzo di base nel tunnel (10.66.0.1).
        // Si salva solo quello del file: quello di base si ricava ogni volta dal profilo.
        val fallback = PcList.signInFallback(inside, store.serverUrl, url, store.profile)
        try {
            signInVia(SyncClient(url), req, name, url, inside)
        } catch (e: SyncUnreachableException) {
            // Da casa l'indirizzo pubblico può non rispondere (router senza «hairpin NAT»): con la VPN accesa si passa
            // dall'indirizzo interno, ma come principale si salva sempre quello pubblico.
            if (!e.nothingSent() || fallback.isEmpty() || !SyncClient.insideUsable(fallback)) throw e
            signInVia(SyncClient(fallback), req, name, url, inside)
        }
    }

    private fun sameServer(a: String, b: String): Boolean =
        runCatching { ServerUrl.normalize(a) == ServerUrl.normalize(b) }.getOrDefault(false)

    private fun signInVia(client: SyncClient, req: SignInRequest, name: String, url: String, inside: String) {
        val user = req.username.trim()
        val secret = SyncCrypto.authSecret(req.username, req.password)
        if (req.register) {
            try {
                client.register(user, secret, req.registrationCode?.trim()?.takeIf { it.isNotEmpty() })
            } catch (e: SyncServerException) {
                // Secondo tentativo dopo un nome del telefono già usato: l'account c'è già, con questa stessa password.
                if (e.code != "account_exists") throw e
                val token = try {
                    client.login(user, secret, name)
                } catch (_: SyncServerException) {
                    throw e
                }
                registerPhone(client, token, url, inside, user, req.password, name)
                return
            }
        }
        val token = client.login(user, secret, name)
        registerPhone(client, token, url, inside, user, req.password, name)
    }

    private fun registerPhone(client: SyncClient, token: String, url: String, inside: String, user: String, password: String, name: String) {
        // Il server, con lo stesso nome e una chiave nuova, sostituisce la chiave del dispositivo che c'è già: prima si guarda.
        val devices = client.listDevices(token)
        val clash = devices.firstOrNull { it.name.equals(name, ignoreCase = true) }
        if (clash != null && clash.publicKey != currentPublicKey()) {
            runCatching { client.logout(token) }
            throw NameTakenException(name, DeviceNames.freeName(name, devices.map { it.name }))
        }
        val keys = WireGuardKeys.generate()
        val grant = client.requestVpnDevice(token, name, keys.publicKey)
        store.savePrivateKey(keys.privateKey)
        store.profile = VpnProfile(deviceName = name).withGrant(grant)
        store.saveAccount(url, user, password, token, inside)
        store.setupServerHint = ""
        store.setupInsideHint = ""
        store.setupCodeHint = null
        session.forget()
    }

    /** Di nuovo l'accesso con una password nuova (il server ha rifiutato quella salvata). Il profilo VPN resta. */
    fun signInAgain(password: String) {
        require(password.isNotEmpty()) { "Scrivi la password." }
        val url = ServerUrl.requireHttps(store.serverUrl)
        val user = store.username
        val name = store.profile?.deviceName ?: "Telefono"
        val inside = store.serverUrlInside
        // Lo stesso server del profilo: senza file il ripiego è l'indirizzo di base nel tunnel.
        val fallback = store.insideFallback
        val secret = SyncCrypto.authSecret(user, password)
        val token = try {
            SyncClient(url).login(user, secret, name)
        } catch (e: SyncUnreachableException) {
            if (!e.nothingSent() || fallback.isBlank() || !SyncClient.insideUsable(fallback)) throw e
            SyncClient(fallback).login(user, secret, name)
        }
        store.saveAccount(url, user, password, token, inside)
        session.forget()
    }

    /** La chiave pubblica del telefono oggi (null se non c'è una chiave salvata). */
    private fun currentPublicKey(): String? =
        store.privateKey()?.let { runCatching { WireGuardKeys.publicKeyFromPrivate(it) }.getOrNull() }

    /**
     * Legge un file di configurazione senza toccare niente: il riassunto da far confermare all'utente (C1).
     * @throws IllegalArgumentException se il file non è valido.
     */
    fun preview(text: String): ImportSummary = ImportSummary.of(RdpmConfigFile.parse(text))

    /**
     * Applica un .rdpmconfig (o un .conf WireGuard) già confermato dall'utente. Con un .conf e un account presente,
     * se [leaveAccount] è vero toglie prima il telefono dall'account (se il server non risponde l'account si dimentica
     * lo stesso e lo si dice).
     */
    fun import(text: String, phoneName: String, leaveAccount: Boolean = true): ImportResult {
        val file = RdpmConfigFile.parse(text)
        val vpn = file.vpn
        if (ImportSummary.of(file).kind == ImportKind.VpnOnly && vpn != null) {
            val name = DeviceNames.safeName(phoneName)
            var warning = ""
            val oldUser = store.username
            if (leaveAccount && store.signedIn && store.profile?.manual == false) {
                try {
                    removeFromServer()
                } catch (e: Exception) {
                    warning = " Il telefono è rimasto nell'account «$oldUser» (${SyncErrorText.explain(e)}): toglilo da un PC."
                }
                store.clearAccount()
                session.forget()
            }
            store.savePrivateKey(vpn.privateKey)
            store.profile = VpnProfile(
                deviceName = name,
                address = vpn.address,
                endpoint = vpn.endpoint,
                lanEndpoint = vpn.lanEndpoint,
                serverPublicKey = vpn.serverPublicKey,
                dns = vpn.dns,
                allowedIPs = vpn.effectiveAllowedIPs,
                persistentKeepalive = vpn.keepalive,
                manual = true,
                relay = vpn.relay,
            )
            return ImportResult.Ready("Profilo WireGuard importato. Senza account la plancia dei PC e i file non ci sono.$warning")
        }
        // Principale: il primo indirizzo permesso (quello pubblico «https://» se c'è); se nessuno lo è, si dice perché.
        // L'interno resta solo come ripiego con la VPN accesa.
        val allowed = file.serverCandidates().filter { runCatching { ServerUrl.requireAllowed(it) }.isSuccess }
        if (allowed.isEmpty()) file.serverCandidates().firstOrNull()?.let { ServerUrl.requireAllowed(it) }
        val server = allowed.firstOrNull { ServerUrl.normalize(it).startsWith("https://") } ?: allowed.firstOrNull()
            ?: throw IllegalArgumentException("Nel file manca l'indirizzo del server.")
        val inside = file.serverUrlInside.takeIf { it.isNotEmpty() && it in allowed && it != server } ?: ""
        if (file.hasAccount) {
            // Con un account già presente è un cambio di account: il telefono si toglie anche dal vecchio.
            val hadAccount = store.signedIn && store.profile?.manual == false
            val enter: (SignInRequest) -> String? = { req -> if (hadAccount) changeAccount(req) else { signIn(req); null } }
            val req = SignInRequest(server, file.username, file.password, phoneName, serverUrlInside = inside)
            val warning = try {
                enter(req)
            } catch (e: SyncServerException) {
                // Account non ancora creato ma il file ha il codice: mi registro e riprovo.
                if (e.code != "invalid_credentials" || file.registrationCode.isEmpty()) throw e
                enter(req.copy(register = true, registrationCode = file.registrationCode))
            }
            return ImportResult.Ready(warning ?: "Fatto: account «${file.username}» e VPN pronti.")
        }
        store.setupServerHint = server
        store.setupInsideHint = inside
        store.setupCodeHint = file.registrationCode
        val message = if (file.registrationCode.isNotEmpty()) "Il file contiene il codice di registrazione: scegli nome utente e password e premi «Registrati»."
        else "Il file dice qual è il server: accedi con il tuo account."
        return ImportResult.Prefill(server, file.registrationCode, file.username, message)
    }

    /**
     * Cambia account: chiavi nuove e registrazione nel nuovo account; poi, se si riesce, toglie il telefono dal vecchio.
     * Con lo stesso account (per esempio lo stesso file importato di nuovo) e un altro nome del telefono toglie la
     * registrazione vecchia, che altrimenti resterebbe come dispositivo fantasma. Restituisce un avviso se è rimasta.
     */
    fun changeAccount(req: SignInRequest): String? {
        val old = OldAccount(store.serverUrl, store.serverUrlInside, store.username, store.password(), store.token(), store.profile?.deviceName)
        signIn(req)
        val oldName = old.name ?: return null
        if (old.url.isEmpty()) return null
        if (ServerUrl.normalize(old.url) == ServerUrl.normalize(req.serverUrl) && SyncCrypto.normalizeUser(old.user) == SyncCrypto.normalizeUser(req.username)) {
            // Stesso account: la sessione è già quella nuova (signIn ha salvato il token), niente uscita dall'account.
            val newName = store.profile?.deviceName ?: req.phoneName.trim()
            return OldRegistration.removeAfterRename(session, oldName, newName)
        }
        return try {
            val oldSession = AccountSession(old, { oldName })
            oldSession.call { c, t -> c.deleteDevice(t, oldName) }
            runCatching { oldSession.call { c, t -> c.logout(t) } }
            null
        } catch (e: SyncServerException) {
            if (e.status == 404) null else "Il telefono è rimasto anche nel vecchio account «${old.user}» (${SyncErrorText.explain(e)}): toglilo da un PC."
        } catch (e: Exception) {
            "Il telefono è rimasto anche nel vecchio account «${old.user}» (${SyncErrorText.explain(e)}): toglilo da un PC."
        }
    }

    /**
     * «Registra di nuovo»: il telefono era stato tolto dalla rete da un PC. Chiavi nuove, stesso account, il nome salvato
     * (o il primo libero se intanto qualcuno l'ha preso). Restituisce il nome con cui è registrato.
     */
    fun registerAgain(): String {
        val profile = store.profile ?: throw IllegalStateException("Il telefono non è registrato.")
        check(store.signedIn && !profile.manual) { "Serve un account per registrare il telefono." }
        val keys = WireGuardKeys.generate()
        var name = profile.deviceName
        val grant = session.call { c, t ->
            name = DeviceNames.freeName(profile.deviceName, c.listDevices(t).map { it.name })
            // L'indirizzo di prima: il server (rdpm-sync 1.4.0) lo ridà se è ancora libero; uno più vecchio lo ignora.
            c.requestVpnDevice(t, name, keys.publicKey, profile.shortAddress)
        }
        val updated = VpnProfile(deviceName = name).withGrant(grant)
        store.savePrivateKey(keys.privateKey)
        store.profile = updated
        return updated.deviceName
    }

    /** Toglie il telefono dalla rete sul server. Lancia l'eccezione se non ci riesce (404 va bene). */
    fun removeFromServer() {
        val name = store.profile?.deviceName ?: return
        if (!store.signedIn || store.profile?.manual == true) return
        try {
            session.call { c, t -> c.deleteDevice(t, name) }
        } catch (e: SyncServerException) {
            if (e.status != 404) throw e
        }
        runCatching { session.call { c, t -> c.logout(t) } }
    }

    /** Rinomina il telefono (sul server se c'è un account, poi nel profilo). */
    fun renamePhone(newName: String): String {
        val name = newName.trim()
        require(DeviceNames.isValid(name)) { "Nome non valido: lettere senza accenti, numeri, spazi, - _ . (al massimo 64)." }
        val profile = store.profile ?: throw IllegalStateException("Il telefono non è registrato.")
        val final = if (store.signedIn && !profile.manual) session.call { c, t -> c.renameDevice(t, profile.deviceName, name) } else name
        store.profile = profile.copy(deviceName = final)
        return final
    }

    fun forgetEverything() {
        session.forget()
        store.clearAll()
    }

    private class OldAccount(
        val url: String,
        val inside: String,
        val user: String,
        private val pass: String?,
        private var tok: String?,
        val name: String?,
    ) : AccountVault {
        override val serverUrl: String get() = url
        override val serverUrlInside: String get() = inside
        override val username: String get() = user
        override fun password(): String? = pass
        override fun token(): String? = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }
}
