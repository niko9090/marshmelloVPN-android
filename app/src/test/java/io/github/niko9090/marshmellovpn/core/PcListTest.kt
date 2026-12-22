package io.github.niko9090.marshmellovpn.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.ServerSocket

/** L'elenco dei PC solo dall'indirizzo interno, attraverso il tunnel (rdpm-sync 1.6.0), e mai da quello pubblico. */
class PcListTest {
    private lateinit var public: MockWebServer
    private lateinit var inside: MockWebServer

    @Before
    fun setUp() {
        public = MockWebServer().apply { start() }
        inside = MockWebServer().apply { start() }
        // Nelle prove l'«http://» interno passa: come col tunnel acceso.
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
    }

    @After
    fun tearDown() {
        public.shutdown()
        inside.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private class Vault(override val serverUrl: String, var tok: String? = "tok") : AccountVault {
        override val username = "mario"
        override fun password() = "pw"
        override fun token() = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }

    private val pc = """{"name":"Fisso","address":"10.66.0.2/32","connected":true,"lastContact":null}"""

    // ---------- l'indirizzo interno ----------

    @Test
    fun `indirizzo interno - di base il primo della rete della VPN, porta 8787`() {
        assertEquals("http://10.66.0.1:8787/", PcList.insideUrl("", "10.66.0.9/32", "10.66.0.0/24"))
        assertEquals("con l'uscita da casa", "http://10.66.0.1:8787/", PcList.insideUrl("", "10.66.0.9/32", "0.0.0.0/0, 10.66.0.0/24"))
        assertEquals("senza la rete nel profilo, la /24 del telefono", "http://10.66.0.1:8787/", PcList.insideUrl("", "10.66.0.9", ""))
        assertEquals("una rete /16", "http://10.77.0.1:8787/", PcList.insideUrl("", "10.77.3.9/32", "10.77.0.0/16"))
        assertEquals("indirizzo del telefono illeggibile", "http://10.66.0.1:8787/", PcList.insideUrl("", "", ""))
    }

    @Test
    fun `indirizzo interno - quello del file solo se sta nella rete della VPN`() {
        assertEquals("http://10.66.0.1:8787/", PcList.insideUrl("http://10.66.0.1:8787", "10.66.0.9/32", "10.66.0.0/24"))
        assertEquals("http://10.66.0.5:9000/", PcList.insideUrl("http://10.66.0.5:9000/", "10.66.0.9/32", "10.66.0.0/24"))
        // Un indirizzo di casa o pubblico non passa dal tunnel (o il server non lo vede arrivare dalla VPN): quello di base.
        assertEquals("http://10.66.0.1:8787/", PcList.insideUrl("http://192.168.50.10:8787", "10.66.0.9/32", "10.66.0.0/24"))
        assertEquals("http://10.66.0.1:8787/", PcList.insideUrl("https://server.example.com:8443", "10.66.0.9/32", "10.66.0.0/24"))
        assertEquals("http://10.66.0.1:8787/", PcList.insideUrl("http://203.0.113.5:8787", "10.66.0.9/32", "10.66.0.0/24"))
        assertEquals("http://10.66.0.1:8787/", PcList.insideUrl("non è un indirizzo", "10.66.0.9/32", "10.66.0.0/24"))
    }

    @Test
    fun `si chiede l'elenco solo col tunnel collegato`() {
        assertTrue(PcList.shouldAsk(VpnState.Collegata))
        assertTrue("appena acceso, in attesa della risposta", PcList.shouldAsk(VpnState.Collegamento))
        for (s in listOf(VpnState.Spenta, VpnState.NonRaggiungibile, VpnState.MaiRisposto, VpnState.Errore, VpnState.Scollegamento)) {
            assertFalse(s.name, PcList.shouldAsk(s))
        }
    }

    // ---------- la risposta ----------

    @Test
    fun `vpnRequired - vero, falso, assente con un server vecchio`() {
        val client = SyncClient(inside.url("/").toString())
        inside.enqueue(json(200, """{"network":"10.66.0.0/24","lanEndpoint":"192.168.50.10:51820","devices":[$pc],"vpnRequired":false}"""))
        val via = client.overviewWithLan("tok")
        assertEquals(false, via.vpnRequired)
        assertEquals(PcList.Inside.Devices(via.devices), PcList.fromInside(via))
        assertEquals(1, via.devices.size)

        // Da fuori (o un server che non riconosce la VPN): elenco vuoto, ma lanEndpoint c'è.
        inside.enqueue(json(200, """{"network":"10.66.0.0/24","lanEndpoint":"192.168.50.10:51820","devices":[],"vpnRequired":true}"""))
        val outside = client.overviewWithLan("tok")
        assertEquals(true, outside.vpnRequired)
        assertEquals(PcList.Inside.NotRecognized, PcList.fromInside(outside))
        assertEquals("192.168.50.10:51820", outside.lanEndpoint)

        // rdpm-sync 1.5.0: niente campo, tutto come prima.
        inside.enqueue(json(200, """{"network":"10.66.0.0/24","devices":[$pc]}"""))
        val old = client.overviewWithLan("tok")
        assertNull(old.vpnRequired)
        assertEquals(PcList.Inside.Devices(old.devices), PcList.fromInside(old))

        // Un valore strano non vale «vero».
        inside.enqueue(json(200, """{"devices":[$pc],"vpnRequired":"true"}"""))
        assertNull(client.overviewWithLan("tok").vpnRequired)
    }

    @Test
    fun `senza elenco - si vede solo con la VPN accesa, ma l'accesso da rifare conta di più`() {
        val none = PcList.withoutList(null)
        assertEquals(DashboardStatus.VpnOnly, none.status)
        assertEquals("L'elenco dei PC si vede solo con la VPN accesa.", none.message)
        assertTrue(none.rows.isEmpty())
        assertEquals(DashboardStatus.VpnOnly, PcList.withoutList(SyncUnreachableException("giù")).status)
        assertEquals(DashboardStatus.VpnOnly, PcList.withoutList(SyncServerException(500, "error", "guasto")).status)
        assertEquals(DashboardStatus.Unauthorized, PcList.withoutList(SignInRequiredException("Accedi di nuovo.")).status)
        assertEquals(DashboardStatus.Disabled, PcList.withoutList(SyncServerException(503, "vpn_disabled", "spenta")).status)
    }

    // ---------- mai dall'indirizzo pubblico ----------

    @Test
    fun `indirizzo interno che non risponde - errore, e nessuna richiesta all'indirizzo pubblico`() {
        val closed = ServerSocket(0).use { "http://127.0.0.1:${it.localPort}/" }
        val session = AccountSession(Vault(public.url("/").toString()), { "Pixel" }, iterations = 10)
        try {
            session.callVia(SyncClient(closed, SyncClient.insideHttp(), SyncClient.INSIDE_CALL_SECONDS)) { c, t -> c.overviewWithLan(t) }
            fail()
        } catch (e: SyncUnreachableException) {
            assertTrue(e.nothingSent())
        }
        assertEquals(0, public.requestCount)
    }

    @Test
    fun `sessione scaduta - il nuovo accesso passa anch'esso dall'indirizzo interno, con lo stesso token prima`() {
        val vault = Vault(public.url("/").toString())
        val session = AccountSession(vault, { "Pixel" }, iterations = 10)
        inside.enqueue(json(401, """{"error":"unauthorized"}"""))
        inside.enqueue(json(200, """{"token":"nuovo"}"""))
        inside.enqueue(json(200, """{"devices":[$pc],"vpnRequired":false}"""))
        val answer = session.callVia(SyncClient(inside.url("/").toString())) { c, t -> c.overviewWithLan(t) }
        assertEquals(1, answer.devices.size)
        assertEquals("Bearer tok", inside.takeRequest().getHeader("Authorization"))
        assertEquals("/v1/login", inside.takeRequest().path)
        assertEquals("Bearer nuovo", inside.takeRequest().getHeader("Authorization"))
        assertEquals(0, public.requestCount)
    }

    @Test
    fun `indirizzo interno muto - si rinuncia in pochi secondi`() {
        inside.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val client = SyncClient(inside.url("/").toString(), SyncClient.insideHttp(), SyncClient.INSIDE_CALL_SECONDS)
        val start = System.nanoTime()
        try {
            client.overviewWithLan("tok")
            fail()
        } catch (_: SyncUnreachableException) {
        }
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue("dopo $seconds s", seconds < SyncClient.INSIDE_CALL_SECONDS + 1)
    }

    @Test
    fun `http fuori dal tunnel - l'indirizzo interno non si usa`() {
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
        assertFalse(SyncClient.insideUsable("http://10.66.0.1:8787/"))
        SyncClient.cleartextRoute = { host -> CleartextPolicy.route(host, tunnelUp = true, tunnelNetworks = listOf("10.66.0.0/24")) }
        assertTrue(SyncClient.insideUsable(PcList.insideUrl("", "10.66.0.9/32", "10.66.0.0/24")))
        SyncClient.cleartextRoute = { host -> CleartextPolicy.route(host, tunnelUp = false, tunnelNetworks = emptyList()) }
        assertFalse("VPN spenta", SyncClient.insideUsable(PcList.insideUrl("", "10.66.0.9/32", "10.66.0.0/24")))
    }

    // ---------- il resto ----------

    @Test
    fun `senza elenco il nome del telefono si controlla ogni 10 minuti o quando si chiede`() {
        assertTrue(PollSchedule.phoneCheckDue(asked = false, lastMs = null, nowMs = 5_000))
        assertFalse(PollSchedule.phoneCheckDue(asked = false, lastMs = 5_000, nowMs = 5_000 + 9 * 60_000))
        assertTrue(PollSchedule.phoneCheckDue(asked = false, lastMs = 5_000, nowMs = 5_000 + 10 * 60_000))
        assertTrue("«Aggiorna» o ritorno all'app", PollSchedule.phoneCheckDue(asked = true, lastMs = 5_000, nowMs = 6_000))
    }

    @Test
    fun `righe del registro`() {
        assertTrue(PcList.notRecognizedLine("http://10.66.0.1:8787/").contains("il server non riconosce la VPN"))
        assertTrue(PcList.notRecognizedLine("http://10.66.0.1:8787/").contains("http://10.66.0.1:8787 "))
        assertTrue(PcList.insideFailedLine("http://10.66.0.1:8787/", "il server non risponde").contains("mai dall'indirizzo pubblico"))
    }
}
