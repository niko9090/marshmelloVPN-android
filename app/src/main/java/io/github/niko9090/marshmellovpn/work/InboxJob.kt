package io.github.niko9090.marshmellovpn.work

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.SystemClock
import io.github.niko9090.marshmellovpn.MarshmelloApp
import io.github.niko9090.marshmellovpn.core.InboxSchedule
import io.github.niko9090.marshmellovpn.core.RetryCause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Il lavoro in sottofondo dei file in arrivo: con l'app chiusa e la VPN spenta Android può chiudere il processo, e con
 * lui il giro del [Poller]. Ogni 15 minuti circa, con la rete, Android sveglia l'app: si guarda subito sul server e i
 * file nuovi si ricevono da soli, senza domande. Il lavoro resta acceso finché qualcosa arriva, al massimo
 * [InboxSchedule.MAX_RUN_MS], così l'app non si chiude a metà file. Con la VPN accesa il processo è già vivo e il giro
 * c'è già ogni 30 secondi: un controllo in più non fa danni (un file già in arrivo non riparte).
 */
class InboxJob : JobService() {
    @Volatile private var job: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val graph = (application as MarshmelloApp).graph
        job = graph.scope.launch(Dispatchers.IO) {
            val started = SystemClock.elapsedRealtime()
            try {
                // La VPN voluta ma giù (per esempio Android ha chiuso l'app): ogni giro è anche un tentativo di riaccenderla.
                runCatching { graph.tunnel.retryNow(RetryCause.Job).join() }
                if (!graph.store.needsSignIn) runCatching { graph.transfers.check() }
                while (InboxSchedule.keepRunning(graph.transfers.receivingNow(), SystemClock.elapsedRealtime() - started)) {
                    delay(2_000)
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    /** Android ferma il lavoro: i file a metà restano salvati e riprendono al prossimo giro. */
    override fun onStopJob(params: JobParameters): Boolean {
        job?.cancel()
        return false
    }

    companion object {
        private const val ID = 4_207

        /** Lo programma una volta (resta anche dopo un riavvio del telefono); se c'è già, niente. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(ID) != null) return
            val info = JobInfo.Builder(ID, ComponentName(context, InboxJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPeriodic(InboxSchedule.PERIOD_MS)
                .setPersisted(true)
                .build()
            runCatching { scheduler.schedule(info) }
        }
    }
}
