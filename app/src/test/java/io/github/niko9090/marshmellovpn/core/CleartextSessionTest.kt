package io.github.niko9090.marshmellovpn.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/** Le richieste «http://» fermate prima di partire, il ripiego sull'indirizzo interno e niente accesso in chiaro (N1, N1-bis). */
class CleartextSessionTest {
    private lateinit var server: MockWebServer

    /** Un indirizzo dove non risponde nessuno (porta chiusa: connessione rifiutata, niente inviato). */
    private lateinit var closed: String

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}/" }
    }

    @After
    fun tearDown() {
        server.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private class Vault(override val serverUrl: String, override val serverUrlInside: String = "", var tok: String? = "tok") : AccountVault {
        override val username = "mario"
        override fun password() = "pw"
        override fun token() = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }

    private fun session(vault: Vault, onSignIn: (String) -> Unit = {}) =
        AccountSession(vault, { "Pixel" }, iterations = 10, onSignInRequired = onSignIn)

    @Test
    fun `http fermato - la richiesta non parte`() {
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
        try {
            SyncClient(server.url("/").toString()).overview("tok")
            fail()
        } catch (e: CleartextBlockedException) {
            assertEquals(CleartextPolicy.BLOCKED_TEXT, e.message)
            assertTrue(e.nothingSent())
            assertEquals(CleartextPolicy.BLOCKED_TEXT, DashboardModel.fromError(e).message)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `fuori dal tunnel nessun accesso e nessun token, e non si chiede la password`() {
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
        var asked = false
        val vault = Vault(server.url("/").toString(), tok = null)
        try {
            session(vault) { asked = true }.renew(null)
            fail()
        } catch (e: CleartextBlockedException) {
            assertTrue(e.nothingSent())
        }
        try {
            session(Vault(server.url("/").toString())) { asked = true }.call { c, t -> c.overview(t) }
            fail()
        } catch (_: CleartextBlockedException) {
        }
        // Né /v1/login con il segreto di accesso né chiamate col token; e nessuna richiesta della password (che partirebbe in chiaro).
        assertEquals(0, server.requestCount)
        assertFalse(asked)
    }

    @Test
    fun `dentro il tunnel il nuovo accesso automatico c'è`() {
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
        val vault = Vault(server.url("/").toString())
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(json(200, """{"token":"nuovo"}"""))
        server.enqueue(json(200, """{"devices":[]}"""))
        assertEquals(0, session(vault).call { c, t -> c.overview(t) }.size)
        assertEquals("nuovo", vault.tok)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `principale che non risponde - ripiego sull'interno solo con la VPN accesa`() {
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
        val vault = Vault(closed, serverUrlInside = server.url("/").toString())
        server.enqueue(json(200, """{"devices":[]}"""))
        assertEquals(0, session(vault).call { c, t -> c.overview(t) }.size)
        assertEquals(1, server.requestCount)

        // VPN spenta: il principale «http://» non parte e l'interno non si usa.
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
        try {
            session(vault).call { c, t -> c.overview(t) }
            fail()
        } catch (e: SyncUnreachableException) {
            assertTrue(e is CleartextBlockedException)
        }
        assertEquals(1, server.requestCount)
        assertNull(session(vault).insideClient())
    }

    @Test
    fun `un errore del server non passa all'interno`() {
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
        val inside = MockWebServer().apply { start() }
        try {
            val vault = Vault(server.url("/").toString(), serverUrlInside = inside.url("/x/").toString())
            server.enqueue(MockResponse().setResponseCode(502))
            try {
                session(vault).call { c, t -> c.overview(t) }
                fail()
            } catch (e: SyncUnreachableException) {
                assertTrue(e.serverDown)
                assertFalse(e.nothingSent())
            }
            assertEquals(0, inside.requestCount)
        } finally {
            inside.shutdown()
        }
    }

    @Test
    fun `l'interno si usa solo se diverso dal principale e permesso`() {
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
        assertNull(session(Vault(server.url("/").toString(), serverUrlInside = server.url("/").toString())).insideClient())
        assertNull(session(Vault(server.url("/").toString())).insideClient())
        assertTrue(SyncClient.insideUsable("https://vpn.example.com"))
        assertTrue(SyncClient.insideUsable("http://10.66.0.1:8787"))
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
        assertFalse(SyncClient.insideUsable("http://10.66.0.1:8787"))
        assertTrue(SyncClient.insideUsable("https://vpn.example.com"))
    }
}
