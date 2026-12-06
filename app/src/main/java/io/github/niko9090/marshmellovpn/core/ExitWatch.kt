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

/**
 * Il tunnel è caduto senza che l'abbiamo chiesto (N7 della revisione). GoBackend, per cambiare profilo, spegne il suo
 * servizio VPN e a volte riusa quello che si sta chiudendo: quando la chiusura arriva, spegne anche il tunnel nuovo.
 * Solo quel caso si rimedia; uno spegnimento di Android o un'altra app VPN no.
 */
object LateClose {
    /** Entro quanto da un nostro cambio di profilo (con il tunnel già su) la caduta è del servizio vecchio. */
    const val WINDOW_MS = 5_000L

    /** Al massimo un rimedio ogni tanto (niente lotta con chi spegne davvero). */
    const val EVERY_MS = 30_000L

    /**
     * @param sinceSwitchMs da quanto è finito l'ultimo cambio di profilo fatto con il tunnel già su (non il primo
     *   collegamento); [Long.MAX_VALUE] se non ce n'è stato uno.
     * @param vpnPermission il permesso VPN è ancora nostro (`VpnService.prepare` restituisce null): se un'altra app VPN
     *   ha preso il posto, non lo è più.
     */
    fun shouldRecover(sinceSwitchMs: Long, sinceLastRecoveryMs: Long, vpnPermission: Boolean): Boolean =
        vpnPermission && sinceSwitchMs < WINDOW_MS && sinceLastRecoveryMs > EVERY_MS

    /** Dopo un nostro spegnimento, il tempo per lasciar chiudere il servizio VPN vecchio di GoBackend prima di riaccendere. */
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
