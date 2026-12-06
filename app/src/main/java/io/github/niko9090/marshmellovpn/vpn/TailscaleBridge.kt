package io.github.niko9090.marshmellovpn.vpn

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import io.github.niko9090.marshmellovpn.core.SwapStep
import io.github.niko9090.marshmellovpn.core.TailscaleSwap
import io.github.niko9090.marshmellovpn.data.Store

/**
 * «Scambio automatico con Tailscale» (R4): manda a Tailscale le richieste esplicite di spegnersi e riaccendersi. Le
 * decisioni sono in [TailscaleSwap]; qui ci sono solo Android e la memoria di «spento da noi».
 */
class TailscaleBridge(private val context: Context, private val store: Store, private val networks: LocalNetworks) {
    @Volatile private var pausedAt = 0L

    /** Tailscale è installato (serve la voce `<queries>` del manifest). */
    fun installed(): Boolean = try {
        context.packageManager.getPackageInfo(TailscaleSwap.PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * Prima di un «Collega» dell'utente: chiede a Tailscale di spegnersi. Da chiamare prima di `VpnService.prepare`,
     * che con il permesso già dato toglie subito il posto all'altra VPN (e Tailscale lo riprenderebbe). Poi
     * [remainingWait] dice quanto aspettare prima di collegarsi.
     */
    fun beforeUserConnect() {
        val step = TailscaleSwap.beforeConnect(true, installed(), store.tailscaleSwap, networks.otherVpnActive(), store.tailscalePaused)
        run(step)
        if (step.waitMs > 0) pausedAt = System.currentTimeMillis()
    }

    /** Quanto aspettare ancora che la VPN di Tailscale si spenga (0 se non l'abbiamo appena spenta). */
    fun remainingWait(): Long = if (pausedAt == 0L) 0 else TailscaleSwap.remainingWait(System.currentTimeMillis() - pausedAt)

    /**
     * Dopo «Scollega», una VPN spenta dall'app o un «Collega» non riuscito: Tailscale si riaccende se l'avevamo spento noi.
     * Restituisce true se gli si è detto di riaccendersi.
     */
    fun afterStop(permissionLost: Boolean): Boolean {
        pausedAt = 0L
        val step = TailscaleSwap.afterStop(store.tailscalePaused, permissionLost)
        run(step)
        return step.send.isNotEmpty()
    }

    private fun run(step: SwapStep) {
        for (action in step.send) {
            runCatching { context.sendBroadcast(Intent(action).setClassName(TailscaleSwap.PACKAGE, TailscaleSwap.RECEIVER)) }
        }
        store.tailscalePaused = step.paused
    }

}
