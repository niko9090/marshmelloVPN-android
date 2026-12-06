package io.github.niko9090.marshmellovpn.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/**
 * Lo stesso account importato di nuovo con un altro nome del telefono: dopo la registrazione nuova quella vecchia va
 * tolta, altrimenti resta nell'account un dispositivo fantasma che non si collega mai.
 */
class OldRegistrationTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
    }

    @After
    fun tearDown() {
        server.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    private class Vault(override val serverUrl: String, var tok: String? = "tok-nuovo") : AccountVault {
        override val username = "mario"
        override fun password() = "pw"
        override fun token() = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }

    private fun session(url: String = server.url("/").toString()) = AccountSession(Vault(url), { "Telefono nuovo" }, iterations = 10)

    @Test
    fun `nome diverso - si toglie la registrazione vecchia con la sessione nuova`() {
        server.enqueue(MockResponse().setResponseCode(204))
        assertNull(OldRegistration.removeAfterRename(session(), "Telefono vecchio", "Telefono nuovo"))
        assertEquals(1, server.requestCount)
        val req = server.takeRequest()
        assertEquals("DELETE", req.method)
        assertEquals("/v1/vpn/devices/Telefono%20vecchio", req.path)
        assertEquals("Bearer tok-nuovo", req.getHeader("Authorization"))
    }

    @Test
    fun `stesso nome (anche con maiuscole diverse) - il server ha sostituito la chiave, non si toglie niente`() {
        assertNull(OldRegistration.removeAfterRename(session(), "Telefono", "Telefono"))
        assertNull(OldRegistration.removeAfterRename(session(), "telefono", "Telefono"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `nessun nome vecchio - niente da togliere`() {
        assertNull(OldRegistration.removeAfterRename(session(), null, "Telefono nuovo"))
        assertNull(OldRegistration.removeAfterRename(session(), " ", "Telefono nuovo"))
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `404 - era già sparita, va bene`() {
        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"not_found","message":"Dispositivo non trovato."}"""))
        assertNull(OldRegistration.removeAfterRename(session(), "Telefono vecchio", "Telefono nuovo"))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `altro errore del server - avviso con il nome vecchio`() {
        server.enqueue(MockResponse().setResponseCode(500))
        val warning = OldRegistration.removeAfterRename(session(), "Telefono vecchio", "Telefono nuovo")
        assertNotNull(warning)
        assertTrue(warning!!, warning.contains("«Telefono vecchio»"))
        assertTrue(warning, warning.endsWith("toglila da un PC."))
    }

    @Test
    fun `server che non risponde - avviso, nessuna eccezione`() {
        val closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}/" }
        val warning = OldRegistration.removeAfterRename(session(closed), "Telefono vecchio", "Telefono nuovo")
        assertNotNull(warning)
        assertTrue(warning!!, warning.contains("«Telefono vecchio»"))
    }
}
