package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Instant

class SyncClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: SyncClient
    private val serverKey = "YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE="

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = SyncClient(server.url("/").toString())
        // MockWebServer parla «http://» su localhost: qui si fa come se fosse dentro il tunnel.
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
    }

    @After
    fun tearDown() {
        server.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
    private fun bodyOf(r: okhttp3.mockwebserver.RecordedRequest): JsonObject = Json.parseToJsonElement(r.body.readUtf8()) as JsonObject

    @Test
    fun `accesso - corpo e token`() {
        server.enqueue(json(200, """{"token":"tok-1","tokenType":"Bearer","expiresUtc":"2027-01-01T00:00:00+00:00","username":"mario"}"""))
        assertEquals("tok-1", client.login("mario", "segreto", "Pixel 8"))
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/v1/login", r.path)
        assertEquals("""{"username":"mario","password":"segreto","deviceName":"Pixel 8"}""", r.body.readUtf8())
        assertTrue(r.getHeader("Content-Type")!!.startsWith("application/json"))
    }

    @Test
    fun `registrazione - il codice solo se c'è`() {
        server.enqueue(json(201, """{"username":"mario"}"""))
        server.enqueue(json(201, """{"username":"anna"}"""))
        client.register("mario", "s1", "codice-finto")
        client.register("anna", "s2", " ")
        assertEquals("""{"username":"mario","password":"s1","registrationCode":"codice-finto"}""", server.takeRequest().body.readUtf8())
        assertEquals("""{"username":"anna","password":"s2"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun `errori per codice`() {
        server.enqueue(json(401, """{"error":"invalid_credentials","message":"Utente o password sbagliati."}"""))
        try {
            client.login("mario", "x", "t")
            fail()
        } catch (e: SyncServerException) {
            assertEquals(401, e.status)
            assertEquals("invalid_credentials", e.code)
            assertEquals("Utente o password sbagliati.", e.message)
        }
        server.enqueue(json(429, """{"error":"too_many_attempts","message":"Troppi tentativi.","retryAfterSeconds":30}"""))
        try {
            client.login("mario", "x", "t")
            fail()
        } catch (e: SyncServerException) {
            assertEquals("too_many_attempts", e.code)
            assertEquals(30, e.retryAfterSeconds)
        }
        server.enqueue(MockResponse().setResponseCode(400).setBody("Client sent an HTTP request to an HTTPS server."))
        try {
            client.login("mario", "x", "t")
            fail()
        } catch (e: SyncServerException) {
            assertEquals("bad_request", e.code)
            assertTrue(e.message!!.contains("https://"))
        }
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            client.overview("t")
            fail()
        } catch (e: SyncServerException) {
            assertEquals("unauthorized", e.code)
        }
    }

    @Test
    fun `server spento dietro al proxy e server muto`() {
        server.enqueue(MockResponse().setResponseCode(502))
        try {
            client.overview("t")
            fail()
        } catch (e: SyncUnreachableException) {
            assertTrue(e.serverDown)
            assertTrue(e.message!!.contains("502"))
        }
        server.shutdown() // nessuno ascolta più: connessione rifiutata
        try {
            client.overview("t")
            fail()
        } catch (e: SyncUnreachableException) {
            assertFalse(e.serverDown)
        }
    }

    @Test
    fun `registrazione del telefono nella VPN`() {
        server.enqueue(json(201, """{"name":"Pixel 8","address":"10.66.0.7/32","serverPublicKey":"$serverKey","endpoint":"vpn.example.com:51820","lanEndpoint":"192.168.1.10:51820","allowedIPs":"10.66.0.0/24","dns":"","persistentKeepalive":25}"""))
        val grant = client.requestVpnDevice("tok", "Pixel 8", "pub-key")
        assertEquals("10.66.0.7/32", grant.address)
        assertEquals("192.168.1.10:51820", grant.lanEndpoint)
        assertEquals(25, grant.persistentKeepalive)
        val r = server.takeRequest()
        assertEquals("/v1/vpn/devices", r.path)
        assertEquals("Bearer tok", r.getHeader("Authorization"))
        assertEquals("""{"name":"Pixel 8","publicKey":"pub-key"}""", r.body.readUtf8())
    }

    @Test
    fun `registrazione del telefono nella VPN - con l'indirizzo di prima, senza «32»`() {
        val ok = """{"name":"Pixel 8","address":"10.66.0.7/32","serverPublicKey":"$serverKey","endpoint":"vpn.example.com:51820"}"""
        server.enqueue(json(200, ok))
        server.enqueue(json(200, ok))
        server.enqueue(json(200, ok))
        client.requestVpnDevice("tok", "Pixel 8", "pub-key", "10.66.0.7/32")
        client.requestVpnDevice("tok", "Pixel 8", "pub-key", "10.66.0.7")
        client.requestVpnDevice("tok", "Pixel 8", "pub-key", " ")
        assertEquals("""{"name":"Pixel 8","publicKey":"pub-key","address":"10.66.0.7"}""", server.takeRequest().body.readUtf8())
        assertEquals("""{"name":"Pixel 8","publicKey":"pub-key","address":"10.66.0.7"}""", server.takeRequest().body.readUtf8())
        // Vuoto: il campo non si manda (come prima della 1.5.0).
        assertEquals("""{"name":"Pixel 8","publicKey":"pub-key"}""", server.takeRequest().body.readUtf8())
    }

    @Test
    fun `risposta VPN incompleta`() {
        server.enqueue(json(200, """{"name":"x","address":"10.66.0.7/32","endpoint":""}"""))
        try {
            client.requestVpnDevice("tok", "x", "k")
            fail()
        } catch (e: SyncServerException) {
            assertEquals("invalid_response", e.code)
        }
    }

    @Test
    fun `plancia - elenco dei PC`() {
        server.enqueue(json(200, """{"network":"10.66.0.0/24","devices":[
            {"name":"Fisso","address":"10.66.0.2","connected":true,"lastContact":"2026-12-06T10:00:00+00:00","deviceId":"dev-1","owner":"mario"},
            {"name":"Vecchio","address":"10.66.0.9","connected":false,"lastContact":null,"deviceId":"wg-ab","owner":""}]}"""))
        val list = client.overview("tok")
        assertEquals(2, list.size)
        assertEquals(DashboardDevice("Fisso", "10.66.0.2", true, Instant.parse("2026-12-06T10:00:00Z"), "dev-1", "mario"), list[0])
        assertNull(list[1].lastContact)
        assertNull(list[1].owner)
        assertEquals("/v1/vpn/overview", server.takeRequest().path)
    }

    @Test
    fun `plancia - l'elenco porta anche l'indirizzo del server nella sua rete`() {
        val devices = """"devices":[{"name":"Fisso","address":"10.66.0.2","connected":true,"lastContact":null}]"""
        // rdpm-sync 1.3.1 o più recente: l'indirizzo di adesso.
        server.enqueue(json(200, """{"network":"10.66.0.0/24","lanEndpoint":"192.168.1.170:51820",$devices}"""))
        val now = client.overviewWithLan("tok")
        assertEquals("192.168.1.170:51820", now.lanEndpoint)
        assertEquals(1, now.devices.size)
        assertEquals("/v1/vpn/overview", server.takeRequest().path)
        // Server più vecchio (campo assente), campo vuoto, non valido o di un altro tipo: vuoto, e l'elenco arriva lo stesso.
        for (extra in listOf("", """"lanEndpoint":"",""", """"lanEndpoint":"casa.example:51820",""", """"lanEndpoint":"127.0.0.1:51820",""", """"lanEndpoint":51820,""", """"lanEndpoint":null,""")) {
            server.enqueue(json(200, """{$extra$devices}"""))
            val old = client.overviewWithLan("tok")
            assertEquals(extra, "", old.lanEndpoint)
            assertEquals(extra, 1, old.devices.size)
        }
    }

    @Test
    fun `rinomina e togli dalla rete - nomi con spazi nel percorso`() {
        server.enqueue(json(200, """{"name":"Studio Nuovo","address":"10.66.0.2/32"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        assertEquals("Studio Nuovo", client.renameDevice("tok", "PC di casa", "Studio Nuovo"))
        client.deleteDevice("tok", "PC vecchio")
        val rename = server.takeRequest()
        assertEquals("/v1/vpn/devices/PC%20di%20casa/rename", rename.path)
        assertEquals("""{"name":"Studio Nuovo"}""", rename.body.readUtf8())
        val delete = server.takeRequest()
        assertEquals("DELETE", delete.method)
        assertEquals("/v1/vpn/devices/PC%20vecchio", delete.path)
    }

    @Test
    fun `rinomina rifiutata - nome già preso`() {
        server.enqueue(json(409, """{"error":"name_taken","message":"C'è già un PC con questo nome nel tuo account."}"""))
        try {
            client.renameDevice("tok", "A", "B")
            fail()
        } catch (e: SyncServerException) {
            assertEquals("name_taken", e.code)
            assertTrue(PlanciaModel.renameError(e.code, e.message!!, "B").startsWith("C'è già un dispositivo che si chiama «B»"))
        }
    }

    @Test
    fun `file - invio con intestazione e corpo grezzo`() {
        server.enqueue(json(201, """{"id":"0123456789abcdef0123456789abcdef","from":"Pixel","to":"Fisso","name":"foto 1.jpg","size":3}"""))
        var progress = 0L
        val data = byteArrayOf(1, 2, 3)
        client.sendFile("tok", "Pixel 8", "PC di casa", "foto 1+2.jpg", StreamBody(3, { data.inputStream() }) { progress = it })
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/v1/vpn/files?to=PC%20di%20casa&name=foto%201%2B2.jpg", r.path)
        assertEquals("Pixel 8", r.getHeader("X-Device-Name"))
        assertEquals("application/octet-stream", r.getHeader("Content-Type"))
        assertArrayEquals(data, r.body.readByteArray())
        assertEquals(3L, progress)
    }

    @Test
    fun `file - elenco, accetta e rifiuta`() {
        server.enqueue(json(200, """{"files":[{"id":"aaaabbbbccccddddeeeeffff00001111","from":"Fisso","to":"Pixel","name":"messaggio.mvpn.txt","size":5,"createdUtc":"2026-12-06T09:00:00Z"}]}"""))
        val files = client.listIncoming("tok", "Pixel")
        assertEquals(1, files.size)
        val f = files[0]
        assertTrue(VpnTextMessage.isTextMessage(f))
        assertEquals("X-Device-Name: Pixel", "X-Device-Name: " + server.takeRequest().getHeader("X-Device-Name"))

        server.enqueue(MockResponse().setBody(Buffer().write("ciao!".toByteArray())).setHeader("X-File-Name", "messaggio.mvpn.txt"))
        assertEquals("ciao!", VpnTextMessage.decode(client.acceptBytes("tok", "Pixel", f)))
        val accept = server.takeRequest()
        assertEquals("/v1/vpn/files/aaaabbbbccccddddeeeeffff00001111/accept", accept.path)
        assertEquals("POST", accept.method)

        server.enqueue(MockResponse().setResponseCode(204))
        client.reject("tok", "Pixel", f)
        assertEquals("/v1/vpn/files/aaaabbbbccccddddeeeeffff00001111/reject", server.takeRequest().path)
    }

    @Test
    fun `file arrivato incompleto`() {
        val f = IncomingFile("aaaabbbbccccddddeeeeffff00001111", "Fisso", "a.bin", 10, null)
        server.enqueue(MockResponse().setBody("12345"))
        try {
            client.accept("tok", "Pixel", f) { input -> ByteArrayOutputStream().also { input.copyTo(it) }.size().toLong() }
            fail()
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("incompleto"))
        }
    }

    @Test
    fun `dispositivi dell'account e uscita`() {
        server.enqueue(json(200, """[{"name":"Fisso","address":"10.66.0.2/32","publicKey":"k","createdUtc":"2026-01-01T00:00:00Z"}]"""))
        assertEquals(listOf(VpnDevice("Fisso", "10.66.0.2/32", "k")), client.listDevices("tok"))
        server.enqueue(MockResponse().setResponseCode(401))
        client.logout("vecchio") // un 401 all'uscita va bene
        server.takeRequest()
        assertEquals("/v1/logout", server.takeRequest().path)
    }

    // ---------- sessione: nuovo accesso automatico ----------

    private class Vault(var tok: String?, private val pass: String? = "pw") : AccountVault {
        override var serverUrl = ""
        override val username = "mario"
        override fun password() = pass
        override fun token() = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }

    private fun session(vault: Vault, onSignIn: (String) -> Unit = {}): AccountSession {
        vault.serverUrl = server.url("/").toString()
        return AccountSession(vault, { "Pixel" }, iterations = 10, onSignInRequired = onSignIn)
    }

    @Test
    fun `sessione - su 401 un nuovo accesso e un secondo tentativo`() {
        val vault = Vault("scaduto")
        val s = session(vault)
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"unauthorized","message":"Token scaduto."}"""))
        server.enqueue(json(200, """{"token":"nuovo"}"""))
        server.enqueue(json(200, """{"devices":[]}"""))
        assertEquals(0, s.call { c, t -> c.overview(t) }.size)
        assertEquals("nuovo", vault.tok)
        assertEquals("Bearer scaduto", server.takeRequest().getHeader("Authorization"))
        val login = server.takeRequest()
        assertEquals("/v1/login", login.path)
        val body = bodyOf(login)
        assertEquals(SyncCrypto.authSecret("mario", "pw", 10), body["password"]!!.jsonPrimitive.content)
        assertEquals("Pixel", body["deviceName"]!!.jsonPrimitive.content)
        assertEquals("Bearer nuovo", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `sessione - un solo nuovo accesso, poi l'errore`() {
        val s = session(Vault("scaduto"))
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(json(200, """{"token":"nuovo"}"""))
        server.enqueue(MockResponse().setResponseCode(401))
        try {
            s.call { c, t -> c.overview(t) }
            fail()
        } catch (e: SyncServerException) {
            assertEquals(401, e.status)
        }
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `sessione - invalid_credentials ferma e chiede l'accesso`() {
        var asked = false
        val vault = Vault("scaduto")
        val s = session(vault) { asked = true }
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(json(401, """{"error":"invalid_credentials","message":"Utente o password sbagliati."}"""))
        try {
            s.call { c, t -> c.overview(t) }
            fail()
        } catch (e: SignInRequiredException) {
            assertTrue(asked)
            assertNull(vault.tok)
        }
        assertEquals(2, server.requestCount)
    }

    @Test
    fun `sessione - password cambiata dal web ferma i tentativi e chiede la nuova`() {
        var reason = ""
        val vault = Vault("scaduto")
        val s = session(vault) { reason = it }
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(json(401, """{"error":"password_changed","message":"La password dell'account è cambiata: accedi con quella nuova"}"""))
        try {
            s.call { c, t -> c.overview(t) }
            fail()
        } catch (e: SignInRequiredException) {
            assertEquals(AccountSession.PASSWORD_CHANGED, e.message)
            assertEquals(AccountSession.PASSWORD_CHANGED, reason)
            assertNull(vault.tok)
        }
        assertEquals(2, server.requestCount)
        assertEquals("la password dell'account è cambiata: accedi con quella nuova.",
            SyncErrorText.explain(SyncServerException(401, "password_changed", "x")))
    }

    @Test
    fun `sessione - senza token si accede subito`() {
        val vault = Vault(null)
        val s = session(vault)
        server.enqueue(json(200, """{"token":"primo"}"""))
        server.enqueue(json(200, """{"devices":[]}"""))
        s.call { c, t -> c.overview(t) }
        assertEquals("/v1/login", server.takeRequest().path)
        assertEquals("Bearer primo", server.takeRequest().getHeader("Authorization"))
    }

    @Test
    fun `sessione - password illeggibile`() {
        var asked = false
        val s = session(Vault(null, pass = null)) { asked = true }
        try {
            s.call { c, t -> c.overview(t) }
            fail()
        } catch (e: SignInRequiredException) {
            assertTrue(asked)
        }
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `sessione - errori diversi da 401 passano senza nuovo accesso`() {
        val s = session(Vault("tok"))
        server.enqueue(json(503, """{"error":"vpn_disabled","message":"La marshmelloVPN automatica non è attiva su questo server."}"""))
        try {
            s.call { c, t -> c.overview(t) }
            fail()
        } catch (e: SyncServerException) {
            assertEquals("vpn_disabled", e.code)
            assertEquals(DashboardStatus.Disabled, DashboardModel.fromError(e).status)
        }
        assertEquals(1, server.requestCount)
    }
}
