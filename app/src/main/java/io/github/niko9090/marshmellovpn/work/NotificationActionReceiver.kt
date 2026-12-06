package io.github.niko9090.marshmellovpn.work

import android.content.BroadcastReceiver
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import io.github.niko9090.marshmellovpn.MarshmelloApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** I pulsanti delle notifiche che non aprono l'app: «Rifiuta» un file, «Copia» un testo. Non esportato. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra(Notifications.EXTRA_ID) ?: return
        val graph = (context.applicationContext as MarshmelloApp).graph
        when (intent.action) {
            Notifications.ACTION_COPY_TEXT -> {
                val text = graph.transfers.findText(id) ?: return
                val clipboard = context.getSystemService(ClipboardManager::class.java)
                clipboard.setPrimaryClip(sensitiveClip("Testo da ${text.from}", text.text))
                graph.transfers.dismissText(id)
                Toast.makeText(context, "Testo copiato negli appunti.", Toast.LENGTH_SHORT).show()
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
