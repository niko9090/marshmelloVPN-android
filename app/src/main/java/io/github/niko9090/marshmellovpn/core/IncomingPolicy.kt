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

    /** Senza elenco dei PC il nome del telefono (rinominato o tolto da un PC) si controlla così di rado, o quando si chiede. */
    const val PHONE_CHECK_MS = 10 * 60_000L

    /** Senza elenco dei PC, in questo giro si controlla il telefono fra i dispositivi dell'account? */
    fun phoneCheckDue(asked: Boolean, lastMs: Long?, nowMs: Long): Boolean =
        asked || lastMs == null || nowMs - lastMs >= PHONE_CHECK_MS - SLACK_MS
}

/**
 * I file in arrivo si salvano da soli, senza domande (come su Windows e Linux). Se un salvataggio non riesce si riprova
 * da soli: i primi [FAST_ATTEMPTS] dopo [RETRY_AFTER_MS], poi ogni [RETRY_SLOW_MS], finché il file è sul server. Non si
 * aspetta mai l'utente: si ferma solo un file con cui riprovare non serve ([Attempt.final], per esempio sempre rovinato).
 */
object AutoReceive {
    const val FAST_ATTEMPTS = 3
    const val RETRY_AFTER_MS = 60_000L
    const val RETRY_SLOW_MS = 10 * 60_000L

    /** Quante volte è già andata male, quando l'ultima, e se riprovare da soli non serve più. */
    data class Attempt(val count: Int, val lastFailMs: Long, val final: Boolean = false)

    /** L'attesa dopo [count] tentativi andati male. */
    fun waitMs(count: Int): Long = if (count < FAST_ATTEMPTS) RETRY_AFTER_MS else RETRY_SLOW_MS

    fun shouldTry(previous: Attempt?, nowMs: Long): Boolean =
        previous == null || (!previous.final && nowMs - previous.lastFailMs >= waitMs(previous.count))

    fun failed(previous: Attempt?, nowMs: Long, final: Boolean = false): Attempt = Attempt((previous?.count ?: 0) + 1, nowMs, final)

    /** Un avviso (senza domande) una volta sola: al terzo tentativo andato male, o subito se riprovare non serve. */
    fun tell(attempt: Attempt): Boolean = attempt.final || attempt.count == FAST_ATTEMPTS
}

/**
 * Dove vanno i file ricevuti: direttamente in Download, la cartella pubblica (`Environment.DIRECTORY_DOWNLOADS`), con
 * MediaStore.Downloads da Android 10, senza permessi. Quelli ricevuti prima restano in Download/marshmelloVPN.
 */
object ReceiveFolder {
    const val DOWNLOADS = "Download"

    /** Il `RELATIVE_PATH` di MediaStore. */
    const val RELATIVE_PATH = "$DOWNLOADS/"

    /** Dove sta il file, in parole: «Download/nome». */
    fun where(displayName: String): String = RELATIVE_PATH + displayName
}

/**
 * Il lavoro in sottofondo dei file in arrivo: Android sveglia l'app ogni [PERIOD_MS] circa, con la rete, anche con l'app
 * chiusa e la VPN spenta. Il lavoro resta acceso finché qualcosa arriva, al massimo [MAX_RUN_MS] (Android lo ferma
 * comunque dopo 10 minuti): così l'app non si chiude a metà file.
 */
object InboxSchedule {
    const val PERIOD_MS = 15 * 60_000L
    const val MAX_RUN_MS = 9 * 60_000L

    fun keepRunning(receiving: Boolean, elapsedMs: Long): Boolean = receiving && elapsedMs < MAX_RUN_MS
}
