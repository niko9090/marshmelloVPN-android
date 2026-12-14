package io.github.niko9090.marshmellovpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException
import javax.net.SocketFactory
import kotlin.coroutines.CoroutineContext

/** Com'è andato un giro della riconferma. */
enum class ReconfirmOutcome {
    /** Non si riconferma: niente account, profilo da un `.conf`, profilo o chiave che mancano. */
    Skipped,

    /** Il telefono non ha una rete vera (Wi-Fi, dati mobili o cavo) da cui uscire fuori dal tunnel: giro saltato. */
    NoNetwork,

    /** Il server ha dato lo stesso profilo: niente da fare. */
    Unchanged,

    /** È cambiato solo il nome (o altro che il tunnel non usa): salvato, il tunnel resta com'è. */
    Saved,

    /** È cambiato l'indirizzo (o la strada verso il server): salvato, e il tunnel si rimette su. */
    TunnelChanged,

    /** Il server non ha dato il profilo (409, 503, rete giù, 401 anche dopo il nuovo accesso…): niente cambia. */
    Failed,

    /** Durante la chiamata il profilo o la chiave sono cambiati (cambio di account, «Registra di nuovo»): non si tocca. */
    Superseded,
}

/** Che cosa cambia nel profilo salvato dopo una risposta buona del server. */
sealed interface ProfileChange {
    data object None : ProfileChange

    /** Cambia solo il nome: si salva e basta. */
    data class Saved(val profile: VpnProfile) : ProfileChange

    /** Cambia qualcosa che il tunnel usa (di solito l'indirizzo): si salva e il tunnel si rimette su. */
    data class Tunnel(val profile: VpnProfile) : ProfileChange
}

/**
 * La riconferma del profilo (rdpm-sync 1.4.0). Il server toglie i dispositivi che non si vedono da tempo e dalla sua
 * plancia può cambiarne indirizzo e nome; il telefono, che il profilo lo chiedeva solo alla registrazione, non lo
 * saprebbe mai. Allora, finché la VPN è voluta, lo chiede di nuovo: `POST /v1/vpn/devices` con nome, chiave pubblica e
 * indirizzo di adesso, [FIRST_DELAY_MS] dopo l'accensione e poi ogni [EVERY_MS] ([whileWanted]).
 *
 * Gira anche con il tunnel che non funziona ([wanted]: ogni fase tranne spenta e «mi scollego»): il caso principale è
 * proprio un telefono tolto dal server dopo tanti giorni senza contatto, che il server non conosce più e a cui nessun
 * modo del tunnel risponde. E la richiesta esce sempre dalla rete vera, mai dal tunnel ([outsideClient]): con l'uscita
 * da casa, o con un tunnel morto che prende tutto il traffico, il server la scarterebbe proprio quando serve.
 *
 * - Risposta buona: se è cambiato l'indirizzo si salva il profilo e il tunnel si rimette su ([onTunnelChanged]); se è
 *   cambiato solo il nome si salva e basta; altrimenti niente. Un telefono tolto per inattività torna così nella rete
 *   da solo, di solito con lo stesso indirizzo (il server lo dà se è ancora libero).
 * - 401: un nuovo accesso (anche lui fuori dal tunnel) e un solo nuovo tentativo ([AccountSession.callVia]).
 * - 409 (`key_in_use`, `too_many_devices`, `network_full`), 503, rete giù: niente cambia e si riprova al giro dopo; la
 *   stessa riga di registro non si ripete a ogni giro.
 * - Senza account (profilo da un `.conf`, uscito, password da rifare) o senza una rete vera il giro si salta.
 *
 * L'indirizzo del server nella sua rete (`lanEndpoint`) qui non si tocca: lo segue l'elenco dei PC ([ServerLan]), più
 * fresco. [round] è bloccante: [whileWanted] lo fa girare fuori dal thread principale.
 */
class Reconfirm(
    private val session: AccountSession,
    /**
     * Il client per il server che esce dalla rete vera, fuori dal tunnel (vedi [outsideClient]); null se il telefono
     * non ha una rete vera adesso o l'indirizzo del server non è «https://»: allora il giro si salta.
     */
    private val outsideClient: () -> SyncClient?,
    /** Il telefono è nell'account (accesso fatto, password salvata) e il server non ha chiesto di rifare l'accesso. */
    private val inAccount: () -> Boolean,
    private val readProfile: () -> VpnProfile?,
    private val saveProfile: (VpnProfile) -> Unit,
    /** La chiave pubblica del telefono adesso (null se non c'è una chiave salvata). */
    private val publicKey: () -> String?,
    /** Il profilo salvato cambia il tunnel (di solito un altro indirizzo): il tunnel si rimette su. */
    private val onTunnelChanged: () -> Unit,
    /** Il server ha confermato il telefono nell'account (anche senza cambi): per esempio la plancia si aggiorna. */
    private val onConfirmed: () -> Unit = {},
    /** Una riga del registro (mai segreti: niente token, niente chiavi). */
    private val log: (String) -> Unit = {},
) {
    /** L'ultima riga d'errore scritta: la stessa non si ripete finché non arriva una risposta buona. */
    @Volatile private var lastFailure: String? = null

    /**
     * Un giro: chiede il profilo e applica la risposta. Bloccante (rete): mai sul thread principale. Non lancia per gli
     * errori del server o della rete (diventano [ReconfirmOutcome.Failed]).
     */
    fun round(): ReconfirmOutcome {
        if (!inAccount()) return ReconfirmOutcome.Skipped
        val profile = readProfile() ?: return ReconfirmOutcome.Skipped
        if (profile.manual || profile.deviceName.isBlank()) return ReconfirmOutcome.Skipped
        val key = publicKey() ?: return ReconfirmOutcome.Skipped
        if (!profile.isComplete(hasKey = true)) return ReconfirmOutcome.Skipped
        val client = outsideClient()
        if (client == null) {
            failed(NO_NETWORK)
            return ReconfirmOutcome.NoNetwork
        }
        val grant = try {
            session.callVia(client) { c, t -> c.requestVpnDevice(t, profile.deviceName, key, profile.shortAddress) }
        } catch (e: Exception) {
            failed(failureLine(e))
            return ReconfirmOutcome.Failed
        }
        lastFailure = null
        // Durante la chiamata l'utente può aver cambiato account, importato un file o registrato di nuovo il telefono:
        // la risposta vale solo per lo stesso profilo con la stessa chiave, altrimenti decide il giro dopo.
        if (readProfile() != profile || publicKey() != key) return ReconfirmOutcome.Superseded
        val outcome = when (val change = change(profile, grant)) {
            ProfileChange.None -> ReconfirmOutcome.Unchanged
            is ProfileChange.Saved -> {
                saveProfile(change.profile)
                log("Riconferma: il server ha un altro nome per il telefono, «${change.profile.deviceName}»: salvato.")
                ReconfirmOutcome.Saved
            }
            is ProfileChange.Tunnel -> {
                saveProfile(change.profile)
                log(
                    "Riconferma: il server ha dato al telefono un altro profilo (indirizzo ${change.profile.shortAddress}): " +
                        "salvato, rimetto su il tunnel.",
                )
                onTunnelChanged()
                ReconfirmOutcome.TunnelChanged
            }
        }
        onConfirmed()
        return outcome
    }

    /** Scrive la riga d'errore, ma non la stessa di prima. */
    private fun failed(line: String) {
        if (line == lastFailure) return
        lastFailure = line
        log(line)
    }

    /**
     * I giri finché la VPN è voluta ([wanted] della fase in [phases]): il primo [FIRST_DELAY_MS] dopo l'accensione, poi
     * ogni [EVERY_MS], anche mentre il tunnel non risponde o è giù fra un nuovo tentativo e l'altro. Spenta la VPN si
     * fermano; alla riaccensione si riparte da capo. Ogni giro gira su [io] (rete, Keystore). Un errore imprevisto in un
     * giro non ferma quelli dopo. Non finisce mai da sola: si ferma con la coroutine che la chiama.
     */
    suspend fun whileWanted(phases: Flow<TunnelPhase>, io: CoroutineContext = Dispatchers.IO) {
        phases.map { wanted(it) }.distinctUntilChanged().collectLatest { on ->
            if (!on) return@collectLatest
            delay(FIRST_DELAY_MS)
            while (true) {
                try {
                    withContext(io) { round() }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Per esempio il Keystore che non risponde: si riprova al giro dopo.
                }
                delay(EVERY_MS)
            }
        }
    }

    companion object {
        /** Il primo giro: 1 minuto dopo l'accensione della VPN. */
        const val FIRST_DELAY_MS = 60_000L

        /** Poi ogni 15 minuti, finché la VPN resta voluta. */
        const val EVERY_MS = 15 * 60_000L

        internal const val NO_NETWORK =
            "Riconferma saltata: il telefono non ha una rete (Wi-Fi, dati mobili o cavo) fuori dal tunnel. Riprovo fra 15 minuti."

        /**
         * La riconferma gira in ogni fase tranne [TunnelPhase.Off] e [TunnelPhase.Stopping]: anche mentre si collega e
         * quando è giù per un problema (fra un nuovo tentativo e l'altro), perché spesso è proprio il profilo vecchio il
         * problema (telefono tolto dal server, indirizzo cambiato).
         */
        fun wanted(phase: TunnelPhase): Boolean = phase != TunnelPhase.Off && phase != TunnelPhase.Stopping

        /**
         * Il client della riconferma, fuori dal tunnel: i socket si aprono con [socketFactory] e i nomi si cercano con
         * [resolve], tutti e due della rete vera (Wi-Fi, dati mobili o cavo). Solo con un server «https://»: fuori dal
         * tunnel niente viaggia in chiaro, quindi con «http://» (o un indirizzo non valido) null e il giro si salta.
         */
        fun outsideClient(serverUrl: String, socketFactory: SocketFactory, resolve: (String) -> List<InetAddress>): SyncClient? {
            val url = runCatching { ServerUrl.normalize(serverUrl) }.getOrNull() ?: return null
            if (!url.startsWith("https://")) return null
            val dns = object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    resolve(hostname).ifEmpty { throw UnknownHostException(hostname) }
            }
            return SyncClient(url, SyncClient.boundHttp(socketFactory, dns))
        }

        /**
         * Il profilo dopo la risposta [grant] e che cosa cambia. Nome, indirizzo, endpoint, chiave del server, reti, DNS e
         * keepalive vengono dal server (come alla registrazione); l'indirizzo del server nella sua rete e la chiave Relay
         * restano quelli del profilo. Un nome vuoto nella risposta non cancella quello salvato.
         */
        fun change(profile: VpnProfile, grant: VpnGrant): ProfileChange {
            val next = profile.withGrant(grant).copy(lanEndpoint = profile.lanEndpoint, relay = profile.relay)
            if (next == profile) return ProfileChange.None
            return if (next.copy(deviceName = profile.deviceName) == profile) ProfileChange.Saved(next) else ProfileChange.Tunnel(next)
        }

        /** La riga del registro per un giro non riuscito: il codice del server (se c'è) e il motivo in italiano. */
        internal fun failureLine(e: Throwable): String {
            val why = when {
                e is SyncServerException && e.code == "key_in_use" -> "la chiave del telefono è registrata in un altro account"
                e is SyncServerException && e.code == "network_full" -> "la rete della VPN non ha più indirizzi liberi"
                else -> SyncErrorText.explain(e).trim().trimEnd('.')
            }
            val code = (e as? SyncServerException)?.let { " (HTTP ${it.status} ${it.code})" } ?: ""
            return "Riconferma del profilo non riuscita$code: $why. Non cambio niente e riprovo fra 15 minuti."
        }
    }
}
