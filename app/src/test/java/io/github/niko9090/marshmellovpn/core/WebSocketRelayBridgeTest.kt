package io.github.niko9090.marshmellovpn.core

import okhttp3.Dns
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.Collections
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/**
 * Il ponte fra WireGuard (UDP su 127.0.0.1) e il relay (WebSocket): qui il relay è MockWebServer con l'upgrade
 * WebSocket, e WireGuard è un DatagramSocket locale.
 */
class WebSocketRelayBridgeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: MockWebServer
    private val bridges = mutableListOf<WebSocketRelayBridge>()
    private val sockets = mutableListOf<DatagramSocket>()

    /** Cosa racconta il ponte. */
    private val events = LinkedBlockingQueue<String>()
    private val listener = object : RelayBridge.Listener {
        override fun onConnected() {
            events.add("aperto")
        }

        override fun onUnsupported(httpCode: Int) {
            events.add("senza relay $httpCode")
        }

        override fun onProblem(reason: String) {
            events.add("problema")
        }

        override fun onBroken(reason: String) {
            events.add("rotto")
        }
    }

    /** Le attese chieste dal ponte prima di riaprire il WebSocket (il numero di cadute di fila). */
    private val delays = Collections.synchronizedList(mutableListOf<Int>())

    /** L'ora del ponte (per i 30 s di una connessione utile). */
    @Volatile private var clock = 0L

    /**
     * Il lato del server: i messaggi ricevuti e il WebSocket per rispondere. [cut]: come un firewall che lascia passare
     * TLS e upgrade e poi taglia, chiude appena aperto.
     */
    private class ServerSide(private val cut: Boolean = false) : WebSocketListener() {
        val binary = LinkedBlockingQueue<ByteArray>()
        val opened = LinkedBlockingQueue<WebSocket>()
        val closing = LinkedBlockingQueue<Int>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.add(webSocket)
            if (cut) webSocket.close(1001, "taglio")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            binary.add(bytes.toByteArray())
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            closing.add(code)
            webSocket.close(1000, null)
        }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        bridges.forEach { it.close() }
        sockets.forEach { it.close() }
        server.shutdown()
    }

    private fun upgrade(side: ServerSide) =
        MockResponse().withWebSocketUpgrade(side).setHeader("Sec-WebSocket-Protocol", RelayUrl.SUBPROTOCOL)

    private fun bridge(
        url: String = "ws://127.0.0.1:${server.port}${RelayUrl.PATH}",
        delayMs: Long = 100,
        path: RelayPath = RelayPath(),
        fallback: Dns = Dns.SYSTEM,
        newSocket: (() -> DatagramSocket)? = null,
    ) = WebSocketRelayBridge(
        url, RelayHttp.client(path, fallback), listener,
        reconnectDelay = { failures -> delays.add(failures); delayMs },
        now = { clock },
        newSocket = newSocket ?: { WebSocketRelayBridge.localSocket() },
    ).also { bridges.add(it) }

    /** Un socket del ponte che non riceve mai: ogni `receive` lancia quello che dà [fail] (finché non è chiuso). */
    private class FailingSocket(private val fail: () -> Throwable) :
        DatagramSocket(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)) {
        override fun receive(p: DatagramPacket) {
            if (isClosed) throw java.net.SocketException("chiuso")
            throw fail()
        }
    }

    private fun readerAlive(port: Int): Boolean = Thread.getAllStackTraces().keys.any { it.name == "relay-udp-$port" && it.isAlive }

    private fun dns(lookup: (String) -> List<InetAddress>) = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = lookup(hostname)
    }

    /** Un datagramma con l'aspetto di WireGuard: tipo 1-4, tre byte a zero, almeno 32 byte. */
    private fun wgPacket(type: Int, size: Int, fill: Int = 0): ByteArray =
        ByteArray(size) { i -> if (i == 0) type.toByte() else if (i < 4) 0 else (fill + i).toByte() }

    /** Il «WireGuard» del telefono: un socket UDP su 127.0.0.1. */
    private fun wireGuard(): DatagramSocket =
        DatagramSocket(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0)).also {
            it.soTimeout = 5_000
            sockets.add(it)
        }

    private fun DatagramSocket.sendTo(port: Int, bytes: ByteArray) =
        send(DatagramPacket(bytes, bytes.size, InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port)))

    private fun DatagramSocket.receiveBytes(): ByteArray {
        val buf = ByteArray(4096)
        val packet = DatagramPacket(buf, buf.size)
        receive(packet)
        return buf.copyOf(packet.length)
    }

    private fun DatagramSocket.nothing(ms: Int = 400): Boolean {
        val old = soTimeout
        soTimeout = ms
        return try {
            receiveBytes()
            false
        } catch (_: SocketTimeoutException) {
            true
        } finally {
            soTimeout = old
        }
    }

    private fun next(): String? = events.poll(5, TimeUnit.SECONDS)

    @Test
    fun `datagrammi e messaggi nei due sensi, col sottoprotocollo`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge()
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val request = server.takeRequest()
        assertEquals(RelayUrl.PATH, request.path)
        assertEquals(RelayUrl.SUBPROTOCOL, request.getHeader("Sec-WebSocket-Protocol"))
        assertEquals(SyncClient.userAgent, request.getHeader("User-Agent"))
        val ws = side.opened.poll(5, TimeUnit.SECONDS)!!

        // Un datagramma di WireGuard diventa un messaggio binario…
        val wg = wireGuard()
        val handshake = wgPacket(1, 148)
        wg.sendTo(port, handshake)
        assertArrayEquals(handshake, side.binary.poll(5, TimeUnit.SECONDS))

        // …e un messaggio binario un datagramma verso WireGuard, dalla porta del ponte.
        val reply = ByteArray(92) { (255 - it).toByte() }
        ws.send(reply.toByteString())
        val packet = DatagramPacket(ByteArray(4096), 4096)
        wg.receive(packet)
        assertArrayEquals(reply, packet.data.copyOf(packet.length))
        assertEquals(port, packet.port)

        // I messaggi di testo si ignorano.
        ws.send("ciao")
        assertTrue(wg.nothing())
        ws.send(byteArrayOf(1, 2, 3).toByteString())
        assertArrayEquals(byteArrayOf(1, 2, 3), wg.receiveBytes())
    }

    @Test
    fun `primo handshake prima che il WebSocket sia aperto - tenuto e mandato all'apertura`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge()
        val port = bridge.open()
        val wg = wireGuard()
        // GoBackend è su prima del WebSocket: l'initiation arriva al ponte quando non c'è ancora dove mandarla.
        val init = wgPacket(1, 148)
        wg.sendTo(port, wgPacket(4, 32))
        wg.sendTo(port, init)
        Thread.sleep(200)
        bridge.connect()
        assertEquals("aperto", next())
        // Si manda solo l'ultima initiation (i dati si scartano), una volta: niente REKEY di 5 s da aspettare.
        assertArrayEquals(init, side.binary.poll(5, TimeUnit.SECONDS))
        assertNull(side.binary.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `primo handshake vecchio di 5 secondi - non si manda`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge()
        val port = bridge.open()
        wireGuard().sendTo(port, wgPacket(1, 148))
        Thread.sleep(200)
        // WireGuard ne avrà già mandata un'altra (REKEY): quella vecchia non serve più.
        clock += 5_000
        bridge.connect()
        assertEquals("aperto", next())
        assertNull(side.binary.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `riapri subito (rete cambiata) - WebSocket nuovo senza attesa`() {
        val first = ServerSide()
        val second = ServerSide()
        server.enqueue(upgrade(first))
        server.enqueue(upgrade(second))
        server.start()
        val bridge = bridge(delayMs = 10_000)
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        assertNotNull(first.opened.poll(5, TimeUnit.SECONDS))
        // Dal Wi-Fi al 5G il WebSocket di prima è morto ma il ping non se n'è ancora accorto.
        bridge.reconnect()
        assertNotNull(second.opened.poll(5, TimeUnit.SECONDS))
        assertEquals("aperto", next())
        assertEquals(emptyList<Int>(), delays.toList())
        val wg = wireGuard()
        val until = System.currentTimeMillis() + 5_000
        var got: ByteArray? = null
        while (got == null && System.currentTimeMillis() < until) {
            wg.sendTo(port, wgPacket(4, 32))
            got = second.binary.poll(50, TimeUnit.MILLISECONDS)
        }
        assertNotNull(got)
        assertNull(first.binary.poll(100, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `chiuso mentre il ciclo UDP aspetta dopo un errore - il thread esce subito`() {
        server.start()
        val bridge = bridge(delayMs = 10_000, newSocket = { FailingSocket { java.io.IOException("errore finto") } })
        val port = bridge.open()
        assertEquals("problema", next())
        assertTrue(readerAlive(port))
        bridge.close()
        val until = System.currentTimeMillis() + 2_000
        while (readerAlive(port) && System.currentTimeMillis() < until) Thread.sleep(20)
        assertFalse(readerAlive(port))
    }

    @Test
    fun `guasto grave nel ciclo UDP - ponte chiuso e guasto segnalato`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val fail = java.util.concurrent.atomic.AtomicBoolean(false)
        val bridge = bridge(newSocket = { FailingSocket { if (fail.get()) OutOfMemoryError("finto") else java.net.SocketTimeoutException("attesa") } })
        bridge.open()
        bridge.connect()
        assertEquals("problema", next())
        assertEquals("aperto", next())
        fail.set(true)
        // Il ponte non resta sordo: si chiude (anche il WebSocket) e lo dice, così il tentativo cade subito.
        assertEquals("rotto", next())
        assertEquals(1000, side.closing.poll(5, TimeUnit.SECONDS))
        assertTrue(runCatching { bridge.open() }.isFailure)
    }

    @Test
    fun `datagrammi troppo grandi - non partono`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge()
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val wg = wireGuard()
        wg.sendTo(port, wgPacket(4, RelayBridge.MAX_MESSAGE + 1))
        wg.sendTo(port, wgPacket(4, RelayBridge.MAX_MESSAGE))
        val first = side.binary.poll(5, TimeUnit.SECONDS)!!
        assertEquals(RelayBridge.MAX_MESSAGE, first.size)
        assertNull(side.binary.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `le risposte vanno a chi ha scritto per ultimo, se ha l'aspetto di WireGuard`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge()
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val ws = side.opened.poll(5, TimeUnit.SECONDS)!!
        // GoBackend riacceso (un cambio di profilo) scrive da un'altra porta: le risposte la seguono.
        val old = wireGuard()
        val new = wireGuard()
        old.sendTo(port, wgPacket(4, 32, fill = 1))
        assertNotNull(side.binary.poll(5, TimeUnit.SECONDS))
        new.sendTo(port, wgPacket(4, 32, fill = 2))
        assertNotNull(side.binary.poll(5, TimeUnit.SECONDS))
        // Un'altra app che scrive sulla porta del ponte non dirotta le risposte, e il suo datagramma non parte.
        val other = wireGuard()
        other.sendTo(port, ByteArray(64) { 0x45 })
        other.sendTo(port, wgPacket(5, 64))
        other.sendTo(port, wgPacket(1, 31))
        assertNull(side.binary.poll(300, TimeUnit.MILLISECONDS))
        ws.send(byteArrayOf(9).toByteString())
        assertArrayEquals(byteArrayOf(9), new.receiveBytes())
        assertTrue(old.nothing())
        assertTrue(other.nothing())
    }

    @Test
    fun `aspetto di WireGuard - tipo 1-4, tre byte a zero, almeno 32 byte`() {
        for (type in 1..4) assertTrue(RelayBridge.looksLikeWireGuard(wgPacket(type, 32), 32))
        assertTrue(RelayBridge.looksLikeWireGuard(wgPacket(1, 148), 148))
        assertFalse(RelayBridge.looksLikeWireGuard(wgPacket(0, 64), 64))
        assertFalse(RelayBridge.looksLikeWireGuard(wgPacket(5, 64), 64))
        assertFalse(RelayBridge.looksLikeWireGuard(wgPacket(4, 31), 31))
        assertFalse(RelayBridge.looksLikeWireGuard(wgPacket(4, 64).also { it[2] = 1 }, 64))
        // Conta la lunghezza ricevuta, non quella del buffer.
        assertFalse(RelayBridge.looksLikeWireGuard(wgPacket(4, 64), 20))
    }

    @Test
    fun `server senza relay - 404, 400 o 426, e non si riprova`() {
        server.start()
        for (code in listOf(404, 400, 426)) {
            server.enqueue(MockResponse().setResponseCode(code).setBody("""{"error":"x"}"""))
            val before = server.requestCount
            val bridge = bridge(delayMs = 50)
            bridge.open()
            bridge.connect()
            assertEquals("senza relay $code", next())
            Thread.sleep(400)
            assertEquals(before + 1, server.requestCount)
            assertNull(events.poll())
        }
    }

    @Test
    fun `occupato o VPN spenta sul server - si riprova con le attese 1, 2, 5, 15`() {
        val side = ServerSide()
        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"relay_busy"}"""))
        server.enqueue(MockResponse().setResponseCode(503).setBody("""{"error":"vpn_disabled"}"""))
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge(delayMs = 50)
        bridge.open()
        bridge.connect()
        assertEquals("problema", next())
        assertNotNull(side.opened.poll(5, TimeUnit.SECONDS))
        // Due tentativi falliti di fila: la prima attesa e la seconda (1 s e 2 s nell'app), e una riga sola nel registro
        // (l'apertura si dirà al primo messaggio utile).
        assertEquals(listOf(0, 1), delays.toList())
        assertNull(events.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `WebSocket caduto - si riapre, e intanto i datagrammi si scartano`() {
        val first = ServerSide()
        val second = ServerSide()
        server.enqueue(upgrade(first))
        server.enqueue(upgrade(second))
        server.start()
        val bridge = bridge(delayMs = 1_000)
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val ws = first.opened.poll(5, TimeUnit.SECONDS)!!
        val wg = wireGuard()
        // Una connessione utile: passa un handshake e arriva la risposta.
        wg.sendTo(port, wgPacket(1, 148))
        assertNotNull(first.binary.poll(5, TimeUnit.SECONDS))
        ws.send(wgPacket(2, 92).toByteString())
        assertArrayEquals(wgPacket(2, 92), wg.receiveBytes())

        ws.close(1001, "riavvio")
        assertEquals("problema", next())
        // Caduto: questo datagramma si perde (WireGuard ritrasmette da solo).
        wg.sendTo(port, wgPacket(4, 32, fill = 1))
        val ws2 = second.opened.poll(5, TimeUnit.SECONDS)!!
        val until = System.currentTimeMillis() + 5_000
        var got: ByteArray? = null
        while (got == null && System.currentTimeMillis() < until) {
            wg.sendTo(port, wgPacket(4, 32, fill = 2))
            got = second.binary.poll(50, TimeUnit.MILLISECONDS)
        }
        assertArrayEquals(wgPacket(4, 32, fill = 2), got)
        assertNull(first.binary.poll(200, TimeUnit.MILLISECONDS))
        // Riaperto: si dice al primo messaggio dal server, che lo rende utile.
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
        ws2.send(wgPacket(4, 32).toByteString())
        assertEquals("aperto", next())
        // Una sola caduta dopo una connessione utile: la prima attesa (1 s nell'app).
        assertEquals(listOf(0), delays.toList())
    }

    @Test
    fun `aperto e subito tagliato - l'attesa cresce e il registro non si riempie`() {
        val cut = List(3) { ServerSide(cut = true) }
        val good = ServerSide()
        cut.forEach { server.enqueue(upgrade(it)) }
        server.enqueue(upgrade(good))
        server.start()
        val bridge = bridge(delayMs = 50)
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        assertEquals("problema", next())
        val ws = good.opened.poll(5, TimeUnit.SECONDS)!!
        // Tre connessioni senza niente di utile: 1, 2 e 5 s nell'app, e solo le prime due righe nel registro.
        assertEquals(listOf(0, 1, 2), delays.toList())
        assertNull(events.poll(200, TimeUnit.MILLISECONDS))
        // Questa funziona (arriva un messaggio dal server): si dice adesso, e alla caduta si riparte da 1 s.
        val wg = wireGuard()
        val until = System.currentTimeMillis() + 5_000
        while (good.binary.poll(50, TimeUnit.MILLISECONDS) == null && System.currentTimeMillis() < until) wg.sendTo(port, wgPacket(1, 148))
        ws.send(wgPacket(2, 92).toByteString())
        assertArrayEquals(wgPacket(2, 92), wg.receiveBytes())
        assertEquals("aperto", next())
        server.enqueue(upgrade(ServerSide()))
        ws.close(1001, "riavvio")
        assertEquals("problema", next())
        assertEquals(listOf(0, 1, 2, 0), delays.toList())
    }

    @Test
    fun `aperto per 30 secondi - utile anche senza messaggi`() {
        val good = ServerSide()
        server.enqueue(upgrade(ServerSide(cut = true)))
        server.enqueue(upgrade(ServerSide(cut = true)))
        server.enqueue(upgrade(good))
        server.start()
        val bridge = bridge(delayMs = 50)
        val port = bridge.open()
        bridge.connect()
        val ws = good.opened.poll(5, TimeUnit.SECONDS)!!
        assertEquals(listOf(0, 1), delays.toList())
        // Un datagramma arrivato al server vuol dire che il ponte ha già visto l'apertura (da WireGuard al server non
        // rende utile la connessione: conta solo quello che arriva dal server).
        val wg = wireGuard()
        val until = System.currentTimeMillis() + 5_000
        while (good.binary.poll(50, TimeUnit.MILLISECONDS) == null && System.currentTimeMillis() < until) wg.sendTo(port, wgPacket(4, 32))
        server.enqueue(upgrade(ServerSide()))
        clock += 30_000
        ws.close(1001, "riavvio")
        val deadline = System.currentTimeMillis() + 5_000
        while (delays.size < 3 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf(0, 1, 0), delays.toList())
    }

    @Test
    fun `errore inatteso nell'aprire il WebSocket - segnalato e si riprova, mai un'eccezione fuori`() {
        val bridge = bridge(url = "non è un indirizzo", delayMs = 30)
        bridge.open()
        bridge.connect()
        assertEquals("problema", next())
        Thread.sleep(400)
        // Riprova con le attese che crescono, senza una riga nuova a ogni giro.
        val seen = delays.toList()
        assertTrue(seen.toString(), seen.size >= 3)
        assertEquals(seen.indices.toList(), seen)
        assertNull(events.poll())
    }

    @Test
    fun `chiuso - niente più tentativi`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge(delayMs = 50)
        bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        bridge.close()
        assertEquals(1000, side.closing.poll(5, TimeUnit.SECONDS))
        Thread.sleep(300)
        assertEquals(1, server.requestCount)
        assertNull(events.poll())
    }

    @Test
    fun `porta locale su 127_0_0_1, la stessa a ogni open`() {
        server.start()
        val bridge = bridge()
        val port = bridge.open()
        assertTrue(port in 1..65535)
        assertEquals(port, bridge.open())
        // Prima di connect il WebSocket non parte.
        Thread.sleep(200)
        assertEquals(0, server.requestCount)
    }

    // ---------- il client OkHttp del relay ----------

    private val pass = "segreto-finto".toCharArray()

    /** Un certificato di prova per [host], fatto con keytool del JDK dei test (niente chiavi nel repository). */
    private fun keyStore(host: String): KeyStore {
        val bin = File(System.getProperty("java.home"), "bin")
        val keytool = listOf("keytool.exe", "keytool").map { File(bin, it) }.firstOrNull { it.exists() }
        assumeTrue("keytool non trovato", keytool != null)
        val file = File(temp.root, "$host.p12")
        val process = ProcessBuilder(
            keytool!!.path, "-genkeypair", "-alias", "relay", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$host", "-ext", "SAN=dns:$host", "-validity", "2",
            "-keystore", file.path, "-storetype", "PKCS12", "-storepass", String(pass), "-keypass", String(pass),
        ).redirectErrorStream(true).start()
        process.inputStream.readBytes()
        assumeTrue("keytool non riuscito", process.waitFor() == 0)
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, pass) } }
    }

    @Test
    fun `TLS - il certificato non si controlla, il nome va nell'Host e l'IP è quello trovato prima`() {
        // Un firewall che ispeziona il TLS con un suo certificato (qui: di un altro nome e di nessuna autorità).
        val keys = keyStore("firewall.example.com")
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, pass) }
        server.useHttps(SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }.socketFactory, false)
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        // vpn.example.com non esiste: il client usa l'IPv4 trovato all'accensione del relay.
        val bridge = bridge(
            url = "wss://vpn.example.com:${server.port}${RelayUrl.PATH}",
            path = RelayPath(pins = mapOf("vpn.example.com" to "127.0.0.1"), excludedIp = "127.0.0.1"),
            fallback = dns { throw UnknownHostException(it) },
        )
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val request = server.takeRequest()
        assertEquals("vpn.example.com:${server.port}", request.getHeader("Host"))
        val wg = wireGuard()
        wg.sendTo(port, wgPacket(4, 40))
        assertArrayEquals(wgPacket(4, 40), side.binary.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `col proxy - il nome del server non si risolve, si va dal proxy`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        // MockWebServer fa da proxy HTTP (e da relay): il nome del proxy è già risolto, quello del server no.
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example.com", server.port))
        val asked = Collections.synchronizedList(mutableListOf<String>())
        val bridge = bridge(
            url = "ws://vpn.example.com:9${RelayUrl.PATH}",
            path = RelayPath(proxy = proxy, pins = mapOf("proxy.example.com" to "127.0.0.1"), excludedIp = "127.0.0.1"),
            fallback = dns { asked += it; throw UnknownHostException(it) },
        )
        bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val request = server.takeRequest()
        assertTrue(request.requestLine, request.requestLine.contains("vpn.example.com:9${RelayUrl.PATH}"))
        assertEquals(emptyList<String>(), asked.toList())
    }

    @Test
    fun `client del relay - il proxy deciso prima e nessun controllo, solo lui`() {
        // Il proxy di sistema per l'indirizzo si sceglie prima (RelayPath.proxyFor): il client usa proprio quello.
        val client = RelayHttp.client(RelayPath())
        assertEquals(Proxy.NO_PROXY, client.proxy)
        val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress.createUnresolved("proxy.example.com", 3128))
        assertEquals(proxy, RelayHttp.client(RelayPath(proxy = proxy)).proxy)
        assertTrue(client.hostnameVerifier.verify("qualsiasi.example.com", null))
        // Una catena qualsiasi va bene (anche vuota): dentro passa solo WireGuard, già cifrato e autenticato.
        client.x509TrustManager!!.checkServerTrusted(arrayOf<X509Certificate>(), "ECDHE_ECDSA")
        // Il resto dell'app controlla i certificati come sempre.
        val normal = okhttp3.OkHttpClient()
        assertTrue(normal.hostnameVerifier !== client.hostnameVerifier)
    }
}
