package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnBypassTest {
    private val serverKey = WireGuardKeys.generate().publicKey

    private fun config() = WireGuardConfig(
        privateKey = WireGuardKeys.generate().privateKey,
        address = "10.66.0.7/32",
        dns = "10.66.0.1",
        peerPublicKey = serverKey,
        endpoint = "vpn.example.com:51820",
        allowedIPs = "10.66.0.0/24",
        persistentKeepalive = 25,
    )

    @Test
    fun `Android Auto resta fuori dalla VPN`() {
        assertEquals("com.google.android.projection.gearhead", VpnBypass.ANDROID_AUTO)
        assertTrue(VpnBypass.PACKAGES.contains(VpnBypass.ANDROID_AUTO))
    }

    @Test
    fun `si escludono solo le app installate`() {
        assertEquals(VpnBypass.PACKAGES, VpnBypass.excluded { true })
        assertEquals(emptyList<String>(), VpnBypass.excluded { false })
        assertEquals(listOf(VpnBypass.ANDROID_AUTO), VpnBypass.excluded { it == VpnBypass.ANDROID_AUTO })
    }

    @Test
    fun `un controllo che fallisce vale come app non installata`() {
        assertEquals(emptyList<String>(), VpnBypass.excluded { throw IllegalStateException("non trovata") })
    }

    @Test
    fun `profilo per la libreria - le app escluse stanno nella sezione Interface`() {
        val c = config()
        val text = c.toWgQuick(listOf(VpnBypass.ANDROID_AUTO, "com.example.altra"))
        assertEquals(
            "[Interface]\nPrivateKey = ${c.privateKey}\nAddress = 10.66.0.7/32\nDNS = 10.66.0.1\n" +
                "ExcludedApplications = com.google.android.projection.gearhead, com.example.altra\n\n" +
                "[Peer]\nPublicKey = $serverKey\nEndpoint = vpn.example.com:51820\nAllowedIPs = 10.66.0.0/24\nPersistentKeepalive = 25\n",
            text,
        )
    }

    @Test
    fun `profilo per la libreria - senza app escluse resta com'era`() {
        val c = config()
        assertEquals(c.toWgQuick(), c.toWgQuick(emptyList()))
        assertFalse(c.toWgQuick().contains("ExcludedApplications"))
    }

    @Test
    fun `uscita da casa e relay non toccano le app escluse`() {
        val apps = listOf(VpnBypass.ANDROID_AUTO)
        val exit = TunnelPlan.build(config(), false, true).toWgQuick(apps)
        assertTrue(exit.contains("ExcludedApplications = com.google.android.projection.gearhead\n"))
        assertTrue(exit.contains("AllowedIPs = 10.66.0.0/24, 0.0.0.0/0\n"))
        val relay = TunnelPlan.build(config(), LinkMode.Relay, exit = false, relay = RelayRoute(40123, "203.0.113.5")).toWgQuick(apps)
        assertTrue(relay.contains("ExcludedApplications = com.google.android.projection.gearhead\n"))
        assertTrue(relay.contains("Endpoint = 127.0.0.1:40123\n"))
    }
}
