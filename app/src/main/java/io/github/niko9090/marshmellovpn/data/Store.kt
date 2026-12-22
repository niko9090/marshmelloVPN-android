package io.github.niko9090.marshmellovpn.data

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import io.github.niko9090.marshmellovpn.core.AccountVault
import io.github.niko9090.marshmellovpn.core.FileParts
import io.github.niko9090.marshmellovpn.core.FollowList
import io.github.niko9090.marshmellovpn.core.KeyRead
import io.github.niko9090.marshmellovpn.core.KnownPeers
import io.github.niko9090.marshmellovpn.core.PcList
import io.github.niko9090.marshmellovpn.core.ReceivedTexts
import io.github.niko9090.marshmellovpn.core.TransferRecord
import io.github.niko9090.marshmellovpn.core.VpnProfile
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Un testo arrivato da un altro PC, già scaricato: una riga della chat «Messaggi ricevuti». */
@Serializable
data class PendingText(val id: String, val from: String, val text: String, val receivedEpochMs: Long)

/** Un file in arrivo già annunciato (serve alla notifica per ritrovarlo). */
@Serializable
data class PendingFile(val id: String, val from: String, val fileName: String, val size: Long)

/**
 * Tutto ciò che l'app salva: impostazioni in chiaro e, cifrati con il Keystore ([SecretBox]), password, token e chiave
 * privata. Un solo file di preferenze privato dell'app (il backup è spento: i segreti valgono solo su questo telefono).
 */
class Store(context: Context, private val box: SecretBox = SecretBox()) : AccountVault {
    private val prefs: SharedPreferences = context.getSharedPreferences("marshmellovpn", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    // ---------- account ----------

    override val serverUrl: String get() = prefs.getString(K_SERVER, "") ?: ""
    override val username: String get() = prefs.getString(K_USER, "") ?: ""

    /** Indirizzo «http://» del server dentro il tunnel (dal file di configurazione): solo ripiego con la VPN accesa. */
    override val serverUrlInside: String get() = prefs.getString(K_SERVER_INSIDE, "") ?: ""

    /** Senza indirizzo interno dal file, quello di base dentro il tunnel del profilo (http://10.66.0.1:8787). */
    override val insideFallback: String get() = serverUrlInside.ifBlank { PcList.insideFallback("", profile) }

    override fun password(): String? = box.decrypt(prefs.getString(K_PASSWORD, null))

    override fun token(): String? = box.decrypt(prefs.getString(K_TOKEN, null))

    override fun saveToken(token: String?) {
        prefs.edit().putString(K_TOKEN, token?.let { box.encrypt(it) }).apply()
    }

    val signedIn: Boolean get() = username.isNotEmpty() && serverUrl.isNotEmpty() && prefs.contains(K_PASSWORD)

    fun saveAccount(serverUrl: String, username: String, password: String, token: String?, serverUrlInside: String = "") {
        prefs.edit()
            .putString(K_SERVER, serverUrl)
            .putString(K_SERVER_INSIDE, serverUrlInside)
            .putString(K_USER, username)
            .putString(K_PASSWORD, box.encrypt(password))
            .putString(K_TOKEN, token?.let { box.encrypt(it) })
            .putBoolean(K_NEEDS_SIGN_IN, false)
            .apply()
    }

    /** Gettone casuale che solo le notifiche dell'app conoscono (le azioni da fuori senza gettone si ignorano). */
    val notificationToken: String
        get() = prefs.getString(K_NOTIFICATION_TOKEN, null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString(K_NOTIFICATION_TOKEN, it).apply()
        }

    /** Il server ha rifiutato la password salvata: serve di nuovo l'accesso. */
    var needsSignIn: Boolean
        get() = prefs.getBoolean(K_NEEDS_SIGN_IN, false)
        set(value) = prefs.edit().putBoolean(K_NEEDS_SIGN_IN, value).apply()

    /** Perché serve di nuovo l'accesso (per esempio «La password dell'account è cambiata…»). */
    var signInReason: String
        get() = prefs.getString(K_SIGN_IN_REASON, "") ?: ""
        set(value) = prefs.edit().putString(K_SIGN_IN_REASON, value).apply()

    fun clearAccount() {
        prefs.edit().remove(K_SERVER).remove(K_SERVER_INSIDE).remove(K_USER).remove(K_PASSWORD).remove(K_TOKEN).remove(K_NEEDS_SIGN_IN).remove(K_SIGN_IN_REASON).apply()
    }

    // ---------- profilo VPN ----------

    var profile: VpnProfile?
        get() = prefs.getString(K_PROFILE, null)?.let { runCatching { json.decodeFromString(VpnProfile.serializer(), it) }.getOrNull() }
        set(value) = prefs.edit().putString(K_PROFILE, value?.let { json.encodeToString(VpnProfile.serializer(), it) }).apply()

    fun privateKey(): String? = box.decrypt(prefs.getString(K_PRIVATE_KEY, null))

    /** La chiave privata distinguendo «non c'è» da «c'è ma adesso il Keystore non la legge» (si riprova). */
    fun readPrivateKey(): KeyRead = KeyRead.from(prefs.getString(K_PRIVATE_KEY, null)) { box.decryptOrThrow(it) }

    @SuppressLint("ApplySharedPref") // la chiave privata deve essere scritta subito
    fun savePrivateKey(key: String?) {
        prefs.edit().putString(K_PRIVATE_KEY, key?.let { box.encrypt(it) }).commit()
    }

    /** C'è una chiave salvata (senza decifrarla: niente Keystore sul thread principale). */
    val hasPrivateKey: Boolean get() = prefs.contains(K_PRIVATE_KEY)

    /** Il profilo è pronto per accendere il tunnel. */
    val setupComplete: Boolean get() = profile?.isComplete(hasPrivateKey) == true

    // ---------- impostazioni ----------

    /** L'utente vuole la VPN accesa (per riaccenderla all'avvio del telefono e dopo un aggiornamento). */
    var vpnWanted: Boolean
        get() = prefs.getBoolean(K_VPN_WANTED, false)
        set(value) = prefs.edit().putBoolean(K_VPN_WANTED, value).apply()

    var exitWanted: Boolean
        get() = prefs.getBoolean(K_EXIT, false)
        set(value) = prefs.edit().putBoolean(K_EXIT, value).apply()

    /** «Scambio automatico con Tailscale»: «Collega» spegne Tailscale, «Scollega» lo riaccende (acceso di base). */
    var tailscaleSwap: Boolean
        get() = prefs.getBoolean(K_TAILSCALE_SWAP, true)
        set(value) = prefs.edit().putBoolean(K_TAILSCALE_SWAP, value).apply()

    /**
     * «Collegamento: sempre via HTTPS»: si salta WireGuard in UDP e si usa subito il relay (spento di base: «automatico»).
     * Serve sulle reti che bloccano WireGuard dopo qualche minuto invece che subito, e per le prove.
     */
    var relayAlways: Boolean
        get() = prefs.getBoolean(K_RELAY_ALWAYS, false)
        set(value) = prefs.edit().putBoolean(K_RELAY_ALWAYS, value).apply()

    /** Il riquadro della batteria nella plancia è stato chiuso con «Non ora» ([io.github.niko9090.marshmellovpn.core.PhoneTips]). */
    var batteryTipDone: Boolean
        get() = prefs.getBoolean(K_TIP_BATTERY, false)
        set(value) = prefs.edit().putBoolean(K_TIP_BATTERY, value).apply()

    /** Il riquadro di «VPN sempre attiva» è stato chiuso (con «Non ora» o aprendo le impostazioni). */
    var alwaysOnTipDone: Boolean
        get() = prefs.getBoolean(K_TIP_ALWAYS_ON, false)
        set(value) = prefs.edit().putBoolean(K_TIP_ALWAYS_ON, value).apply()

    /** Tailscale l'abbiamo spento noi con «Collega»: va riacceso al prossimo «Scollega». */
    var tailscalePaused: Boolean
        get() = prefs.getBoolean(K_TAILSCALE_PAUSED, false)
        set(value) = prefs.edit().putBoolean(K_TAILSCALE_PAUSED, value).apply()

    /** Ultimo server e codice proposti (dal file di configurazione), per il primo avvio. */
    var setupServerHint: String
        get() = prefs.getString(K_HINT_SERVER, "") ?: ""
        set(value) = prefs.edit().putString(K_HINT_SERVER, value).apply()

    /** L'indirizzo interno del file che ha riempito il modulo (va salvato con l'account se si usa quel server). */
    var setupInsideHint: String
        get() = prefs.getString(K_HINT_INSIDE, "") ?: ""
        set(value) = prefs.edit().putString(K_HINT_INSIDE, value).apply()

    var setupCodeHint: String?
        get() = box.decrypt(prefs.getString(K_HINT_CODE, null))
        set(value) = prefs.edit().putString(K_HINT_CODE, value?.takeIf { it.isNotEmpty() }?.let { box.encrypt(it) }).apply()

    // ---------- PC seguiti e conosciuti ----------

    fun followList(): FollowList = FollowList.fromLines(prefs.getString(K_FOLLOW, ""))

    fun saveFollowList(list: FollowList) = prefs.edit().putString(K_FOLLOW, list.toLines()).apply()

    fun knownPeers(): KnownPeers = KnownPeers.fromJson(prefs.getString(K_KNOWN, null))

    fun saveKnownPeers(peers: KnownPeers) = prefs.edit().putString(K_KNOWN, peers.toJson()).apply()

    // ---------- in arrivo ----------

    /** I testi ricevuti: restano nella chat «Messaggi ricevuti» finché non li si toglie (vedi [ReceivedTexts]). */
    fun pendingTexts(): List<PendingText> = readList(K_TEXTS, PendingText.serializer())

    fun savePendingTexts(list: List<PendingText>) = writeList(K_TEXTS, PendingText.serializer(), list.takeLast(ReceivedTexts.MAX))

    /** Fino a quando i testi ricevuti sono già stati visti: l'ultima volta che la chat è stata aperta. */
    var textsSeenUpToMs: Long
        get() = prefs.getLong(K_TEXTS_SEEN, 0)
        set(value) = prefs.edit().putLong(K_TEXTS_SEEN, value).apply()

    fun pendingFiles(): List<PendingFile> = readList(K_FILES, PendingFile.serializer())

    /** I trasferimenti a pezzi non finiti (invio e ricezione): ripartono dopo un riavvio. */
    fun transferRecords(): List<TransferRecord> = readList(K_TRANSFERS, TransferRecord.serializer())

    fun saveTransferRecords(list: List<TransferRecord>) = writeList(K_TRANSFERS, TransferRecord.serializer(), list)

    /** Quanti pezzi di un file viaggiano insieme (da 1 a 8, di base 4). */
    var parallelParts: Int
        get() = FileParts.parallel(prefs.getInt(K_PARALLEL, FileParts.DEFAULT_PARALLEL))
        set(value) = prefs.edit().putInt(K_PARALLEL, FileParts.parallel(value)).apply()

    fun savePendingFiles(list: List<PendingFile>) = writeList(K_FILES, PendingFile.serializer(), list.takeLast(50))

    private fun <T> readList(key: String, serializer: kotlinx.serialization.KSerializer<T>): List<T> =
        prefs.getString(key, null)?.let { runCatching { json.decodeFromString(ListSerializer(serializer), it) }.getOrNull() } ?: emptyList()

    private fun <T> writeList(key: String, serializer: kotlinx.serialization.KSerializer<T>, list: List<T>) =
        prefs.edit().putString(key, json.encodeToString(ListSerializer(serializer), list)).apply()

    // ---------- aggiornamenti ----------

    /** La versione che si sta installando e le sue note: alla riapertura si dice «Fatto!». */
    var updatingTo: String?
        get() = prefs.getString(K_UPDATING_TO, null)
        set(value) = prefs.edit().putString(K_UPDATING_TO, value).apply()

    var updateNotes: String
        get() = prefs.getString(K_UPDATE_NOTES, "") ?: ""
        set(value) = prefs.edit().putString(K_UPDATE_NOTES, value).apply()

    /** «Aggiorna marshmelloVPN» chiesto da un altro dispositivo: a chi mandare l'esito, verso quale versione e quando. */
    var remoteUpdateBy: String
        get() = prefs.getString(K_REMOTE_BY, "") ?: ""
        set(value) = prefs.edit().putString(K_REMOTE_BY, value).apply()

    var remoteUpdateTarget: String
        get() = prefs.getString(K_REMOTE_TARGET, "") ?: ""
        set(value) = prefs.edit().putString(K_REMOTE_TARGET, value).apply()

    var remoteUpdateAtMs: Long
        get() = prefs.getLong(K_REMOTE_AT, 0)
        set(value) = prefs.edit().putLong(K_REMOTE_AT, value).apply()

    var lastUpdateCheckEpochMs: Long
        get() = prefs.getLong(K_UPDATE_CHECK, 0)
        set(value) = prefs.edit().putLong(K_UPDATE_CHECK, value).apply()

    /** Dimentica tutto (uscita dall'account): account, profilo, chiave, PC seguiti e conosciuti, in arrivo. */
    @SuppressLint("ApplySharedPref")
    fun clearAll() {
        prefs.edit().clear().commit()
    }

    private companion object {
        const val K_SERVER = "account.server"
        const val K_SERVER_INSIDE = "account.serverInterno"
        const val K_HINT_INSIDE = "avvio.serverInterno"
        const val K_USER = "account.utente"
        const val K_PASSWORD = "account.password"
        const val K_TOKEN = "account.token"
        const val K_NEEDS_SIGN_IN = "account.serveAccesso"
        const val K_SIGN_IN_REASON = "account.motivoAccesso"
        const val K_NOTIFICATION_TOKEN = "notifiche.gettone"
        const val K_PROFILE = "vpn.profilo"
        const val K_PRIVATE_KEY = "vpn.chiavePrivata"
        const val K_VPN_WANTED = "vpn.voluta"
        const val K_EXIT = "vpn.uscitaDaCasa"
        const val K_TAILSCALE_SWAP = "vpn.scambioTailscale"
        const val K_TAILSCALE_PAUSED = "vpn.tailscaleSpentoDaNoi"
        const val K_RELAY_ALWAYS = "vpn.sempreHttps"
        const val K_TIP_BATTERY = "plancia.riquadroBatteria"
        const val K_TIP_ALWAYS_ON = "plancia.riquadroSempreAttiva"
        const val K_HINT_SERVER = "avvio.server"
        const val K_HINT_CODE = "avvio.codice"
        const val K_FOLLOW = "pc.avvisi"
        const val K_KNOWN = "pc.conosciuti"
        const val K_TEXTS = "arrivo.testi"
        const val K_TEXTS_SEEN = "arrivo.testiVistiFinoA"
        const val K_FILES = "arrivo.file"
        const val K_TRANSFERS = "file.trasferimenti"
        const val K_PARALLEL = "file.pezziInsieme"
        const val K_UPDATING_TO = "aggiornamento.versione"
        const val K_UPDATE_NOTES = "aggiornamento.note"
        const val K_UPDATE_CHECK = "aggiornamento.controllo"
        const val K_REMOTE_BY = "aggiornamento.chiestoDa"
        const val K_REMOTE_TARGET = "aggiornamento.chiestoVersione"
        const val K_REMOTE_AT = "aggiornamento.chiestoQuando"
    }
}
