package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Che cosa si dice quando la VPN si spegne da fuori (un'altra app VPN, Android) e quando manca il permesso VPN. */
class VpnStopTest {
    @Test
    fun `permesso passato a un'altra app - si dice di spegnerla e di togliere VPN sempre attiva`() {
        val notice = VpnStop.closedFromOutside(permissionLost = true, foreground = true)
        assertEquals(
            "Un'altra app VPN (per esempio Tailscale) ha preso il posto di marshmelloVPN: Android ne tiene accesa una sola. " +
                "Spegnila e, se nelle impostazioni VPN di Android ha «VPN sempre attiva», toglila; poi premi «Collega».",
            notice.text,
        )
    }

    @Test
    fun `permesso ancora nostro - spenta da Android o da un'altra app`() {
        val notice = VpnStop.closedFromOutside(permissionLost = false, foreground = true)
        assertEquals("La VPN è stata spenta da Android o da un'altra app.", notice.text)
    }

    @Test
    fun `con l'app davanti basta l'avviso, da dietro anche la notifica`() {
        for (lost in listOf(true, false)) {
            assertFalse(VpnStop.closedFromOutside(lost, foreground = true).notify)
            assertTrue(VpnStop.closedFromOutside(lost, foreground = false).notify)
            assertEquals(VpnStop.closedFromOutside(lost, true).text, VpnStop.closedFromOutside(lost, false).text)
        }
    }

    @Test
    fun `senza permesso VPN si nomina la VPN sempre attiva di un'altra app`() {
        for (text in listOf(VpnStop.PERMISSION_NEEDED, VpnStop.PERMISSION_REFUSED)) {
            assertTrue(text, text.contains("permesso VPN"))
            assertTrue(text, text.contains("un'altra app VPN"))
            assertTrue(text, text.contains("«VPN sempre attiva»"))
        }
        assertTrue(VpnStop.PERMISSION_NEEDED.contains("«Collega»"))
    }
}
