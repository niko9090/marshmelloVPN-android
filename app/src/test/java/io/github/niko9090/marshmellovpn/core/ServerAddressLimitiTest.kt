package io.github.niko9090.marshmellovpn.core

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * I limiti della ricerca del nome del server: quali IP si accettano e si salvano, 0.0.0.0 e 127.x come «non risolto»,
 * nessun errore che salti un gradino, risposta del DNS-over-HTTPS piccola e senza redirect, salvataggio atomico, attesa
 * totale breve.
 */
class ServerAddressLimitiTest {
    @get:Rule val folder = TemporaryFolder()

    private class Memory : AddressMemory {
        val saved = ConcurrentHashMap<String, String>()
        override fun get(host: String): String? = saved[host]
        override fun put(host: String, ip: String) {
            saved[host] = ip
        }
    }

    private val memory = Memory()
    private val servers = mutableListOf<MockWebServer>()

    @After
    fun stop() {
        servers.forEach { runCatching { it.shutdown() } }
    }

    private fun server(vararg responses: MockResponse): MockWebServer = MockWebServer().also { s ->
        responses.forEach { s.enqueue(it) }
        s.start()
        servers += s
    }

    private fun ms(since: Long) = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - since)

    // ---------- IP accettabili ----------

    @Test
    fun `IPv4 pubblici - fuori 0, 10, 100_64, 127, 169_254, 172_16, 192_168, 224 e 240`() {
        val notPublic = listOf(
            "0.0.0.0", "0.255.255.255", "10.0.0.1", "10.255.255.255", "100.64.0.0", "100.127.255.255", "127.0.0.1",
            "127.255.255.254", "169.254.0.1", "169.254.255.255", "172.16.0.0", "172.31.255.255", "192.168.0.1",
            "192.168.50.10", "224.0.0.1", "239.255.255.255", "240.0.0.1", "255.255.255.255",
        )
        val publicOnes = listOf(
            "1.0.0.1", "9.255.255.255", "11.0.0.1", "100.63.255.255", "100.128.0.0", "126.255.255.255", "128.0.0.1",
            "169.253.0.1", "169.255.0.1", "172.15.255.255", "172.32.0.0", "192.167.255.255", "192.169.0.1",
            "203.0.113.5", "223.255.255.255",
        )
        notPublic.forEach { assertFalse(it, ServerAddress.isPublicIpv4(it)) }
        publicOnes.forEach { assertTrue(it, ServerAddress.isPublicIpv4(it)) }
        listOf(null, "", "non è un IP", "203.0.113", "203.0.113.256", "2001:db8::1").forEach { assertFalse("$it", ServerAddress.isPublicIpv4(it)) }
    }

    @Test
    fun `dalla rete un IP privato si usa questa volta ma non si salva - il portale dell'albergo non cancella quello buono`() {
        memory.saved["server.example.com"] = "203.0.113.5"
        val found = ServerAddress({ listOf("192.168.50.10") }, { error("non si chiede") }, memory).find("server.example.com")
        assertEquals(FoundAddress("192.168.50.10", AddressSource.Network), found)
        assertEquals("203.0.113.5", memory.saved["server.example.com"])
        // Senza niente di salvato, un IP privato non si salva.
        val other = ServerAddress({ listOf("10.20.30.40") }, { emptyList() }, memory).find("vpn.example.net")
        assertEquals("10.20.30.40", other?.ip)
        assertNull(memory.saved["vpn.example.net"])
    }

    @Test
    fun `dal DNS-over-HTTPS solo IPv4 pubblici`() {
        val text = """{"Status":0,"Answer":[{"type":1,"data":"10.0.0.1"},{"type":1,"data":"127.0.0.1"},
            {"type":1,"data":"0.0.0.0"},{"type":1,"data":"100.64.1.1"},{"type":1,"data":"203.0.113.9"}]}"""
        assertEquals(listOf("203.0.113.9"), Doh.ipv4(text))
        // Anche se chi risponde per il DoH desse un IP privato, non si usa e non si salva.
        memory.saved["server.example.com"] = "203.0.113.5"
        val found = ServerAddress({ emptyList() }, { listOf("192.168.50.10", "10.0.0.1") }, memory).find("server.example.com")
        assertEquals(FoundAddress("203.0.113.5", AddressSource.Saved), found)
    }

    @Test
    fun `l'IP salvato si usa solo se è pubblico`() {
        memory.saved["server.example.com"] = "192.168.50.10"
        assertNull(ServerAddress({ emptyList() }, { emptyList() }, memory).find("server.example.com"))
    }

    // ---------- 0.0.0.0 e 127.x: «non risolto», anche per il relay ----------

    @Test
    fun `la rete risponde 0_0_0_0 o 127_x - non risolto, si passa al DoH e all'IP salvato`() {
        val doh = AtomicInteger()
        val viaDoh = ServerAddress({ listOf("0.0.0.0") }, { doh.incrementAndGet(); listOf("203.0.113.6") }, memory).find("server.example.com")
        assertEquals(FoundAddress("203.0.113.6", AddressSource.DoH), viaDoh)
        assertEquals(1, doh.get())
        val saved = ServerAddress({ listOf("127.0.0.1", "127.0.1.1") }, { emptyList() }, memory).find("server.example.com")
        assertEquals(FoundAddress("203.0.113.6", AddressSource.Saved), saved)
        // Il primo IP buono dopo uno che non vale.
        assertEquals("192.168.50.10", ServerAddress({ listOf("0.0.0.0", "192.168.50.10") }, { emptyList() }, Memory()).find("server.example.com")?.ip)
        // Un IP scritto così non si usa nemmeno come numero.
        assertNull(ServerAddress({ error("") }, { error("") }, Memory()).find("0.0.0.0"))
    }

    @Test
    fun `relay - il DNS di sistema e i pin non portano mai a 0_0_0_0 o 127_x`() {
        val host = "server.example.com"
        listOf("0.0.0.0", "127.0.0.1", "::", "::1", "224.0.0.1").forEach {
            assertFalse(it, ServerAddress.usable(host, InetAddress.getByName(it)))
        }
        listOf("203.0.113.5", "192.168.50.10", "2001:db8::5").forEach {
            assertTrue(it, ServerAddress.usable(host, InetAddress.getByName(it)))
        }
        // «localhost» (un proxy sul telefono) resta sul telefono.
        assertTrue(ServerAddress.usable("localhost", InetAddress.getByName("127.0.0.1")))
        // La strada del relay: un nome che porta a 0.0.0.0 o 127.x vale come «non trovato» (niente pin, niente IP tolto
        // dalle rotte).
        listOf("0.0.0.0", "127.0.0.1").forEach { bad ->
            val path = RelayPath.plan("wss://$host:8443/v1/vpn/relay", null) { bad }
            assertEquals(emptyMap<String, String>(), path.pins)
            assertNull(path.excludedIp)
        }
        val good = RelayPath.plan("wss://$host:8443/v1/vpn/relay", null) { "203.0.113.5" }
        assertEquals(mapOf(host to "203.0.113.5"), good.pins)
    }

    // ---------- Errori: mai un gradino saltato ----------

    @Test
    fun `numeri strani e JSON rovinato nel DoH - si salta il record, non la risposta`() {
        val good = """{"type":1,"data":"203.0.113.9"}"""
        listOf(
            """{"Status":0,"Answer":[{"type":1.5,"data":"203.0.113.1"},$good]}""",
            """{"Status":0,"Answer":[{"type":1e20,"data":"203.0.113.1"},$good]}""",
            """{"Status":0,"Answer":[{"type":"1","data":"203.0.113.1"},$good]}""",
            """{"Status":0,"Answer":[{"type":1,"data":203},$good]}""",
            """{"Status":0,"Answer":[{"type":1,"data":null},$good]}""",
            """{"Status":0,"Answer":[{"type":1,"data":{"x":1}},$good]}""",
            """{"Status":0,"Answer":[7,"testo",null,[1],$good]}""",
        ).forEach { assertEquals(it, listOf("203.0.113.9"), Doh.ipv4(it)) }
        listOf(
            """{"Status":0.5,"Answer":[$good]}""", """{"Status":1e20,"Answer":[$good]}""", """{"Status":"0","Answer":[$good]}""",
            """{"Status":0,"Answer":{"type":1}}""", """{"Status":0}""", """[]""", """{""", "", "null", "{\"Status\":0,\"Answer\":[" + "[".repeat(5000),
        ).forEach { assertEquals(it.take(40), emptyList<String>(), Doh.ipv4(it)) }
        assertEquals(emptyList<String>(), Doh.ipv4(null))
    }

    @Test
    fun `un errore in un gradino fa passare al gradino dopo`() {
        memory.saved["server.example.com"] = "203.0.113.5"
        val failures = listOf<() -> List<String>>(
            { throw UnknownHostException("server.example.com") },
            { throw IllegalArgumentException("nome") },
            { throw NumberFormatException("1e20") },
            { throw StackOverflowError() },
            { listOf("non è un IP", "") },
        )
        for (network in failures) {
            // La rete fallisce: il DoH.
            assertEquals(AddressSource.DoH, ServerAddress({ network() }, { listOf("203.0.113.6") }, Memory()).find("server.example.com")?.source)
            // Fallisce anche il DoH: l'IP salvato.
            assertEquals(
                FoundAddress("203.0.113.5", AddressSource.Saved),
                ServerAddress({ network() }, { network() }, memory).find("server.example.com"),
            )
        }
        // La memoria che non si legge o non si scrive non ferma niente.
        val broken = object : AddressMemory {
            override fun get(host: String): String? {
                throw IllegalStateException("file")
            }

            override fun put(host: String, ip: String) {
                throw IllegalStateException("file")
            }
        }
        assertEquals("203.0.113.7", ServerAddress({ listOf("203.0.113.7") }, { emptyList() }, broken).find("server.example.com")?.ip)
        assertNull(ServerAddress({ emptyList() }, { emptyList() }, broken).find("server.example.com"))
    }

    @Test
    fun `un nome non valido non si chiede a nessuno e passa all'IP salvato`() {
        val asked = AtomicInteger()
        val r = ServerAddress({ asked.incrementAndGet(); listOf("203.0.113.5") }, { asked.incrementAndGet(); listOf("203.0.113.6") }, memory)
        listOf("", "  ", "server example.com", "server..example.com", "-server.example.com", "server-.example.com",
            "a".repeat(64) + ".example.com", ("a".repeat(60) + ".").repeat(5) + "com", "città.example.com", "server.example.com/x",
        ).forEach { assertNull(it, r.find(it)) }
        assertEquals(0, asked.get())
        assertTrue(ServerAddress.validName("server.example.com"))
        assertTrue(ServerAddress.validName("server.example.com."))
        assertTrue(ServerAddress.validName("_relay.server-1.example.com"))
    }

    // ---------- DNS-over-HTTPS: 64 KB e niente redirect ----------

    @Test
    fun `risposta del DoH oltre 64 KB - nessuna risposta, anche senza lunghezza dichiarata`() {
        val answer = """{"Status":0,"Answer":[{"type":1,"data":"203.0.113.9"}],"Comment":""""
        val big = answer + "x".repeat(Doh.MAX_BYTES.toInt()) + "\"}"
        val small = answer + "x".repeat(60 * 1024) + "\"}"
        assertEquals(64 * 1024L, Doh.MAX_BYTES)
        val tooBig = server(MockResponse().setBody(big))
        assertEquals(emptyList<String>(), Doh.lookup("server.example.com", OkHttpClient(), urls = listOf(tooBig.url("/a").toString())))
        val chunked = server(MockResponse().setChunkedBody(big, 4096))
        assertEquals(emptyList<String>(), Doh.lookup("server.example.com", OkHttpClient(), urls = listOf(chunked.url("/a").toString())))
        val fits = server(MockResponse().setBody(small))
        assertEquals(listOf("203.0.113.9"), Doh.lookup("server.example.com", OkHttpClient(), urls = listOf(fits.url("/a").toString())))
    }

    @Test
    fun `il DoH non segue i redirect`() {
        val target = server(MockResponse().setBody("""{"Status":0,"Answer":[{"type":1,"data":"203.0.113.9"}]}"""))
        val redirect = server(MockResponse().setResponseCode(302).setHeader("Location", target.url("/resolve").toString()))
        // Anche se il client passato li seguirebbe.
        val client = OkHttpClient.Builder().followRedirects(true).followSslRedirects(true).build()
        assertEquals(emptyList<String>(), Doh.lookup("server.example.com", client, urls = listOf(redirect.url("/dns-query").toString())))
        assertEquals(1, redirect.requestCount)
        assertEquals(0, target.requestCount)
    }

    // ---------- Salvataggio atomico ----------

    @Test
    fun `IP salvato in un file privato - si rilegge, solo pubblici, nessun file temporaneo rimasto`() {
        val file = File(folder.root, "indirizzi-server.txt")
        val m = FileAddressMemory(file)
        assertNull(m.get("server.example.com"))
        m.put("Server.Example.com", "203.0.113.5")
        m.put("vpn.example.net", "192.168.50.10")
        m.put("vpn.example.net", "0.0.0.0")
        m.put("server example.com", "203.0.113.8")
        assertEquals("203.0.113.5", FileAddressMemory(file).get("server.example.com"))
        assertNull(FileAddressMemory(file).get("vpn.example.net"))
        assertEquals("server.example.com 203.0.113.5\n", file.readText())
        m.put("server.example.com", "203.0.113.6")
        assertEquals("203.0.113.6", FileAddressMemory(file).get("SERVER.example.com"))
        assertEquals(listOf("indirizzi-server.txt"), folder.root.list()!!.toList())
    }

    @Test
    fun `file rovinato o enorme - vale come vuoto e il salvataggio dopo lo sostituisce intero`() {
        val file = File(folder.root, "indirizzi-server.txt")
        file.writeText("rovinato\nserver.example.com 10.0.0.1\nvpn.example.net 203.0.113.7\n\u0000\u0001 x y z\nserver.example.com\n")
        val m = FileAddressMemory(file)
        assertNull(m.get("server.example.com"))
        assertEquals("203.0.113.7", m.get("vpn.example.net"))
        m.put("server.example.com", "203.0.113.5")
        assertEquals("vpn.example.net 203.0.113.7\nserver.example.com 203.0.113.5\n", file.readText())
        file.writeText("server.example.com 203.0.113.5\n" + "x".repeat(70 * 1024))
        assertNull(FileAddressMemory(file).get("server.example.com"))
    }

    @Test
    fun `scrittura che non riesce - resta il file di prima, nessuna eccezione`() {
        val file = File(folder.root, "indirizzi-server.txt")
        val m = FileAddressMemory(file)
        m.put("server.example.com", "203.0.113.5")
        // Il file temporaneo non si può creare (al suo posto c'è una cartella con dentro un file).
        val blocker = File(folder.root, "indirizzi-server.txt.tmp").apply { mkdirs() }
        File(blocker, "dentro").writeText("x")
        m.put("server.example.com", "203.0.113.6")
        assertEquals("server.example.com 203.0.113.5\n", file.readText())
        assertEquals("203.0.113.5", FileAddressMemory(file).get("server.example.com"))
    }

    @Test
    fun `al massimo 32 nomi - escono i più vecchi`() {
        val file = File(folder.root, "indirizzi-server.txt")
        val m = FileAddressMemory(file)
        for (i in 1..40) m.put("s$i.example.com", "203.0.113.$i")
        val again = FileAddressMemory(file)
        assertNull(again.get("s8.example.com"))
        assertEquals("203.0.113.9", again.get("s9.example.com"))
        assertEquals("203.0.113.40", again.get("s40.example.com"))
        assertEquals(FileAddressMemory.MAX_NAMES, file.readLines().size)
    }

    // ---------- Attesa totale ----------

    @Test
    fun `i tempi - rete da sola 2 s, poi il DoH, al massimo 5 s, con la riaccensione entro 7 s`() {
        assertEquals(2_000, ServerAddress.HEAD_START_MS)
        assertEquals(3_000, Doh.TIMEOUT_MS)
        assertEquals(ServerAddress.HEAD_START_MS + Doh.TIMEOUT_MS, ServerAddress.LOOKUP_MS)
        assertTrue(ServerAddress.LOOKUP_MS + LateClose.SETTLE_MS <= 7_000)
        assertTrue(ServerAddress.NETWORK_TIMEOUT_MS <= ServerAddress.LOOKUP_MS)
    }

    @Test
    fun `la rete non risponde - il DoH parte dopo il vantaggio della rete e vince`() {
        val dohAt = AtomicLong()
        val begin = System.nanoTime()
        val r = ServerAddress({ Thread.sleep(10_000); listOf("203.0.113.5") }, { dohAt.set(ms(begin)); listOf("203.0.113.6") }, memory, headStartMs = 300, lookupMs = 2_000)
        assertEquals(FoundAddress("203.0.113.6", AddressSource.DoH), r.find("server.example.com"))
        val took = ms(begin)
        assertTrue("il DoH è partito a ${dohAt.get()} ms", dohAt.get() in 250..1_000)
        assertTrue("ha aspettato $took ms", took < 1_500)
    }

    @Test
    fun `la rete dice subito di no - il DoH parte subito`() {
        val dohAt = AtomicLong()
        val begin = System.nanoTime()
        val r = ServerAddress({ throw UnknownHostException() }, { dohAt.set(ms(begin)); listOf("203.0.113.6") }, memory, headStartMs = 2_000, lookupMs = 5_000)
        assertEquals(AddressSource.DoH, r.find("server.example.com")?.source)
        assertTrue("il DoH è partito a ${dohAt.get()} ms", dohAt.get() < 1_000)
    }

    @Test
    fun `nessuno risponde - dopo l'attesa massima l'IP salvato, senza aspettare i lenti`() {
        memory.saved["server.example.com"] = "203.0.113.5"
        val begin = System.nanoTime()
        val r = ServerAddress({ Thread.sleep(10_000); emptyList() }, { Thread.sleep(10_000); emptyList() }, memory, headStartMs = 200, lookupMs = 600)
        assertEquals(FoundAddress("203.0.113.5", AddressSource.Saved), r.find("server.example.com"))
        val took = ms(begin)
        assertTrue("ha aspettato $took ms", took in 500..2_000)
        // Con meno tempo rimasto nel giro (un'altra ricerca prima), si aspetta meno; con niente, subito l'IP salvato.
        val second = System.nanoTime()
        assertEquals(AddressSource.Saved, r.find("server.example.com", waitMs = 150)?.source)
        assertTrue(ms(second) < 500)
        val none = System.nanoTime()
        assertEquals(AddressSource.Saved, r.find("server.example.com", waitMs = 0)?.source)
        assertTrue(ms(none) < 100)
    }

    @Test
    fun `stesso nome chiesto insieme (relay e UDP) - una sola ricerca`() {
        val asked = AtomicInteger()
        val r = ServerAddress({ asked.incrementAndGet(); Thread.sleep(300); listOf("203.0.113.5") }, { emptyList() }, memory)
        val ready = CountDownLatch(1)
        val results = ConcurrentHashMap<Int, FoundAddress>()
        val threads = (1..3).map { i -> Thread { ready.await(); r.find("server.example.com")?.let { results[i] = it } }.apply { start() } }
        ready.countDown()
        threads.forEach { it.join(3_000) }
        assertEquals(1, asked.get())
        assertEquals(3, results.size)
        assertTrue(results.values.all { it == FoundAddress("203.0.113.5", AddressSource.Network) })
        // Finita, la prossima ricerca chiede di nuovo.
        r.find("server.example.com")
        assertEquals(2, asked.get())
    }
}
