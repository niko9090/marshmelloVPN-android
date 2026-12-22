package io.github.niko9090.marshmellovpn.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/**
 * L'indirizzo interno senza file di configurazione: se non ce n'è uno salvato, quello di base dentro il tunnel
 * (http://10.66.0.1:8787, il .1 della rete della VPN), per il ripiego di accesso, file e testi quando l'indirizzo
 * pubblico non risponde. Un «http://» parte sempre e solo dal tunnel acceso.
 */
class InsideFallbackTest {
    private lateinit var inside: MockWebServer

    /** L'indirizzo pubblico che non risponde (porta chiusa: niente inviato). */
    private lateinit var closed: String

    @Before
    fun setUp() {
        inside = MockWebServer().apply { start() }
        closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}/" }
    }

    @After
    fun tearDown() {
        inside.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private val profile = VpnProfile(deviceName = "Telefono", address = "10.66.0.9/32", allowedIPs = "10.66.0.0/24")

    // ---------- quale indirizzo ----------

    @Test
    fun `senza file - quello di base dentro il tunnel, ricavato dal profilo`() {
        assertEquals("http://10.66.0.1:8787/", PcList.insideFallback("", profile))
        assertEquals("http://10.77.0.1:8787/", PcList.insideFallback("", profile.copy(address = "10.77.3.9/32", allowedIPs = "10.77.0.0/16")))
    }

    @Test
    fun `quello del file resta com'è - le regole di sempre decidono se si usa`() {
        assertEquals("http://10.66.0.1:9000", PcList.insideFallback("http://10.66.0.1:9000", profile))
        // Anche uno di casa: non lo si sostituisce, e un «http://» fuori dal tunnel resta fermo ([CleartextPolicy]).
        assertEquals("http://192.168.50.10:8787", PcList.insideFallback("http://192.168.50.10:8787", profile))
    }

    @Test
    fun `primo accesso - senza profilo, o senza indirizzo, niente ripiego`() {
        assertEquals("", PcList.insideFallback("", null))
        assertEquals("", PcList.insideFallback("", VpnProfile(deviceName = "Telefono")))
        assertEquals("profilo .conf senza account", "", PcList.insideFallback("", profile.copy(manual = true)))
    }

    @Test
    fun `accesso - il ripiego di base solo per lo stesso server del profilo`() {
        val server = "https://server.example.com:8443"
        assertEquals("http://10.66.0.1:8787/", PcList.signInFallback("", server, "https://server.example.com:8443/", profile))
        assertEquals("un altro server: il suo 10.66.0.1 non è questo", "", PcList.signInFallback("", server, "https://altro.example.com", profile))
        assertEquals("primo accesso", "", PcList.signInFallback("", "", server, null))
        assertEquals("il file vince", "http://10.66.0.1:9000", PcList.signInFallback("http://10.66.0.1:9000", server, "https://altro.example.com", profile))
    }

    // ---------- il ripiego nella sessione ----------

    private class Vault(
        override val serverUrl: String,
        override val serverUrlInside: String = "",
        override val insideFallback: String = serverUrlInside,
        var tok: String? = "tok",
    ) : AccountVault {
        override val username = "mario"
        override fun password() = "pw"
        override fun token() = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }

    @Test
    fun `pubblico muto e nessun indirizzo salvato - si passa da quello di base col tunnel acceso`() {
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
        inside.enqueue(json(200, """{"devices":[]}"""))
        val vault = Vault(closed, serverUrlInside = "", insideFallback = inside.url("/").toString())
        val session = AccountSession(vault, { "Pixel" }, iterations = 10)
        assertTrue(session.call { c, t -> c.overviewWithLan(t) }.devices.isEmpty())
        assertEquals("/v1/vpn/overview", inside.takeRequest().path)
        assertEquals(inside.url("/").toString(), session.insideClient()?.baseUrl)
    }

    @Test
    fun `tunnel spento - l'http interno non parte, resta l'errore del pubblico`() {
        SyncClient.cleartextRoute = { host -> CleartextPolicy.route(host, tunnelUp = false, tunnelNetworks = emptyList()) }
        val vault = Vault("https://127.0.0.1:${ServerSocket(0).use { it.localPort }}/", insideFallback = "http://10.66.0.1:8787/")
        val session = AccountSession(vault, { "Pixel" }, iterations = 10)
        assertNull(session.insideClient())
        try {
            session.call { c, t -> c.overviewWithLan(t) }
            fail()
        } catch (e: SyncUnreachableException) {
            assertTrue(e !is CleartextBlockedException)
        }
    }

    @Test
    fun `vault di prima - senza la proprietà nuova il ripiego è l'indirizzo salvato`() {
        val old = object : AccountVault {
            override val serverUrl = "https://server.example.com"
            override val serverUrlInside = "http://10.66.0.1:8787"
            override val username = "mario"
            override fun password() = "pw"
            override fun token() = "tok"
            override fun saveToken(token: String?) {}
        }
        assertEquals("http://10.66.0.1:8787", old.insideFallback)
    }
}
