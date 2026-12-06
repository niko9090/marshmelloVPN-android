package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Scambio automatico con Tailscale»: «Collega» spegne Tailscale, «Scollega» lo riaccende (R4). */
class TailscaleSwapTest {
    private val disconnect = listOf("com.tailscale.ipn.DISCONNECT_VPN", "com.tailscale.ipn.VPN_DISCONNECT")
    private val connect = listOf("com.tailscale.ipn.CONNECT_VPN", "com.tailscale.ipn.VPN_CONNECT")

    @Test
    fun `destinatario esplicito`() {
        assertEquals("com.tailscale.ipn", TailscaleSwap.PACKAGE)
        assertEquals("com.tailscale.ipn.IPNReceiver", TailscaleSwap.RECEIVER)
    }

    @Test
    fun `Collega con Tailscale acceso - si spegne con tutti e due i nomi, si aspetta e ci si ricorda`() {
        val step = TailscaleSwap.beforeConnect(byUser = true, installed = true, enabled = true, otherVpnActive = true, paused = false)
        assertEquals(disconnect, step.send)
        assertEquals(1_500L, step.waitMs)
        assertTrue(step.paused)
    }

    @Test
    fun `Collega con Tailscale già spento - lo si dice lo stesso, ma poi non lo si accende`() {
        // Nessun'altra VPN accesa: Tailscale era spento, «Scollega» non deve accenderlo.
        val step = TailscaleSwap.beforeConnect(byUser = true, installed = true, enabled = true, otherVpnActive = false, paused = false)
        assertEquals(disconnect, step.send)
        assertEquals(0L, step.waitMs)
        assertFalse(step.paused)
        // Spento da noi prima (per esempio un «Collega» non riuscito): resta da riaccendere.
        assertTrue(TailscaleSwap.beforeConnect(byUser = true, installed = true, enabled = true, otherVpnActive = false, paused = true).paused)
    }

    @Test
    fun `senza Tailscale o con lo scambio spento - niente`() {
        for ((installed, enabled) in listOf(false to true, true to false, false to false)) {
            val step = TailscaleSwap.beforeConnect(byUser = true, installed = installed, enabled = enabled, otherVpnActive = true, paused = false)
            assertTrue(step.send.isEmpty())
            assertEquals(0L, step.waitMs)
            assertFalse(step.paused)
        }
    }

    @Test
    fun `tentativi automatici (avvio, nuovi tentativi, VPN sempre attiva) - mai lo scambio`() {
        val step = TailscaleSwap.beforeConnect(byUser = false, installed = true, enabled = true, otherVpnActive = true, paused = false)
        assertTrue(step.send.isEmpty())
        assertEquals(0L, step.waitMs)
        assertFalse(step.paused)
        // Già spento da noi: resta da riaccendere.
        assertTrue(TailscaleSwap.beforeConnect(byUser = false, installed = true, enabled = true, otherVpnActive = false, paused = true).paused)
    }

    @Test
    fun `Scollega, VPN spenta dall'app o resa dopo tre rimedi - Tailscale si riaccende una volta`() {
        val step = TailscaleSwap.afterStop(paused = true, permissionLost = false)
        assertEquals(connect, step.send)
        assertFalse(step.paused)
        // Già riacceso (o mai spento da noi): niente.
        assertTrue(TailscaleSwap.afterStop(paused = false, permissionLost = false).send.isEmpty())
    }

    @Test
    fun `permesso VPN perso - Tailscale o un'altra app ha già preso il posto, non si manda niente`() {
        val step = TailscaleSwap.afterStop(paused = true, permissionLost = true)
        assertTrue(step.send.isEmpty())
        assertFalse(step.paused)
    }

    @Test
    fun `attesa rimasta prima di collegarsi`() {
        assertEquals(1_500L, TailscaleSwap.remainingWait(sincePauseMs = 0))
        assertEquals(1_000L, TailscaleSwap.remainingWait(sincePauseMs = 500))
        assertEquals(0L, TailscaleSwap.remainingWait(sincePauseMs = 2_000))
        assertEquals(0L, TailscaleSwap.remainingWait(sincePauseMs = Long.MAX_VALUE))
        assertEquals(0L, TailscaleSwap.remainingWait(sincePauseMs = -1_000))
    }
}
