package io.github.niko9090.marshmellovpn.vpn

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import io.github.niko9090.marshmellovpn.MarshmelloApp
import io.github.niko9090.marshmellovpn.core.RetryCause
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * La sveglia di Android per il prossimo tentativo di riaccendere la VPN ([io.github.niko9090.marshmellovpn.core.Reconnect]).
 * Il timer dell'app da solo si ferma quando il telefono dorme (schermo spento in tasca): la sveglia invece suona anche
 * in Doze. `setAndAllowWhileIdle` non chiede permessi in più; in Doze Android la può spostare di qualche minuto.
 */
class RetryAlarm(private val context: Context) {
    private val manager: AlarmManager? get() = context.getSystemService(AlarmManager::class.java)

    private fun intent(): PendingIntent = PendingIntent.getBroadcast(
        context, REQUEST,
        Intent(context, RetryAlarmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /** Suona fra [delayMs] (contando anche il sonno del telefono); sostituisce quella di prima. */
    fun set(delayMs: Long) {
        runCatching {
            manager?.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + delayMs, intent())
        }
    }

    fun cancel() {
        runCatching { manager?.cancel(intent()) }
    }

    private companion object {
        const val REQUEST = 7_301
    }
}

/** La sveglia è suonata: un tentativo, se è l'ora e la VPN è ancora voluta e giù. Non esportato. */
class RetryAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val graph = (context.applicationContext as MarshmelloApp).graph
        val pending = goAsync()
        graph.scope.launch(Dispatchers.IO) {
            try {
                graph.tunnel.retryNow(RetryCause.Timer).join()
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }
    }
}
