package io.github.niko9090.marshmellovpn.core

import java.time.Duration
import java.time.Instant

/** Faccia del marshmallow: dice a colpo d'occhio come sta la VPN. */
enum class MarshmallowMood {
    /** Collegata e funzionante (verde). */
    Felice,
    /** C'è un problema (rosso). */
    Triste,
    /** Spenta per scelta (grigio). */
    Addormentato,
    /** Si sta collegando o scollegando (giallo). */
    InAttesa,
}

/** Cosa sta facendo il tunnel, come lo sa il telefono. */
enum class TunnelPhase { Off, Starting, Up, Stopping, Error }

/** Fotografia del tunnel per lo schermo: fase, indirizzo e numeri di WireGuard. */
data class TunnelSnapshot(
    val phase: TunnelPhase = TunnelPhase.Off,
    val address: String = "",
    val lastHandshake: Instant? = null,
    val rxBytes: Long = 0,
    val txBytes: Long = 0,
    val startedAt: Instant? = null,
    val error: String = "",
    val usingLan: Boolean = false,
    /** Il profilo applicato passa dal relay (collegamento di riserva via HTTPS). */
    val viaRelay: Boolean = false,
    /** Il nome del server non si trova ([ServerAddress]): la VPN resta accesa in attesa e riprova. */
    val serverMissing: Boolean = false,
    /** La VPN è giù ma voluta: ci sono nuovi tentativi programmati ([Reconnect]); «Scollega» li ferma. */
    val retrying: Boolean = false,
)

/** Lo stato della VPN come lo legge l'utente. */
enum class VpnState { Spenta, Collegamento, Collegata, NonRaggiungibile, MaiRisposto, Errore, Scollegamento }

/** Lo stato dell'«uscita da casa». */
enum class ExitState { Spenta, InVerifica, Attiva, NonDisponibile, NonRaggiungibile }

/** Le scritte della parte alta (la VPN del telefono), come `PlanciaText.cs` di Windows. */
object PlanciaText {
    /** Senza handshake più recente di così il server «non risponde da un po'». */
    val HANDSHAKE_TIMEOUT: Duration = Duration.ofMinutes(5)

    /** Senza nessun handshake dopo questo tempo dall'accensione il server «non ha mai risposto». */
    val NO_CONTACT_GRACE: Duration = Duration.ofSeconds(30)

    fun state(s: TunnelSnapshot, now: Instant): VpnState = when (s.phase) {
        TunnelPhase.Off -> VpnState.Spenta
        TunnelPhase.Starting -> VpnState.Collegamento
        TunnelPhase.Stopping -> VpnState.Scollegamento
        TunnelPhase.Error -> VpnState.Errore
        TunnelPhase.Up -> {
            val hs = s.lastHandshake
            when {
                hs != null -> if (Duration.between(hs, now) < HANDSHAKE_TIMEOUT) VpnState.Collegata else VpnState.NonRaggiungibile
                s.startedAt != null && Duration.between(s.startedAt, now) > NO_CONTACT_GRACE -> VpnState.MaiRisposto
                else -> VpnState.Collegamento
            }
        }
    }

    fun mood(state: VpnState): MarshmallowMood = when (state) {
        VpnState.Collegata -> MarshmallowMood.Felice
        VpnState.Spenta -> MarshmallowMood.Addormentato
        VpnState.Collegamento, VpnState.Scollegamento -> MarshmallowMood.InAttesa
        VpnState.NonRaggiungibile, VpnState.MaiRisposto, VpnState.Errore -> MarshmallowMood.Triste
    }

    fun title(state: VpnState): String = when (state) {
        VpnState.Spenta -> "VPN spenta"
        VpnState.Collegamento -> "Mi collego…"
        VpnState.Collegata -> "Collegata"
        VpnState.NonRaggiungibile -> "Server non raggiungibile"
        VpnState.MaiRisposto -> "Il server non risponde"
        VpnState.Errore -> "La VPN non si è accesa"
        VpnState.Scollegamento -> "Mi scollego…"
    }

    /** Titolo e dettagli quando il nome del server non si trova e la VPN aspetta ([TunnelSnapshot.serverMissing]). */
    const val SERVER_MISSING_TITLE = "Non trovo il server, riprovo"
    const val SERVER_MISSING = "Non trovo l'indirizzo del server della VPN: resto accesa e riprovo ogni 30 secondi e a ogni cambio di rete."

    /** Il nome del server non si trova e il server non ha ancora risposto: si dice questo invece di «mi collego». */
    private fun missing(state: VpnState, s: TunnelSnapshot): Boolean =
        s.phase == TunnelPhase.Up && s.serverMissing && state != VpnState.Collegata

    /** La VPN è giù e riprova da sola ([TunnelSnapshot.retrying]). */
    const val RETRYING_TITLE = "La VPN è giù, riprovo"

    /** Il titolo per [s]: «non trovo il server, riprovo» quando serve, altrimenti come [title] con «via HTTPS». */
    fun title(state: VpnState, s: TunnelSnapshot): String = when {
        missing(state, s) -> SERVER_MISSING_TITLE
        s.phase == TunnelPhase.Error && s.retrying -> RETRYING_TITLE
        else -> title(state, s.viaRelay)
    }

    /** Il titolo con «via HTTPS» quando il relay è in uso (collegata o mentre si collega). */
    fun title(state: VpnState, viaRelay: Boolean): String = when {
        viaRelay && state == VpnState.Collegata -> "Collegata via HTTPS"
        viaRelay && state == VpnState.Collegamento -> "Mi collego via HTTPS…"
        else -> title(state)
    }

    /** Riga sotto i dettagli con la VPN su: come è collegata (vuota col solito endpoint pubblico). */
    fun linkNote(s: TunnelSnapshot, relayAlways: Boolean): String = when {
        s.phase != TunnelPhase.Up -> ""
        s.viaRelay -> if (relayAlways) "Collegata via HTTPS, come chiesto in «Collegamento»." else "Collegata via HTTPS: questa rete blocca WireGuard."
        s.usingLan -> "Collegata dalla rete di casa."
        else -> ""
    }

    /** Il sottotitolo del riquadro con i nuovi tentativi in corso: «Riprovo…». */
    fun tileText(s: TunnelSnapshot): String = if (s.phase == TunnelPhase.Error && s.retrying) "Riprovo…" else tileText(s.phase, s.viaRelay)

    /** Il riquadro è «acceso»: collegata, si collega, o giù ma con i nuovi tentativi (toccarlo li ferma). */
    fun tileActive(s: TunnelSnapshot): Boolean =
        s.phase == TunnelPhase.Up || s.phase == TunnelPhase.Starting || (s.phase == TunnelPhase.Error && s.retrying)

    /** Il sottotitolo del riquadro nelle impostazioni rapide. */
    fun tileText(phase: TunnelPhase, viaRelay: Boolean): String = when (phase) {
        TunnelPhase.Up -> if (viaRelay) "Collegata via HTTPS" else "Collegata"
        TunnelPhase.Starting -> "Mi collego…"
        TunnelPhase.Stopping -> "Mi scollego…"
        TunnelPhase.Error -> "Problema"
        TunnelPhase.Off -> "Spenta"
    }

    /** Testo del pulsante grande: con i nuovi tentativi in corso «Scollega», che li ferma. */
    fun buttonText(s: TunnelSnapshot): String =
        if (s.phase == TunnelPhase.Error && s.retrying) "Scollega" else buttonText(s.phase)

    /** Il pulsante grande spegne (e ferma i nuovi tentativi) invece di accendere. */
    fun toggleStops(s: TunnelSnapshot): Boolean = s.phase == TunnelPhase.Up || (s.phase == TunnelPhase.Error && s.retrying)

    /** Testo del pulsante grande. */
    fun buttonText(phase: TunnelPhase): String = when (phase) {
        TunnelPhase.Off, TunnelPhase.Error -> "Collega"
        TunnelPhase.Stopping -> "Mi scollego…"
        else -> "Scollega"
    }

    /** Righe sotto lo stato: cosa sta succedendo e, da collegata, i numeri del tunnel. */
    fun details(state: VpnState, s: TunnelSnapshot, now: Instant): String = if (missing(state, s)) SERVER_MISSING else when (state) {
        VpnState.Collegata -> connectedDetails(s, now)
        VpnState.Spenta -> "La VPN è spenta: premi «Collega» per accenderla."
        VpnState.NonRaggiungibile -> "Il server della VPN non risponde da un po'" + lastContact(s, now) + ": controlla la connessione a Internet."
        VpnState.MaiRisposto -> "Il tunnel è acceso ma il server non ha mai risposto: controlla la connessione a Internet."
        VpnState.Errore -> s.error.ifEmpty { "Qualcosa non ha funzionato: riprova con «Collega»." }
        VpnState.Scollegamento -> "La VPN si sta spegnendo…"
        VpnState.Collegamento -> "La VPN si sta collegando al server…"
    }

    private fun connectedDetails(s: TunnelSnapshot, now: Instant): String {
        val hs = s.lastHandshake
        val first = "Indirizzo VPN ${s.address.ifEmpty { "—" }}" +
            (if (hs != null) " · ultimo contatto col server " + PlanciaModel.ago(Duration.between(hs, now)) else "")
        var second = "Ricevuti ${FileModel.formatSize(s.rxBytes)} · inviati ${FileModel.formatSize(s.txBytes)}"
        val started = s.startedAt
        if (started != null && !started.isAfter(now)) second += " · accesa da " + PlanciaModel.duration(Duration.between(started, now))
        return first + "\n" + second
    }

    private fun lastContact(s: TunnelSnapshot, now: Instant): String =
        s.lastHandshake?.let { " (ultimo contatto " + PlanciaModel.ago(Duration.between(it, now)) + ")" } ?: ""

    /** Riga sotto l'interruttore «Uscita da casa» (vuota se è spenta). */
    fun exitText(state: ExitState, vpnOn: Boolean): String = when {
        state == ExitState.Spenta -> ""
        !vpnOn -> "Si attiva quando la VPN è collegata."
        state == ExitState.Attiva -> "Attiva: su Internet esci dalla rete del server (di casa)."
        state == ExitState.NonDisponibile -> "Non disponibile: il server non fa uscire il traffico su Internet. La VPN funziona come prima."
        state == ExitState.NonRaggiungibile -> "Uscita da casa: Internet non raggiungibile, riprovo…"
        else -> "Sto provando se Internet risponde passando dal server…"
    }

    const val EXIT_TURNED_OFF = "Uscita da casa spenta: passando dal server Internet non risponde (il server non fa uscire il traffico). La VPN funziona come prima."

    // ---------- aggiornamenti ----------

    fun updateBanner(available: AppVersion, current: String): String =
        "È disponibile marshmelloVPN $available (questa è la $current)."

    fun downloadingText(version: AppVersion, fraction: Double): String =
        "Scarico marshmelloVPN $version… ${(fraction.coerceIn(0.0, 1.0) * 100).toInt()}%"

    const val CHECKING_TEXT = "Cerco l'ultima versione di marshmelloVPN…"
    const val VERIFYING_TEXT = "Controllo che il file sia proprio quello pubblicato…"
    const val CONFIRM_TEXT = "Conferma l'installazione nella finestra di Android…"
    const val PERMISSION_TEXT = "Per aggiornarsi da sola marshmelloVPN deve poter installare app: consentilo nelle impostazioni e torna qui."

    fun installingText(version: AppVersion): String = "Installo la $version: la VPN si spegne per pochi secondi, poi si riaccende da sola."

    fun justUpdatedText(current: String): String = "Fatto! marshmelloVPN è aggiornata alla $current."

    /** Il titolo in alto: il nome con la versione. */
    fun windowTitle(current: String): String = "marshmelloVPN $current"
}
