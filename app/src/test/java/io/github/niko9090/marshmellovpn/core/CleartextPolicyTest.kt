package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Quando un server «http://» si può usare (N1 della seconda revisione) e gli IPv4 senza zeri iniziali (N2). */
class CleartextPolicyTest {
    private val vpnNet = listOf("10.66.0.0/24")
    private val phoneVpn = "10.66.0.2/32"

    private fun route(host: String, up: Boolean, nets: List<String> = vpnNet, vpn: String = phoneVpn, local: List<String> = emptyList()) =
        CleartextPolicy.route(host, up, if (up) nets else emptyList(), vpn, local)

    @Test
    fun `indirizzo interno - solo con la VPN accesa`() {
        assertEquals(CleartextRoute.Tunnel, route("10.66.0.1", up = true))
        assertEquals(CleartextRoute.Blocked, route("10.66.0.1", up = false))
    }

    @Test
    fun `indirizzo interno - un Wi-Fi altrui con la stessa rete non vale`() {
        // Bar o albergo che usa proprio 10.66.0.0/24: con la VPN spenta niente richiesta, il token resta a casa.
        assertEquals(CleartextRoute.Blocked, route("10.66.0.1", up = false, local = listOf("10.66.0.57/24")))
        // VPN accesa ma con reti che non comprendono l'indirizzo: non passa dal tunnel e la rete della VPN non è «casa».
        assertEquals(CleartextRoute.Blocked, route("10.66.0.1", up = true, nets = listOf("192.168.1.0/24"), local = listOf("10.66.0.57/24")))
    }

    @Test
    fun `indirizzo di casa scritto a mano - stessa rete Wi-Fi o VPN accesa`() {
        val home = "192.168.1.10"
        assertEquals(CleartextRoute.Lan, route(home, up = false, local = listOf("192.168.1.23/24")))
        assertEquals(CleartextRoute.Lan, route(home, up = false, local = listOf("192.168.1.23")))
        assertEquals(CleartextRoute.Blocked, route(home, up = false, local = listOf("192.168.2.23/24")))
        assertEquals(CleartextRoute.Blocked, route(home, up = false))
        // Con la VPN accesa vale se la rete di casa passa dal tunnel (AllowedIPs o uscita da casa)…
        assertEquals(CleartextRoute.Tunnel, route(home, up = true, nets = listOf("10.66.0.0/24", "192.168.1.0/24")))
        assertEquals(CleartextRoute.Tunnel, route(home, up = true, nets = listOf("10.66.0.0/24", "0.0.0.0/0")))
        // …altrimenti solo dalla stessa rete locale.
        assertEquals(CleartextRoute.Blocked, route(home, up = true))
        assertEquals(CleartextRoute.Lan, route(home, up = true, local = listOf("192.168.1.23/24")))
        // Senza profilo VPN (primo avvio) conta solo la rete locale.
        assertEquals(CleartextRoute.Lan, route(home, up = false, vpn = "", local = listOf("192.168.1.23/24")))
    }

    @Test
    fun `mai verso nomi e IP pubblici, neanche dentro il tunnel`() {
        val all = listOf("0.0.0.0/0")
        assertEquals(CleartextRoute.Blocked, route("8.8.8.8", up = true, nets = all, local = listOf("8.8.8.1/24")))
        assertEquals(CleartextRoute.Blocked, route("nas", up = true, nets = all))
        assertEquals(CleartextRoute.Blocked, route("vpn.example.com", up = true, nets = all))
        assertEquals(CleartextRoute.Blocked, route("010.66.0.1", up = true, nets = all))
        assertEquals(CleartextRoute.Blocked, route("", up = true, nets = all))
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
