package io.github.niko9090.marshmellovpn.core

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
import java.net.ProxySelector
import java.net.SocketTimeoutException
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
    }

    /** Le attese chieste dal ponte prima di riaprire il WebSocket (il numero di cadute di fila). */
    private val delays = Collections.synchronizedList(mutableListOf<Int>())

    /** Il lato del server: i messaggi ricevuti e il WebSocket per rispondere. */
    private class ServerSide : WebSocketListener() {
        val binary = LinkedBlockingQueue<ByteArray>()
        val opened = LinkedBlockingQueue<WebSocket>()
        val closing = LinkedBlockingQueue<Int>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            opened.add(webSocket)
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

    private fun bridge(url: String = "ws://127.0.0.1:${server.port}${RelayUrl.PATH}", delayMs: Long = 100, host: String? = null, ip: String? = null) =
        WebSocketRelayBridge(url, RelayHttp.client(host, ip), listener, reconnectDelay = { failures -> delays.add(failures); delayMs })
            .also { bridges.add(it) }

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
        val handshake = ByteArray(148) { it.toByte() }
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
    fun `datagrammi troppo grandi - non partono`() {
        val side = ServerSide()
        server.enqueue(upgrade(side))
        server.start()
        val bridge = bridge()
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val wg = wireGuard()
        wg.sendTo(port, ByteArray(RelayBridge.MAX_MESSAGE + 1))
        wg.sendTo(port, ByteArray(RelayBridge.MAX_MESSAGE) { 7 })
        val first = side.binary.poll(5, TimeUnit.SECONDS)!!
        assertEquals(RelayBridge.MAX_MESSAGE, first.size)
        assertNull(side.binary.poll(300, TimeUnit.MILLISECONDS))
    }

    @Test
    fun `le risposte vanno a chi ha scritto per ultimo`() {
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
        old.sendTo(port, byteArrayOf(1))
        assertNotNull(side.binary.poll(5, TimeUnit.SECONDS))
        new.sendTo(port, byteArrayOf(2))
        assertNotNull(side.binary.poll(5, TimeUnit.SECONDS))
        ws.send(byteArrayOf(9).toByteString())
        assertArrayEquals(byteArrayOf(9), new.receiveBytes())
        assertTrue(old.nothing())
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
        assertEquals("problema", next())
        assertEquals("aperto", next())
        // Due tentativi falliti di fila: la prima attesa e la seconda (1 s e 2 s nell'app).
        assertEquals(listOf(0, 1), delays.toList())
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

        ws.close(1001, "riavvio")
        assertEquals("problema", next())
        // Caduto: questo datagramma si perde (WireGuard ritrasmette da solo).
        wg.sendTo(port, byteArrayOf(1))
        assertEquals("aperto", next())
        wg.sendTo(port, byteArrayOf(2))
        assertArrayEquals(byteArrayOf(2), second.binary.poll(5, TimeUnit.SECONDS))
        assertNull(first.binary.poll(200, TimeUnit.MILLISECONDS))
        assertNull(second.binary.poll(200, TimeUnit.MILLISECONDS))
        // Una sola caduta dopo un'apertura riuscita: la prima attesa (1 s nell'app).
        assertEquals(listOf(0), delays.toList())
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
        val bridge = bridge(url = "wss://vpn.example.com:${server.port}${RelayUrl.PATH}", host = "vpn.example.com", ip = "127.0.0.1")
        val port = bridge.open()
        bridge.connect()
        assertEquals("aperto", next())
        val request = server.takeRequest()
        assertEquals("vpn.example.com:${server.port}", request.getHeader("Host"))
        val wg = wireGuard()
        wg.sendTo(port, byteArrayOf(4, 2))
        assertArrayEquals(byteArrayOf(4, 2), side.binary.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `client del relay - proxy di sistema e nessun controllo, solo lui`() {
        val client = RelayHttp.client(null, null)
        assertNull(client.proxy)
        assertEquals(ProxySelector.getDefault(), client.proxySelector)
        assertTrue(client.hostnameVerifier.verify("qualsiasi.example.com", null))
        // Una catena qualsiasi va bene (anche vuota): dentro passa solo WireGuard, già cifrato e autenticato.
        client.x509TrustManager!!.checkServerTrusted(arrayOf<X509Certificate>(), "ECDHE_ECDSA")
        // Il resto dell'app controlla i certificati come sempre.
        val normal = okhttp3.OkHttpClient()
        assertTrue(normal.hostnameVerifier !== client.hostnameVerifier)
    }
}
