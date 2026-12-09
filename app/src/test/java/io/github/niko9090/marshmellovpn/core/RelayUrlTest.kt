package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * L'indirizzo del relay (documento «VPN via HTTPS», regole comuni): la chiave `Relay` del profilo, poi l'indirizzo
 * https del server dell'account con il percorso sostituito, poi il nome dell'endpoint pubblico con la porta 8443.
 */
class RelayUrlTest {
    @Test
    fun `regola 1 - la chiave Relay del profilo, così com'è`() {
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", RelayUrl.parse("wss://vpn.example.com:8443/v1/vpn/relay"))
        assertEquals("wss://vpn.example.com/altro/relay", RelayUrl.parse("  WSS://VPN.Example.com/altro/relay "))
        assertEquals("wss://vpn.example.com:9443/v1/vpn/relay", RelayUrl.parse("wss://vpn.example.com:9443/v1/vpn/relay"))
        // La porta 443 è quella di wss: non si scrive.
        assertEquals("wss://vpn.example.com/v1/vpn/relay", RelayUrl.parse("wss://vpn.example.com:443/v1/vpn/relay"))
        assertEquals("wss://203.0.113.5:8443/v1/vpn/relay", RelayUrl.parse("wss://203.0.113.5:8443/v1/vpn/relay"))
    }

    @Test
    fun `regola 1 - solo wss, con un nome`() {
        // Senza TLS no: il relay passa solo come HTTPS.
        assertNull(RelayUrl.parse("ws://vpn.example.com:8443/v1/vpn/relay"))
        assertNull(RelayUrl.parse("https://vpn.example.com:8443/v1/vpn/relay"))
        assertNull(RelayUrl.parse("vpn.example.com:8443"))
        assertNull(RelayUrl.parse("wss://"))
        assertNull(RelayUrl.parse("wss://vpn.example.com:99999/x"))
        assertNull(RelayUrl.parse(""))
        assertNull(RelayUrl.parse(null))
    }

    @Test
    fun `regola 2 - indirizzo https dell'account, percorso sostituito`() {
        assertEquals("wss://sync.example.com:8443/v1/vpn/relay", RelayUrl.fromServerUrl("https://sync.example.com:8443/"))
        assertEquals("wss://vpn.example.com/v1/vpn/relay", RelayUrl.fromServerUrl("https://vpn.example.com"))
        // Il percorso del server non si aggiunge: si sostituisce.
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", RelayUrl.fromServerUrl("https://vpn.example.com:8443/sync/"))
        // http (il ripiego dentro il tunnel) non vale: il relay serve proprio quando il tunnel non c'è.
        assertNull(RelayUrl.fromServerUrl("http://10.66.0.1:8787/"))
        assertNull(RelayUrl.fromServerUrl(""))
        assertNull(RelayUrl.fromServerUrl("non è un indirizzo"))
    }

    @Test
    fun `regola 3 - nome dell'endpoint pubblico con la porta fissa 8443`() {
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", RelayUrl.fromEndpoint("vpn.example.com:51820"))
        assertEquals("wss://203.0.113.5:8443/v1/vpn/relay", RelayUrl.fromEndpoint("203.0.113.5:51820"))
        assertNull(RelayUrl.fromEndpoint("senza-porta"))
        assertNull(RelayUrl.fromEndpoint(""))
    }

    @Test
    fun `la prima regola che si applica`() {
        val key = "wss://relay.example.com:9443/v1/vpn/relay"
        val account = "https://vpn.example.com:8443/"
        val endpoint = "wan.example.com:51820"
        assertEquals(key, RelayUrl.choose(key, account, endpoint))
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", RelayUrl.choose("", account, endpoint))
        assertEquals("wss://wan.example.com:8443/v1/vpn/relay", RelayUrl.choose("", "", endpoint))
        // Una chiave non valida non ferma le altre regole.
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", RelayUrl.choose("ws://x:1/", account, endpoint))
        assertNull(RelayUrl.choose("", "", ""))
    }

    @Test
    fun `chiave Relay non valida - da segnalare una volta, poi si ignora`() {
        assertTrue(RelayUrl.invalidKey("ws://vpn.example.com:8443/v1/vpn/relay"))
        assertTrue(RelayUrl.invalidKey("non è un indirizzo"))
        assertFalse(RelayUrl.invalidKey("wss://vpn.example.com:8443/v1/vpn/relay"))
        assertFalse(RelayUrl.invalidKey(""))
        assertFalse(RelayUrl.invalidKey("   "))
    }

    @Test
    fun `profilo dell'account e profilo conf`() {
        val account = "https://vpn.example.com:8443/"
        val fromServer = VpnProfile(endpoint = "wan.example.com:51820", manual = false)
        assertEquals("wss://vpn.example.com:8443/v1/vpn/relay", RelayUrl.forProfile(fromServer, account))
        // Un .conf senza account: il server dell'account (se c'è) può essere un altro, quindi vale la regola 3.
        val conf = VpnProfile(endpoint = "wan.example.com:51820", manual = true)
        assertEquals("wss://wan.example.com:8443/v1/vpn/relay", RelayUrl.forProfile(conf, account))
        val withKey = conf.copy(relay = "wss://relay.example.com/v1/vpn/relay")
        assertEquals("wss://relay.example.com/v1/vpn/relay", RelayUrl.forProfile(withKey, account))
    }

    @Test
    fun `IPv4 del server del relay - dalle reti vere, poi dal sistema`() {
        val v6 = java.net.InetAddress.getByName("2001:db8::1")
        val v4 = java.net.InetAddress.getByAddress("vpn.example.com", byteArrayOf(203.toByte(), 0, 113, 5))
        val asked = mutableListOf<String>()
        fun lookup(vararg out: java.net.InetAddress): (String) -> List<java.net.InetAddress> = { host -> asked += host; out.toList() }
        val failing: (String) -> List<java.net.InetAddress> = { throw java.net.UnknownHostException(it) }
        // La prima ricerca senza IPv4 (o che non riesce) non ferma le altre.
        assertEquals("203.0.113.5", RelayUrl.firstIpv4("vpn.example.com", listOf(failing, lookup(v6), lookup(v6, v4))))
        assertEquals(listOf("vpn.example.com", "vpn.example.com"), asked)
        assertNull(RelayUrl.firstIpv4("vpn.example.com", listOf(lookup(v6), failing)))
        // Un IPv4 scritto come numero non si cerca.
        asked.clear()
        assertEquals("198.51.100.7", RelayUrl.firstIpv4("198.51.100.7", listOf(lookup(v4))))
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `nome del server del relay`() {
        assertEquals("vpn.example.com", RelayUrl.host("wss://vpn.example.com:8443/v1/vpn/relay"))
        assertEquals("203.0.113.5", RelayUrl.host("wss://203.0.113.5:8443/v1/vpn/relay"))
        assertNull(RelayUrl.host("non è un indirizzo"))
    }
}
