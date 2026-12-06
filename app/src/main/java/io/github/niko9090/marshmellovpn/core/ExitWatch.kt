package io.github.niko9090.marshmellovpn.core

/** Chi ha fatto partire la prova dell'uscita da casa. */
enum class ExitCheckCause {
    /** L'utente ha appena acceso l'uscita: se Internet non risponde la si spegne e lo si dice. */
    User,

    /** Collegamento o cambio automatico di profilo (rete, endpoint, rimedio): l'uscita non si spegne mai da sola. */
    Automatic,
}

/** Cosa fare dopo una prova dell'uscita da casa. */
sealed interface ExitVerdict {
    /** Internet risponde passando dal server: «Attiva»; la notifica, se c'era, si toglie. */
    data object Active : ExitVerdict

    /** Solo subito dopo il tocco dell'utente: si spegne, si dimentica la scelta e lo si dice. */
    data object TurnOff : ExitVerdict

    /**
     * L'uscita resta applicata (meglio senza Internet che fuori dal Wi-Fi del momento senza saperlo), stato
     * «Internet non raggiungibile, riprovo…», nuova prova dopo [afterMs]; [notify]: notifica, solo alla prima volta.
     */
    data class Retry(val afterMs: Long, val notify: Boolean) : ExitVerdict
}

/** Le regole della prova dell'uscita da casa (N6 della revisione), senza Android: si provano sulla JVM. */
object ExitWatch {
    const val NOTIFICATION_TEXT = "L'uscita da casa non raggiunge Internet: controlla la rete (portale del Wi-Fi?)"

    /** Attese fra le prove dopo la 1ª, 2ª e 3ª non riuscita; poi sempre [EVERY_MS] finché l'uscita è voluta. */
    private val BACKOFF_MS = longArrayOf(15_000, 30_000, 60_000)
    const val EVERY_MS = 120_000L

    /** @param failures prove non riuscite di fila, compresa questa (1 = la prima); non conta se [ok]. */
    fun verdict(ok: Boolean, cause: ExitCheckCause, failures: Int): ExitVerdict = when {
        ok -> ExitVerdict.Active
        cause == ExitCheckCause.User -> ExitVerdict.TurnOff
        else -> ExitVerdict.Retry(retryDelay(failures), notify = failures <= 1)
    }

    fun retryDelay(failures: Int): Long = BACKOFF_MS.getOrElse(failures - 1) { EVERY_MS }

    /** Un cambio automatico durante la prova chiesta dall'utente non le toglie il diritto di spegnere l'uscita. */
    fun mergeCause(running: ExitCheckCause?, requested: ExitCheckCause): ExitCheckCause =
        if (running == ExitCheckCause.User || requested == ExitCheckCause.User) ExitCheckCause.User else ExitCheckCause.Automatic
}

/** Che cosa fare quando il tunnel cade subito dopo un nostro cambio. */
enum class LateCloseVerdict {
    /** Il servizio VPN vecchio si è chiuso in ritardo: si rimette su. */
    Recover,

    /** Questo cambio si sta già rimettendo su. */
    AlreadyRecovering,

    /** Tre rimedi in un minuto: basta, e lo si dice. */
    GiveUp,

    /** Spenta da fuori (Android, un'altra app VPN): non si riaccende. */
    Outside,
}

/**
 * Il tunnel è caduto senza che l'abbiamo chiesto (N7 della revisione). GoBackend, per cambiare profilo, spegne il suo
 * servizio VPN e a volte riusa quello che si sta chiudendo: quando la chiusura arriva, spegne anche il tunnel nuovo.
 * Solo quel caso si rimedia; uno spegnimento di Android o un'altra app VPN no.
 *
 * R3 (1.0.2): l'app non si spegne mai da sola. Ogni nostro cambio ha un numero; una chiusura entro 5 s da un cambio si
 * rimedia sempre, una volta per cambio (prima c'era un limite globale di un rimedio ogni 30 s, e con due cambi di rete
 * di fila il secondo restava spento). Ci si arrende solo dopo tre rimedi in un minuto.
 */
object LateClose {
    /** Entro quanto da un nostro cambio di profilo (con il tunnel già su) la caduta è del servizio vecchio. */
    const val WINDOW_MS = 5_000L

    /** Al massimo [MAX_RECOVERIES] rimedi in [RECOVERY_SPAN_MS], poi ci si arrende (niente lotta senza fine). */
    const val MAX_RECOVERIES = 3
    const val RECOVERY_SPAN_MS = 60_000L

    /** Il motivo quando ci si arrende (dopo «La VPN si è spenta: »); poi si riprova più tardi come per ogni caduta. */
    const val GIVE_UP_TEXT = "Android l'ha chiusa tre volte in un minuto subito dopo un cambio di rete o di uscita. " +
        "Riprovo fra 30 secondi; se continua, premi «Scollega» e poi «Collega»."

    /**
     * @param sinceSwitchMs da quanto è finito l'ultimo nostro cambio ([Long.MAX_VALUE] se non ce n'è stato uno)
     * @param switchId il numero dell'ultimo nostro cambio
     * @param recoveredSwitchId il numero del cambio rimediato per ultimo
     * @param recentRecoveries i rimedi nell'ultimo minuto ([recentCount])
     * @param vpnPermission il permesso VPN è ancora nostro (`VpnService.prepare` restituisce null)
     */
    fun verdict(sinceSwitchMs: Long, switchId: Long, recoveredSwitchId: Long, recentRecoveries: Int, vpnPermission: Boolean): LateCloseVerdict =
        when {
            !vpnPermission -> LateCloseVerdict.Outside
            sinceSwitchMs !in 0 until WINDOW_MS -> LateCloseVerdict.Outside
            switchId == recoveredSwitchId -> LateCloseVerdict.AlreadyRecovering
            recentRecoveries >= MAX_RECOVERIES -> LateCloseVerdict.GiveUp
            else -> LateCloseVerdict.Recover
        }

    /**
     * Un'altra app ha la VPN accesa: si sa con certezza solo da Android 11, dove la rete VPN di un'altra app ha il
     * proprietario nascosto e la nostra no. Prima qualsiasi rete VPN sembra «di un'altra», anche la nostra appena chiusa
     * (la sua rimozione arriva dopo): lì decide solo `VpnService.prepare`, come in 1.0.1 (I-1.0.2-a).
     */
    fun foreignVpn(sdk: Int, otherVpnVisible: Boolean): Boolean = sdk >= 30 && otherVpnVisible

    /** Quanti dei rimedi in [times] sono dell'ultimo minuto. */
    fun recentCount(times: Collection<Long>, now: Long): Int = times.count { now - it in 0 until RECOVERY_SPAN_MS }

    /**
     * Dopo un nostro spegnimento, il tempo per lasciar chiudere il servizio VPN vecchio di GoBackend prima di riaccendere
     * (anche dentro un cambio di profilo, R3: prima giù, poi questa attesa, poi su).
     */
    const val SETTLE_MS = 1_500L

    /** Un collegamento entro questo tempo da un nostro spegnimento conta come un cambio di profilo (vedi [armsAfterConnect]). */
    const val RESTART_MS = 10_000L

    /**
     * Quanto aspettare prima di accendere, [sinceStopMs] dopo un nostro spegnimento ([Long.MAX_VALUE] se non ce n'è stato
     * uno). «Scollega» e subito «Collega» (anche importazione o cambio di account con la VPN accesa, «Registra di nuovo»):
     * se il servizio vecchio non si è ancora chiuso la libreria lo riusa, e quando si chiude spegne il tunnel nuovo.
     */
    fun waitBeforeConnect(sinceStopMs: Long): Long = if (sinceStopMs < 0) 0 else (SETTLE_MS - sinceStopMs).coerceAtLeast(0)

    /**
     * Il collegamento segue di poco un nostro spegnimento: se il tunnel si chiude lo stesso in ritardo, si rimedia come
     * dopo un cambio di profilo invece di dire «spenta da fuori». Un primo collegamento a freddo resta escluso (N7).
     */
    fun armsAfterConnect(sinceStopMs: Long): Boolean = sinceStopMs in 0 until RESTART_MS
}
