package io.github.niko9090.marshmellovpn.work

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import io.github.niko9090.marshmellovpn.MarshmelloApp

/**
 * Il servizio in primo piano dei trasferimenti di file: finché un file viaggia, Android non chiude l'app neanche a
 * schermo spento, e la notifica mostra l'avanzamento con «Pausa» e «Riprendi». Il lavoro vero gira nei
 * [Transfers]; il servizio lo tiene solo vivo. Lo accendono e lo spengono i [Transfers].
 */
class TransferService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val graph = (application as MarshmelloApp).graph
        val notification = graph.notifications.transfersNotification(graph.transfers.views.value, ongoing = true)
        try {
            val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(this, Notifications.ID_TRANSFERS, notification, type)
            running = true
        } catch (_: Exception) {
            // Android non lo permette adesso (app dietro da troppo, limite di tempo raggiunto): il lavoro continua
            // finché l'app resta viva.
            running = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android 15: il lavoro di fondo «sincronizzazione» ha un limite di ore al giorno. Si ferma tutto, senza perdere niente. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val graph = (application as MarshmelloApp).graph
        graph.transfers.holdAll(TIMEOUT_TEXT)
        running = false
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        // La notifica resta: la aggiornano (o la tolgono) i Transfers.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
        super.onDestroy()
    }

    companion object {
        const val TIMEOUT_TEXT = "Android ha fermato i trasferimenti dopo molte ore: riprendono alla prossima apertura dell'app, o con «Riprendi»."

        /** Acceso (o in accensione). */
        @Volatile
        var running = false
            private set

        /** Vero se Android l'ha lasciato partire. */
        fun start(context: Context): Boolean = try {
            running = true
            ContextCompat.startForegroundService(context, Intent(context, TransferService::class.java))
            true
        } catch (_: Exception) {
            running = false
            false
        }

        fun stop(context: Context) {
            running = false
            runCatching { context.stopService(Intent(context, TransferService::class.java)) }
        }
    }
}
