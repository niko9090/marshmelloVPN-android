package io.github.niko9090.marshmellovpn.core

/**
 * Ogni quanto il telefono guarda sul server. Con l'app davanti i file e i testi in arrivo si controllano ogni
 * [INCOMING_FOREGROUND_SECONDS] secondi (compaiono quasi subito, come su Windows) e l'elenco dei PC ogni
 * [DashboardModel.REFRESH_SECONDS]; con l'app dietro tutto rallenta, per non consumare batteria: gli arrivi ogni
 * [DashboardModel.REFRESH_SECONDS] secondi e l'elenco dei PC una volta su [OVERVIEW_BACKGROUND_TICKS].
 */
object PollSchedule {
    const val INCOMING_FOREGROUND_SECONDS = 5
    const val OVERVIEW_BACKGROUND_TICKS = 4

    /** Un giro parte sempre un attimo dopo la scadenza: senza questo margine l'elenco slitterebbe di un giro intero. */
    private const val SLACK_MS = 1_000L

    /** L'attesa fra un giro e il successivo. */
    fun waitMs(foreground: Boolean): Long =
        (if (foreground) INCOMING_FOREGROUND_SECONDS else DashboardModel.REFRESH_SECONDS) * 1_000L

    fun overviewEveryMs(foreground: Boolean): Long =
        DashboardModel.REFRESH_SECONDS * 1_000L * (if (foreground) 1 else OVERVIEW_BACKGROUND_TICKS)

    /** In questo giro va riletto l'elenco dei PC? [asked]: l'ha chiesto qualcuno («Aggiorna», ritorno all'app). */
    fun overviewDue(foreground: Boolean, asked: Boolean, lastMs: Long?, nowMs: Long): Boolean =
        asked || lastMs == null || nowMs - lastMs >= overviewEveryMs(foreground) - SLACK_MS
}

/**
 * I file in arrivo si salvano da soli, senza «Accetta» (come su Windows). Se un salvataggio non riesce si riprova da
 * soli dopo [RETRY_AFTER_MS], al massimo [MAX_ATTEMPTS] volte: poi il file resta in elenco con «Riprova» e «Rifiuta».
 */
object AutoReceive {
    const val MAX_ATTEMPTS = 3
    const val RETRY_AFTER_MS = 60_000L

    /** Quante volte è già andata male e quando l'ultima. */
    data class Attempt(val count: Int, val lastFailMs: Long)

    fun shouldTry(previous: Attempt?, nowMs: Long): Boolean =
        previous == null || (previous.count < MAX_ATTEMPTS && nowMs - previous.lastFailMs >= RETRY_AFTER_MS)

    fun failed(previous: Attempt?, nowMs: Long): Attempt = Attempt((previous?.count ?: 0) + 1, nowMs)

    /** Basta tentativi automatici: lo si dice all'utente una volta sola. */
    fun gaveUp(attempt: Attempt): Boolean = attempt.count >= MAX_ATTEMPTS
}
