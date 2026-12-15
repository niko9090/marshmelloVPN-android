package io.github.niko9090.marshmellovpn.core

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Il nome del server della VPN: DNS delle reti vere, poi DNS-over-HTTPS, poi l'ultimo IP buono, e senza niente la VPN
 * resta accesa in attesa. Al lavoro il DNS del Wi-Fi non dava il nome e la libreria WireGuard spegneva la VPN con
 * «Non trovo l'indirizzo del server della VPN».
 */
class ServerAddressTest {
    private class Memory : AddressMemory {
        val saved = HashMap<String, String>()
        override fun get(host: String): String? = saved[host]
        override fun put(host: String, ip: String) {
            saved[host] = ip
        }
    }

    private val memory = Memory()
    private val dohAsked = AtomicInteger()
    private val servers = mutableListOf<MockWebServer>()

    @After
    fun stop() {
        servers.forEach { runCatching { it.shutdown() } }
    }

    private fun resolver(network: (String) -> List<String>, doh: (String) -> List<String> = { emptyList() }) =
        ServerAddress(network, { host -> dohAsked.incrementAndGet(); doh(host) }, memory)

    // ---------- 1. la rete vera ----------

    @Test
    fun `1 - la rete vera risponde - il suo IP, salvato, senza DNS-over-HTTPS`() {
        val found = resolver({ listOf("203.0.113.5") }, { listOf("203.0.113.99") }).find("server.example.com")
        assertEquals(FoundAddress("203.0.113.5", AddressSource.Network), found)
        assertEquals("203.0.113.5", memory.saved["server.example.com"])
        assertEquals(0, dohAsked.get())
    }

    @Test
    fun `1 - solo IPv4 e il nome in minuscolo`() {
        var asked = ""
        val found = resolver({ host -> asked = host; listOf("2001:db8::5", "203.0.113.7") }).find(" Server.Example.COM ")
        assertEquals("server.example.com", asked)
        assertEquals("203.0.113.7", found?.ip)
        assertEquals("203.0.113.7", memory.saved["server.example.com"])
    }

    @Test
    fun `1 - endpoint già con un IP, il relay sul ponte locale - niente da cercare`() {
        assertNull(ServerAddress.nameIn("203.0.113.5:51820"))
        assertNull(ServerAddress.nameIn("127.0.0.1:40000"))
        assertEquals("server.example.com", ServerAddress.nameIn("server.example.com:51820"))
        val plan = WireGuardConfig(endpoint = "server.example.com:51820")
        assertEquals("203.0.113.5:51820", ServerAddress.ready(plan, FoundAddress("203.0.113.5", AddressSource.Network)).endpoint)
        val bridge = WireGuardConfig(endpoint = "127.0.0.1:40000")
        assertEquals(bridge, ServerAddress.ready(bridge, null))
    }

    // ---------- 2. il DNS-over-HTTPS ----------

    @Test
    fun `2 - DNS della rete che filtra il nome o non risponde - DNS-over-HTTPS, e l'IP si salva`() {
        val filtered = resolver({ throw UnknownHostException(it) }, { listOf("203.0.113.6") }).find("server.example.com")
        assertEquals(FoundAddress("203.0.113.6", AddressSource.DoH), filtered)
        assertEquals("203.0.113.6", memory.saved["server.example.com"])
        // Solo IPv6 dalla rete vale come nessuna risposta.
        val v6only = resolver({ listOf("2001:db8::5") }, { listOf("203.0.113.8") }).find("server.example.com")
        assertEquals(AddressSource.DoH, v6only?.source)
    }

    @Test
    fun `2 - per il relay e la riconferma si può saltare la rete già provata`() {
        val found = resolver({ error("la rete non si chiede") }, { listOf("203.0.113.6") }).find("server.example.com", useNetwork = false)
        assertEquals(FoundAddress("203.0.113.6", AddressSource.DoH), found)
    }

    @Test
    fun `2 - risposta JSON di Cloudflare e Google - solo i record A`() {
        val ok = """{"Status":0,"TC":false,"Question":[{"name":"server.example.com","type":1}],
            "Answer":[{"name":"server.example.com","type":5,"TTL":60,"data":"alias.example.net."},
                      {"name":"alias.example.net","type":1,"TTL":60,"data":"203.0.113.9"}]}"""
        assertEquals(listOf("203.0.113.9"), Doh.ipv4(ok))
        assertEquals(emptyList<String>(), Doh.ipv4("""{"Status":3,"Answer":[{"type":1,"data":"203.0.113.9"}]}"""))
        assertEquals(emptyList<String>(), Doh.ipv4("""{"Status":0,"Answer":[{"type":28,"data":"2001:db8::1"}]}"""))
        assertEquals(emptyList<String>(), Doh.ipv4("<html>pagina del firewall</html>"))
    }

    @Test
    fun `2 - gli indirizzi sono IP, col nome e solo il tipo A`() {
        assertEquals(
            listOf(
                "https://1.1.1.1/dns-query?name=server.example.com&type=A",
                "https://8.8.8.8/resolve?name=server.example.com&type=A",
            ),
            Doh.urls("Server.Example.com"),
        )
    }

    @Test
    fun `2 - tutti e due insieme - uno guasto, l'altro risponde`() {
        val broken = server(MockResponse().setResponseCode(500))
        val good = server(MockResponse().setBody("""{"Status":0,"Answer":[{"type":1,"data":"203.0.113.10"}]}"""))
        val urls = listOf(broken.url("/dns-query?name=server.example.com&type=A").toString(), good.url("/resolve?name=server.example.com&type=A").toString())
        assertEquals(listOf("203.0.113.10"), Doh.lookup("server.example.com", OkHttpClient(), urls = urls))
        val asked = good.takeRequest(1, TimeUnit.SECONDS)!!
        assertEquals(Doh.ACCEPT, asked.getHeader("accept"))
        assertTrue(asked.path!!.contains("type=A"))
    }

    @Test
    fun `2 - al massimo 3 secondi - due servizi lenti non fermano la VPN`() {
        val slow = MockResponse().setBody("""{"Status":0,"Answer":[{"type":1,"data":"203.0.113.11"}]}""").setHeadersDelay(5, TimeUnit.SECONDS)
        val a = server(slow)
        val b = server(slow)
        val start = System.nanoTime()
        val got = Doh.lookup("server.example.com", OkHttpClient(), timeoutMs = 400, urls = listOf(a.url("/a").toString(), b.url("/b").toString()))
        val ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        assertEquals(emptyList<String>(), got)
        assertTrue("ha aspettato $ms ms", ms < 2_000)
        assertEquals(3_000, Doh.TIMEOUT_MS)
        // Senza rete vera non si chiede niente.
        assertEquals(emptyList<String>(), Doh.lookup("server.example.com", null))
    }

    @Test
    fun `in parallelo - vince il primo che risponde, senza aspettare i lenti`() {
        val start = System.nanoTime()
        val got = ServerAddress.firstOf(
            listOf<() -> List<String>>({ Thread.sleep(5_000); listOf("203.0.113.1") }, { emptyList() }, { throw UnknownHostException() }, { listOf("203.0.113.2") }),
            3_000,
        )
        assertEquals(listOf("203.0.113.2"), got)
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 2_000)
        assertEquals(emptyList<String>(), ServerAddress.firstOf(listOf<() -> List<String>>({ emptyList() }, { throw UnknownHostException() }), 3_000))
        assertEquals(emptyList<String>(), ServerAddress.firstOf(emptyList<() -> List<String>>(), 3_000))
    }

    // ---------- 3. l'ultimo IP buono ----------

    @Test
    fun `3 - nessun DNS risponde - l'ultimo IP buono salvato, aggiornato a ogni risposta`() {
        var network = listOf("203.0.113.5")
        var doh = emptyList<String>()
        val r = resolver({ network }, { doh })
        assertEquals(AddressSource.Network, r.find("server.example.com")?.source)
        network = emptyList()
        doh = listOf("203.0.113.6")
        assertEquals(AddressSource.DoH, r.find("server.example.com")?.source)
        doh = emptyList()
        assertEquals(FoundAddress("203.0.113.6", AddressSource.Saved), r.find("server.example.com"))
        // Il nome si salva in minuscolo: vale anche scritto diverso.
        assertEquals("203.0.113.6", r.find("SERVER.example.com")?.ip)
    }

    @Test
    fun `3 - un valore salvato rovinato non si usa`() {
        memory.saved["server.example.com"] = "non è un IP"
        assertNull(resolver({ emptyList() }).find("server.example.com"))
    }

    // ---------- 4. niente da nessuna parte: la VPN resta accesa ----------

    @Test
    fun `4 - nessuna fonte - il tunnel sale senza endpoint e aspetta, niente VPN spenta`() {
        assertNull(resolver({ emptyList() }, { emptyList() }).find("server.example.com"))
        val plan = WireGuardConfig(
            privateKey = "a".repeat(43) + "=", address = "10.66.0.9/32", peerPublicKey = "b".repeat(43) + "=",
            endpoint = "server.example.com:51820", allowedIPs = "10.66.0.0/24",
        )
        val waiting = ServerAddress.ready(plan, null)
        assertEquals("", waiting.endpoint)
        val text = waiting.toWgQuick()
        assertFalse("la libreria non deve ricevere il nome", text.contains("server.example.com"))
        assertFalse(text.contains("Endpoint"))
        assertTrue(text.contains("PublicKey = " + plan.peerPublicKey))
        assertTrue(text.contains("AllowedIPs = 10.66.0.0/24"))
        // Con l'indirizzo, la libreria riceve solo l'IP.
        val withIp = ServerAddress.ready(plan, FoundAddress("203.0.113.5", AddressSource.Saved)).toWgQuick()
        assertTrue(withIp.contains("Endpoint = 203.0.113.5:51820"))
        assertFalse(withIp.contains("server.example.com"))
    }

    @Test
    fun `4 - in attesa si riprova ogni 30 secondi`() {
        assertEquals(30_000, ServerAddress.RETRY_MS)
        assertFalse(ServerAddress.retryDue(triedAt = 1_000, now = 30_999))
        assertTrue(ServerAddress.retryDue(triedAt = 1_000, now = 31_000))
        // Dopo un cambio di rete si azzera: si cerca subito (l'ora è quella vera, in millisecondi).
        assertTrue(ServerAddress.retryDue(triedAt = 0, now = 1_765_000_000_000))
    }

    @Test
    fun `4 - lo stato e il registro dicono «non trovo il server, riprovo»`() {
        val now = Instant.ofEpochSecond(1_000_000)
        val waiting = TunnelSnapshot(TunnelPhase.Up, "10.66.0.9", startedAt = now.minusSeconds(60), serverMissing = true)
        val state = PlanciaText.state(waiting, now)
        assertEquals("Non trovo il server, riprovo", PlanciaText.title(state, waiting))
        assertTrue(PlanciaText.details(state, waiting, now).contains("riprovo ogni 30 secondi"))
        // Collegata (via HTTPS) con un handshake: lo stato normale.
        val up = waiting.copy(lastHandshake = now.minusSeconds(5), viaRelay = true)
        assertEquals("Collegata via HTTPS", PlanciaText.title(PlanciaText.state(up, now), up))
        assertTrue(LinkText.addressMissing("server.example.com", relay = false).contains("la VPN resta accesa"))
        assertTrue(LinkText.addressMissing("server.example.com", relay = true).contains("intanto provo via HTTPS"))
    }

    @Test
    fun `5 - nel registro una riga breve con la fonte`() {
        assertEquals(
            "Indirizzo di server.example.com: 203.0.113.5 (fonte: rete).",
            LinkText.address("server.example.com", FoundAddress("203.0.113.5", AddressSource.Network)),
        )
        assertTrue(LinkText.address("server.example.com", FoundAddress("203.0.113.6", AddressSource.DoH)).endsWith("(fonte: DNS-over-HTTPS)."))
        assertTrue(LinkText.address("server.example.com", FoundAddress("203.0.113.6", AddressSource.Saved)).endsWith("(fonte: IP salvato)."))
    }

    private fun server(response: MockResponse): MockWebServer = MockWebServer().also {
        it.enqueue(response)
        it.start()
        servers += it
    }
}
