package io.github.niko9090.marshmellovpn.vpn

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import io.github.niko9090.marshmellovpn.MainActivity
import io.github.niko9090.marshmellovpn.MarshmelloApp
import io.github.niko9090.marshmellovpn.core.TunnelPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** Il riquadro nelle impostazioni rapide: accende e spegne la VPN senza aprire l'app. */
class VpnTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watch: Job? = null

    private val graph get() = (application as MarshmelloApp).graph

    override fun onStartListening() {
        super.onStartListening()
        watch?.cancel()
        watch = scope.launch { graph.tunnel.state.collectLatest { update(it.phase) } }
    }

    override fun onStopListening() {
        watch?.cancel()
        watch = null
        super.onStopListening()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun update(phase: TunnelPhase) {
        val tile = qsTile ?: return
        tile.state = when (phase) {
            TunnelPhase.Up, TunnelPhase.Starting -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.label = "marshmelloVPN"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = when (phase) {
                TunnelPhase.Up -> "Collegata"
                TunnelPhase.Starting -> "Mi collego…"
                TunnelPhase.Stopping -> "Mi scollego…"
                TunnelPhase.Error -> "Problema"
                TunnelPhase.Off -> "Spenta"
            }
        }
        tile.updateTile()
    }

    override fun onClick() {
        super.onClick()
        val g = graph
        // Lo scope dell'app, non quello del riquadro: se Android chiude il riquadro il lavoro non si interrompe.
        if (g.tunnel.isUp) {
            g.scope.launch(Dispatchers.IO) { runCatching { g.tunnel.disconnect() } }
            return
        }
        if (!g.store.setupComplete) {
            openApp()
            return
        }
        // Prima Tailscale (scambio automatico), poi il permesso VPN: con il permesso già dato Android toglie subito il posto
        // all'altra VPN.
        g.tailscale.beforeUserConnect()
        if (g.tunnel.permissionIntent() != null) {
            g.tailscale.afterStop(permissionLost = false)
            openApp()
            return
        }
        g.scope.launch(Dispatchers.IO) {
            try {
                delay(g.tailscale.remainingWait())
                g.tunnel.connect()?.let {
                    g.notifications.vpnProblem(it)
                    g.tailscale.afterStop(permissionLost = false)
                }
            } catch (e: Exception) {
                g.notifications.vpnProblem(e.message ?: "errore imprevisto")
                g.tailscale.afterStop(permissionLost = false)
            }
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
