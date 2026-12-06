package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Quando un server «http://» si può usare: solo dentro il tunnel (N1 e N1-bis delle revisioni), accesso solo con
 * «https://», IPv4 senza zeri iniziali (N2).
 */
class CleartextPolicyTest {
    private val vpnNet = listOf("10.66.0.0/24")

    private fun route(host: String, up: Boolean, nets: List<String> = vpnNet) =
        CleartextPolicy.route(host, up, if (up) nets else emptyList())

    @Test
    fun `indirizzo interno - solo con la VPN accesa`() {
        assertEquals(CleartextRoute.Tunnel, route("10.66.0.1", up = true))
        assertEquals(CleartextRoute.Blocked, route("10.66.0.1", up = false))
        // VPN accesa ma con reti che non comprendono l'indirizzo: non passa dal tunnel.
        assertEquals(CleartextRoute.Blocked, route("10.66.0.1", up = true, nets = listOf("192.168.1.0/24")))
        // Tunnel che si sta riconfigurando (N5): nessuna rete, quindi niente «http://».
        assertEquals(CleartextRoute.Blocked, CleartextPolicy.route("10.66.0.1", true, emptyList()))
    }

    @Test
    fun `indirizzo di casa - solo se passa dal tunnel, mai per la sola rete Wi-Fi`() {
        val home = "192.168.1.10"
        // La /24 del Wi-Fi non dice «casa» (N1-bis): con la VPN spenta niente richiesta, qualunque sia la rete.
        assertEquals(CleartextRoute.Blocked, route(home, up = false))
        assertEquals(CleartextRoute.Blocked, route(home, up = true))
        assertEquals(CleartextRoute.Tunnel, route(home, up = true, nets = listOf("10.66.0.0/24", "192.168.1.0/24")))
        assertEquals(CleartextRoute.Tunnel, route(home, up = true, nets = listOf("10.66.0.0/24", "0.0.0.0/0")))
    }

    @Test
    fun `mai verso nomi e IP pubblici, neanche dentro il tunnel`() {
        val all = listOf("0.0.0.0/0")
        assertEquals(CleartextRoute.Blocked, route("8.8.8.8", up = true, nets = all))
        assertEquals(CleartextRoute.Blocked, route("nas", up = true, nets = all))
        assertEquals(CleartextRoute.Blocked, route("vpn.example.com", up = true, nets = all))
        assertEquals(CleartextRoute.Blocked, route("010.66.0.1", up = true, nets = all))
        assertEquals(CleartextRoute.Blocked, route("", up = true, nets = all))
    }

    @Test
    fun `accesso e registrazione solo con https`() {
        assertTrue(ServerUrl.requireHttps("https://vpn.example.com:8443").startsWith("https://vpn.example.com:8443"))
        assertTrue(ServerUrl.requireHttps("vpn.example.com").startsWith("https://vpn.example.com"))
        for (url in listOf("http://192.168.1.10:8787", "192.168.1.10:8787", "http://10.66.0.1:8787", "http://vpn.example.com", "nas:8787")) {
            try {
                ServerUrl.requireHttps(url)
                fail(url)
            } catch (e: IllegalArgumentException) {
                assertEquals(url, ServerUrl.HTTPS_NEEDED, e.message)
            }
        }
        assertEquals("Usa l'indirizzo https del server: quello http funziona solo con la VPN accesa.", ServerUrl.HTTPS_NEEDED)
    }

    @Test
    fun `reti in CIDR`() {
        val ip = IpText.parseIpv4("10.66.0.7")!!
        assertTrue(CleartextPolicy.inCidr(ip, "10.66.0.0/24"))
        assertTrue(CleartextPolicy.inCidr(ip, "10.0.0.0/8"))
        assertTrue(CleartextPolicy.inCidr(ip, "10.66.0.7/32"))
        assertTrue(CleartextPolicy.inCidr(ip, "0.0.0.0/0"))
        assertFalse(CleartextPolicy.inCidr(ip, "10.66.1.0/24"))
        assertFalse(CleartextPolicy.inCidr(ip, "10.66.0.8/32"))
        assertFalse(CleartextPolicy.inCidr(ip, "10.66.0.0/33"))
        assertFalse(CleartextPolicy.inCidr(ip, "non una rete"))
    }

    @Test
    fun `IPv4 - niente zeri iniziali e solo cifre`() {
        assertEquals("10.0.0.1", IpText.parseIpv4("10.0.0.1")?.let(IpText::format))
        assertEquals("0.0.0.0", IpText.parseIpv4("0.0.0.0")?.let(IpText::format))
        assertEquals("10.0.0.100", IpText.parseIpv4("10.0.0.100")?.let(IpText::format))
        for (bad in listOf("010.0.0.1", "10.0.0.01", "172.016.0.1", "00.0.0.0", "10.0.0.256", "1e1.0.0.1", "+1.0.0.1", "-1.0.0.1",
            "0x0a.0.0.1", "10.0.0", "10.0.0.1.", "10..0.1", "１0.0.0.1")) {
            assertNull(bad, IpText.parseIpv4(bad))
        }
    }

    @Test
    fun `http con zeri iniziali non passa la regola`() {
        for (url in listOf("http://010.0.0.1:8787", "http://172.016.0.1", "http://192.168.001.10")) {
            try {
                ServerUrl.requireAllowed(url)
                fail(url)
            } catch (_: IllegalArgumentException) {
            }
        }
        assertEquals(null, ServerUrl.cleartextProblem("http://192.168.1.10:8787"))
    }
}
