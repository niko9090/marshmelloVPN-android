package io.github.niko9090.marshmellovpn.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.security.KeyStore
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * La prova della rete di casa (R1): GET /health con il nome pubblico del server, ma verso l'IP dell'endpoint di casa.
 * Qui il «server di casa» è MockWebServer su 127.0.0.1 e il nome finto vpn.example.com si risolve lì.
 */
class HomeProbeTest {
    @get:Rule
    val temp = TemporaryFolder()

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun url(scheme: String = "http"): HttpUrl = "$scheme://vpn.example.com:${server.port}/health".toHttpUrl()

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun `indirizzo della prova - solo https, con nome e porta pubblici`() {
        assertEquals("https://vpn.example.com:8443/health", HomeProbe.healthUrl("https://vpn.example.com:8443").toString())
        assertEquals("https://vpn.example.com/health", HomeProbe.healthUrl("https://vpn.example.com/").toString())
        assertNull(HomeProbe.healthUrl("http://192.168.1.10:8080"))
        // Server scritto come IP: OkHttp non chiede il Dns e il certificato non dimostra niente, quindi niente prova.
        assertNull(HomeProbe.healthUrl("https://203.0.113.5:8443"))
        assertNull(HomeProbe.healthUrl("https://[2001:db8::1]:8443"))
        assertNull(HomeProbe.healthUrl(""))
        assertNull(HomeProbe.healthUrl("non è un indirizzo"))
    }

    @Test
    fun `risposta giusta - 200 e status ok`() {
        assertTrue(HomeProbe.isHealthy(200, """{"status":"ok","version":"1.4.0"}"""))
        assertFalse(HomeProbe.isHealthy(200, """{"status":"down"}"""))
        assertFalse(HomeProbe.isHealthy(200, "<html>router</html>"))
        assertFalse(HomeProbe.isHealthy(200, ""))
        assertFalse(HomeProbe.isHealthy(503, """{"status":"ok"}"""))
        assertFalse(HomeProbe.isHealthy(302, ""))
    }

    @Test
    fun `server di casa che risponde - il nome pubblico arriva all'IP di casa`() {
        server.enqueue(json(200, """{"status":"ok","version":"1.4.0"}"""))
        server.start()
        assertTrue(HomeProbe.check(url(), "127.0.0.1"))
        val req = server.takeRequest()
        assertEquals("/health", req.path)
        assertEquals("vpn.example.com:${server.port}", req.getHeader("Host"))
    }

    @Test
    fun `qualcuno risponde ma non è il server - no`() {
        server.enqueue(json(200, "<html>Pagina del router</html>"))
        server.start()
        assertFalse(HomeProbe.check(url(), "127.0.0.1"))
    }

    @Test
    fun `nessuna risposta - no, entro i 3 secondi`() {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        server.start()
        val start = System.currentTimeMillis()
        assertFalse(HomeProbe.check(url(), "127.0.0.1"))
        val elapsed = System.currentTimeMillis() - start
        assertTrue("durata $elapsed ms", elapsed < 4_500)
    }

    @Test
    fun `porta chiusa - no`() {
        val port = ServerSocket(0).use { it.localPort }
        assertFalse(HomeProbe.check("http://vpn.example.com:$port/health".toHttpUrl(), "127.0.0.1"))
    }

    @Test
    fun `server scritto come IP - no, senza provare`() {
        server.enqueue(json(200, """{"status":"ok"}"""))
        server.start()
        assertFalse(HomeProbe.check("http://127.0.0.1:${server.port}/health".toHttpUrl(), "127.0.0.1"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `IP non valido - no, senza provare`() {
        server.start()
        assertFalse(HomeProbe.check(url(), "nas.local"))
        assertEquals(0, server.requestCount)
    }

    // ---------- https: il certificato si controlla con il nome pubblico ----------

    private val pass = "segreto-finto".toCharArray()

    /** Un certificato di prova per [host], fatto con keytool del JDK dei test (niente chiavi nel repository). */
    private fun keyStore(host: String): KeyStore {
        val bin = File(System.getProperty("java.home"), "bin")
        val keytool = listOf("keytool.exe", "keytool").map { File(bin, it) }.firstOrNull { it.exists() }
        assumeTrue("keytool non trovato", keytool != null)
        val file = File(temp.root, "$host.p12")
        val process = ProcessBuilder(
            keytool!!.path, "-genkeypair", "-alias", "casa", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$host", "-ext", "SAN=dns:$host", "-validity", "2",
            "-keystore", file.path, "-storetype", "PKCS12", "-storepass", String(pass), "-keypass", String(pass),
        ).redirectErrorStream(true).start()
        process.inputStream.readBytes()
        assumeTrue("keytool non riuscito", process.waitFor() == 0)
        return KeyStore.getInstance("PKCS12").apply { file.inputStream().use { load(it, pass) } }
    }

    private fun serveHttps(keys: KeyStore) {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, pass) }
        val context = SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
        server.useHttps(context.socketFactory, false)
    }

    /** Il telefono si fida del certificato di prova come se fosse firmato da un'autorità vera. */
    private fun trusting(keys: KeyStore): HomeProbe.Tls {
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("casa", keys.getCertificate("casa"))
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        val context = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), null) }
        return HomeProbe.Tls(context.socketFactory, tm)
    }

    @Test
    fun `https con il certificato del nome pubblico - si`() {
        val keys = keyStore("vpn.example.com")
        serveHttps(keys)
        server.enqueue(json(200, """{"status":"ok"}"""))
        server.start()
        assertTrue(HomeProbe.check(url("https"), "127.0.0.1", tls = trusting(keys)))
    }

    @Test
    fun `https con il certificato di un altro nome - no, anche se valido`() {
        // Un altro server alla stessa 192.168.1.x di un'altra casa: certificato valido, ma non per il nome del nostro server.
        val keys = keyStore("altro.example.com")
        serveHttps(keys)
        server.enqueue(json(200, """{"status":"ok"}"""))
        server.start()
        assertFalse(HomeProbe.check(url("https"), "127.0.0.1", tls = trusting(keys)))
    }
}
