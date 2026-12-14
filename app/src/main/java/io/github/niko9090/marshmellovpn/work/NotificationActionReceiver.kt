package io.github.niko9090.marshmellovpn.work

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import io.github.niko9090.marshmellovpn.MarshmelloApp
import io.github.niko9090.marshmellovpn.core.ReceivedTexts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * I pulsanti delle notifiche che non aprono l'app: «Rifiuta» un file, «Copia» un testo, «Pausa» e «Riprendi» dei
 * trasferimenti. Non esportato.
 */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val graph = (context.applicationContext as MarshmelloApp).graph
        when (intent.action) {
            Notifications.ACTION_PAUSE_TRANSFERS -> {
                graph.transfers.pauseAll()
                return
            }
            Notifications.ACTION_RESUME_TRANSFERS -> {
                graph.transfers.resumeAll()
                return
            }
        }
        val id = intent.getStringExtra(Notifications.EXTRA_ID) ?: return
        when (intent.action) {
            Notifications.ACTION_COPY_TEXT -> {
                val text = graph.transfers.findText(id) ?: return
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(sensitiveClip("Testo da ${text.from}", text.text))
                // La notifica se ne va, il testo resta nella chat «Messaggi ricevuti».
                graph.transfers.seenText(id)
                Toast.makeText(context, ReceivedTexts.COPIED_TEXT, Toast.LENGTH_SHORT).show()
            }
            Notifications.ACTION_REJECT_FILE -> {
                val pending = goAsync()
                graph.scope.launch(Dispatchers.IO) {
                    try {
                        val message = graph.transfers.reject(id)
                        withContext(Dispatchers.Main) { Toast.makeText(context, message, Toast.LENGTH_SHORT).show() }
                    } catch (_: Exception) {
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
