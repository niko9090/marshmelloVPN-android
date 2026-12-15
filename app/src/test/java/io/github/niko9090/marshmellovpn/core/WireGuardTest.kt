package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireGuardTest {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private val serverKey = "YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE="

    @Test
    fun `x25519 - vettore 1 di RFC 7748`() {
        val r = WireGuardKeys.x25519(
            hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
            hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"),
        )
        assertEquals("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552", r.hex())
    }

    @Test
    fun `x25519 - vettore 2 di RFC 7748`() {
        val r = WireGuardKeys.x25519(
            hex("4b66e9d4d1b4673c5ad22691957d6af5c11b6421e0ea01d42ca4169e7918ba0d"),
            hex("e5210f12786811d3f4b7959d0538ae2c31dbe7106fc03c3efc4cd549c715a493"),
        )
        assertEquals("95cbde9476e8907d7aade45cb4b873f88b595a68799fa152e6f8f7647aac7957", r.hex())
    }

    @Test
    fun `x25519 - Diffie-Hellman di RFC 7748`() {
        val alicePriv = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bobPriv = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        val alicePub = java.util.Base64.getDecoder().decode(WireGuardKeys.publicKeyFromPrivate(alicePriv))
        val bobPub = java.util.Base64.getDecoder().decode(WireGuardKeys.publicKeyFromPrivate(bobPriv))
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", alicePub.hex())
        assertEquals("de9edb7d7b7dc1b4d35b61c2ece435373f8343c85b78674dadfc7e146f882b4f", bobPub.hex())
        assertEquals(WireGuardKeys.x25519(alicePriv, bobPub).hex(), WireGuardKeys.x25519(bobPriv, alicePub).hex())
        assertEquals("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742", WireGuardKeys.x25519(alicePriv, bobPub).hex())
    }

    @Test
    fun `chiavi nuove valide e diverse`() {
        val a = WireGuardKeys.generate()
        val b = WireGuardKeys.generate()
        assertTrue(WireGuardKeys.isValidKey(a.privateKey))
        assertTrue(WireGuardKeys.isValidKey(a.publicKey))
        assertEquals(a.publicKey, WireGuardKeys.publicKeyFromPrivate(a.privateKey))
        assertFalse(a.privateKey == b.privateKey)
        assertFalse(a.toString().contains(a.privateKey))
    }

    @Test
    fun `chiavi non valide`() {
        assertFalse(WireGuardKeys.isValidKey(null))
        assertFalse(WireGuardKeys.isValidKey("abc"))
        assertFalse(WireGuardKeys.isValidKey("!".repeat(44)))
        assertTrue(WireGuardKeys.isValidKey(serverKey))
    }

    @Test
    fun `cidr ed endpoint`() {
        assertEquals(Cidr("10.66.0.2", 32), WireGuardConfig.parseCidr("10.66.0.2/32"))
        assertNull(WireGuardConfig.parseCidr("10.66.0.2"))
        assertNull(WireGuardConfig.parseCidr("10.66.0/24"))
        assertNull(WireGuardConfig.parseCidr("10.66.0.300/24"))
        assertNull(WireGuardConfig.parseCidr("10.66.0.0/33"))
        assertEquals(Endpoint("vpn.example.com", 51820), WireGuardConfig.parseEndpoint("vpn.example.com:51820"))
        assertEquals(Endpoint("192.168.1.10", 51820), WireGuardConfig.parseEndpoint(" 192.168.1.10:51820 "))
        assertNull(WireGuardConfig.parseEndpoint("vpn.example.com"))
        assertNull(WireGuardConfig.parseEndpoint("vpn.example.com:0"))
        assertNull(WireGuardConfig.parseEndpoint("vpn.example.com:70000"))
        assertNull(WireGuardConfig.parseEndpoint(".example.com:51820"))
        assertNull(WireGuardConfig.parseEndpoint("http://x:1"))
    }

    private fun config() = WireGuardConfig(
        privateKey = WireGuardKeys.generate().privateKey,
        address = "10.66.0.7/32",
        dns = "10.66.0.1",
        peerPublicKey = serverKey,
        endpoint = "vpn.example.com:51820",
        lanEndpoint = "192.168.1.10:51820",
        allowedIPs = "10.66.0.0/24",
        persistentKeepalive = 25,
    )

    @Test
    fun `profilo per la libreria - senza LanEndpoint`() {
        val c = config()
        assertTrue(c.validate().toString(), c.isValid)
        val text = c.toWgQuick()
        assertEquals(
            "[Interface]\nPrivateKey = ${c.privateKey}\nAddress = 10.66.0.7/32\nDNS = 10.66.0.1\n\n" +
                "[Peer]\nPublicKey = $serverKey\nEndpoint = vpn.example.com:51820\nAllowedIPs = 10.66.0.0/24\nPersistentKeepalive = 25\n",
            text,
        )
        assertFalse(text.contains("LanEndpoint"))
        assertFalse(c.toString().contains(c.privateKey))
    }

    @Test
    fun `profilo senza DNS e senza keepalive`() {
        val text = config().copy(dns = "", persistentKeepalive = 0).toWgQuick()
        assertFalse(text.contains("DNS"))
        assertFalse(text.contains("PersistentKeepalive"))
    }

    @Test
    fun `validazione in italiano`() {
        val errors = WireGuardConfig(privateKey = "x", address = "10.66.0.7", peerPublicKey = "y", endpoint = "z", allowedIPs = "").validate()
        assertEquals(5, errors.size)
        assertTrue(errors.any { it.startsWith("La chiave privata non è valida") })
    }

    @Test
    fun `lettura di un conf di Windows con LanEndpoint`() {
        val c = config()
        val conf = "[Interface]\r\nPrivateKey = ${c.privateKey}\r\nAddress = 10.66.0.7/32\r\nDNS = 10.66.0.1\r\nMTU = 1420\r\n\r\n" +
            "[Peer]\r\nPublicKey = $serverKey # server\r\nEndpoint = vpn.example.com:51820\r\nLanEndpoint = 192.168.1.10:51820\r\n" +
            "AllowedIPs = 10.66.0.0/24\r\nPersistentKeepalive = 25\r\n"
        assertEquals(c, WireGuardConfig.parse(conf))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `due peer non vanno`() {
        WireGuardConfig.parse("[Interface]\nPrivateKey = a\n[Peer]\nPublicKey = b\n[Peer]\nPublicKey = c\n")
    }

    @Test
    fun `endpoint di casa quando il telefono è nella stessa barra 24`() {
        assertTrue(VpnEndpointChoice.onServerLan("192.168.1.10:51820", listOf("192.168.1.57")))
        assertFalse(VpnEndpointChoice.onServerLan("192.168.1.10:51820", listOf("192.168.2.57", "10.0.0.3")))
        assertFalse(VpnEndpointChoice.onServerLan("", listOf("192.168.1.57")))
        assertFalse(VpnEndpointChoice.onServerLan("nas.local:51820", listOf("192.168.1.57")))
        assertFalse(VpnEndpointChoice.onServerLan("127.0.0.10:51820", listOf("127.0.0.1")))
        val c = config()
        assertEquals("192.168.1.10:51820", VpnEndpointChoice.apply(c, true).endpoint)
        assertEquals("vpn.example.com:51820", VpnEndpointChoice.apply(c, false).endpoint)
        assertEquals("vpn.example.com:51820", VpnEndpointChoice.apply(c.copy(lanEndpoint = ""), true).endpoint)
    }

    @Test
    fun `uscita da casa - tutto il traffico e DNS`() {
        val c = config()
        val on = VpnExit.apply(c, true)
        assertEquals("10.66.0.0/24, 0.0.0.0/0", on.allowedIPs)
        assertEquals("10.66.0.1", on.dns)
        assertEquals(c, VpnExit.apply(c, false))
        val noDns = VpnExit.apply(c.copy(dns = ""), true)
        assertEquals("1.1.1.1, 9.9.9.9", noDns.dns)
        assertEquals("", VpnExit.apply(c.copy(dns = ""), false).dns)
        assertEquals("0.0.0.0/0", VpnExit.apply(c.copy(allowedIPs = "0.0.0.0/0"), true).allowedIPs)
        assertTrue(VpnExit.hasAllTraffic("10.66.0.0/24,0.0.0.0/0"))
        assertTrue(on.isValid)
        assertTrue(on.toWgQuick().contains("AllowedIPs = 10.66.0.0/24, 0.0.0.0/0\n"))
    }

    @Test
    fun `piano del tunnel - LAN e uscita insieme`() {
        val p = TunnelPlan.build(config().copy(dns = ""), useLan = true, exit = true)
        assertEquals("192.168.1.10:51820", p.endpoint)
        assertEquals("1.1.1.1, 9.9.9.9", p.dns)
        assertTrue(p.toWgQuick().contains("DNS = 1.1.1.1, 9.9.9.9\n"))
    }

    // ---------- relay (collegamento di riserva via HTTPS) ----------

    @Test
    fun `chiave Relay nel Peer - letta come LanEndpoint, mai data alla libreria`() {
        val c = config()
        val conf = "[Interface]\nPrivateKey = ${c.privateKey}\nAddress = 10.66.0.7/32\nDNS = 10.66.0.1\n\n" +
            "[Peer]\nPublicKey = $serverKey\nEndpoint = vpn.example.com:51820\nLanEndpoint = 192.168.1.10:51820\n" +
            "Relay = wss://vpn.example.com:8443/v1/vpn/relay\nAllowedIPs = 10.66.0.0/24\nPersistentKeepalive = 25\n"
        val parsed = WireGuardConfig.parse(conf)
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", parsed.relay)
        assertTrue(parsed.validate().toString(), parsed.isValid)
        // La libreria WireGuard non conosce Relay (né LanEndpoint): rifiuterebbe il profilo.
        assertFalse(parsed.toWgQuick().contains("Relay"))
        assertEquals(c.copy(relay = "wss://vpn.example.com:8443/v1/vpn/relay"), parsed)
    }

    @Test
    fun `chiave Relay non valida - il profilo resta valido`() {
        // Mai un profilo rifiutato (e niente UDP) per colpa del relay: la chiave si ignora e vale la regola dopo.
        val bad = config().copy(relay = "ws://vpn.example.com:8443/v1/vpn/relay")
        assertEquals(emptyList<String>(), bad.validate())
        assertTrue(bad.isValid)
        val conf = "[Interface]\nPrivateKey = ${bad.privateKey}\nAddress = 10.66.0.7/32\n\n[Peer]\nPublicKey = $serverKey\n" +
            "Endpoint = vpn.example.com:51820\nRelay = ws://vpn.example.com:8443/v1/vpn/relay\nAllowedIPs = 10.66.0.0/24\n"
        assertTrue(WireGuardConfig.parse(conf).isValid)
    }

    @Test
    fun `piano del tunnel col relay - endpoint sul ponte locale`() {
        val p = TunnelPlan.build(config(), LinkMode.Relay, exit = false, relay = RelayRoute(localPort = 40123, excludedIp = "203.0.113.5"))
        assertEquals("127.0.0.1:40123", p.endpoint)
        // Senza «tutto il traffico» il server del relay è già fuori dal tunnel: le reti restano quelle.
        assertEquals("10.66.0.0/24", p.allowedIPs)
        assertTrue(p.isValid)
        // I modi UDP come prima.
        assertEquals("192.168.1.10:51820", TunnelPlan.build(config(), LinkMode.Lan, exit = false, relay = null).endpoint)
        assertEquals("vpn.example.com:51820", TunnelPlan.build(config(), LinkMode.Public, exit = false, relay = null).endpoint)
    }

    @Test
    fun `piano del tunnel col relay e tutto il traffico - il server del relay esce dalle rotte`() {
        val p = TunnelPlan.build(config(), LinkMode.Relay, exit = true, relay = RelayRoute(40123, "203.0.113.5"))
        val nets = WireGuardConfig.splitList(p.allowedIPs)
        assertFalse(VpnExit.hasAllTraffic(p.allowedIPs))
        assertTrue(nets.contains("10.66.0.0/24"))
        // Il complemento di 203.0.113.5: 32 reti, nessuna contiene il server del relay.
        assertEquals(33, nets.size)
        assertTrue(p.isValid)
        assertTrue(p.toWgQuick().contains("Endpoint = 127.0.0.1:40123\n"))
        // Un profilo .conf con 0.0.0.0/0 (uscita spenta) vale lo stesso.
        val conf = TunnelPlan.build(config().copy(allowedIPs = "0.0.0.0/0"), LinkMode.Relay, exit = false, relay = RelayRoute(40123, "203.0.113.5"))
        assertEquals(32, WireGuardConfig.splitList(conf.allowedIPs).size)
        // IPv4 da togliere non trovato: il piano lascia le rotte (con tutto il traffico il relay poi non si prova:
        // LinkPolicy.relayUsable).
        val unknown = TunnelPlan.build(config(), LinkMode.Relay, exit = true, relay = RelayRoute(40123, null))
        assertTrue(VpnExit.hasAllTraffic(unknown.allowedIPs))
    }

    /**
     * Via HTTPS il tunnel è lo stesso dell'UDP: cambiano solo l'endpoint (il ponte su 127.0.0.1) e, con tutto il
     * traffico, le reti. Chiave del telefono, chiave del server, indirizzo e keepalive sono gli stessi: se il server non
     * riconosce gli inizi arrivati dal relay, la chiave del telefono non c'entra.
     */
    @Test
    fun `via HTTPS la stessa chiave dell'UDP - cambiano solo endpoint e reti`() {
        val base = config()
        val route = RelayRoute(40123, "203.0.113.5")
        for (exit in listOf(false, true)) {
            val udp = TunnelPlan.build(base, LinkMode.Public, exit, relay = null)
            val viaRelay = TunnelPlan.build(base, LinkMode.Relay, exit, relay = route)
            assertEquals(udp.copy(endpoint = viaRelay.endpoint, allowedIPs = viaRelay.allowedIPs), viaRelay)
            val keys = { text: String -> text.lines().filter { it.startsWith("PrivateKey") || it.startsWith("PublicKey") } }
            assertEquals(2, keys(viaRelay.toWgQuick()).size)
            assertEquals(keys(udp.toWgQuick()), keys(viaRelay.toWgQuick()))
        }
    }

    @Test
    fun `dopo un cambio di profilo il relay usa la chiave e il server nuovi`() {
        val oldKey = WireGuardKeys.generate()
        val profile = VpnProfile(
            deviceName = "Telefono", address = "10.66.0.7/32", endpoint = "vpn.example.com:51820",
            lanEndpoint = "192.168.50.10:51820", serverPublicKey = serverKey, dns = "10.66.0.1",
        )
        val route = RelayRoute(40123, null)
        val before = TunnelPlan.build(profile.toConfig(oldKey.privateKey), LinkMode.Relay, exit = false, relay = route)
        // La riconferma porta un'altra chiave del server e un altro indirizzo; una nuova registrazione, un'altra chiave.
        val newServer = WireGuardKeys.generate().publicKey
        val grant = VpnGrant("Telefono", "10.66.0.9/32", newServer, "vpn.example.com:51820", "10.66.0.0/24", "10.66.0.1", 25)
        val next = (Reconfirm.change(profile, grant) as ProfileChange.Tunnel).profile
        val newKey = WireGuardKeys.generate()
        val after = TunnelPlan.build(next.toConfig(newKey.privateKey), LinkMode.Relay, exit = false, relay = route)
        assertEquals(newKey.privateKey, after.privateKey)
        assertEquals(newServer, after.peerPublicKey)
        assertEquals("10.66.0.9/32", after.address)
        assertEquals("127.0.0.1:40123", after.endpoint)
        assertTrue(after.toWgQuick().contains("PrivateKey = ${newKey.privateKey}\n"))
        assertFalse(after.toWgQuick().contains(oldKey.privateKey))
        assertFalse(before.toWgQuick().contains(newKey.privateKey))
    }
}
