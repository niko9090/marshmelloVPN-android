package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Che cosa si dice quando la VPN si spegne da fuori (un'altra app VPN, Android) e quando manca il permesso VPN. */
class VpnStopTest {
    @Test
    fun `permesso perso - un'altra app VPN oppure Disconnetti nelle impostazioni di Android, senza dare la colpa`() {
        // Con «Disconnetti» nelle impostazioni VPN di Android il permesso si perde come quando un'altra app prende il posto:
        // il testo vale per tutti e due i casi.
        val notice = VpnStop.closedFromOutside(permissionLost = true, foreground = true)
        assertEquals(
            "La VPN è stata spenta da Android o da un'altra app VPN (per esempio Tailscale): Android ne tiene accesa una sola. " +
                "Se usi un'altra VPN, spegnila e togli la sua «VPN sempre attiva»; poi premi «Collega».",
            notice.text,
        )
        assertFalse(notice.text.contains("ha preso il posto"))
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
