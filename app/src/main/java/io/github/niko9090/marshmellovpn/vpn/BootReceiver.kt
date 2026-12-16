package io.github.niko9090.marshmellovpn.vpn

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.niko9090.marshmellovpn.MarshmelloApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * All'accensione del telefono e dopo un aggiornamento dell'app: se la VPN era accesa la riaccende. Non esportato (i due
 * broadcast arrivano dal sistema anche così).
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val graph = (context.applicationContext as MarshmelloApp).graph
        if (!graph.store.vpnWanted || !graph.store.setupComplete || graph.tunnel.isUp) return
        val pending = goAsync()
        graph.scope.launch(Dispatchers.IO) {
            try {
                // Appena acceso il telefono spesso la rete non c'è ancora: se non va, i nuovi tentativi partono da soli
                // (connectAutomatic) e la notifica dice quando; per il permesso o il profilo la notifica dice cosa fare.
                graph.tunnel.connectAutomatic()?.let {
                    if (!graph.tunnel.retrying) graph.notifications.vpnProblem(it)
                }
            } catch (_: Exception) {
            } finally {
                pending.finish()
            }
        }
    }
}
