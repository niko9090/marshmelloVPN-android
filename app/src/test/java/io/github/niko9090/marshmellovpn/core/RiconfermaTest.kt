package io.github.niko9090.marshmellovpn.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * La riconferma del profilo (rdpm-sync 1.4.0): con la VPN accesa il telefono chiede di nuovo il suo profilo al server
 * (`POST /v1/vpn/devices` con nome, chiave pubblica e indirizzo), 1 minuto dopo l'accensione e poi ogni 15 minuti.
 */
class RiconfermaTest {
    private lateinit var server: MockWebServer
    private val serverKey = "YW5jaGUtcXVlc3RhLWUtdW5hLWNoaWF2ZS1maW50YSE="

    private val registered = VpnProfile(
        deviceName = "Telefono", address = "10.66.0.11/32", endpoint = "server.example.com:51820",
        lanEndpoint = "192.0.2.10:51820", serverPublicKey = serverKey, dns = "", allowedIPs = "10.66.0.0/24",
        persistentKeepalive = 25,
    )

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        // MockWebServer parla «http://» su localhost: qui si fa come se fosse dentro il tunnel.
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
    }

    @After
    fun tearDown() {
        server.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    // ---------- attrezzi ----------

    private class Vault(var tok: String?) : AccountVault {
        override var serverUrl = ""
        override val username = "utente"
        override fun password() = "pw"
        override fun token() = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }

    /** Il telefono visto dalla riconferma: account, profilo salvato, chiave, tunnel e registro. */
    private class Phone(var profile: VpnProfile?) {
        var inAccount = true
        var key: String? = PHONE_KEY
        val saved = mutableListOf<VpnProfile>()
        var tunnelChanges = 0
        var confirmations = 0
        val log = mutableListOf<String>()
    }

    private fun reconfirm(phone: Phone, vault: Vault = Vault("tok")): Reconfirm {
        vault.serverUrl = server.url("/").toString()
        return Reconfirm(
            session = AccountSession(vault, { "Telefono" }, iterations = 10),
            inAccount = { phone.inAccount },
            readProfile = { phone.profile },
            saveProfile = { phone.profile = it; phone.saved += it },
            publicKey = { phone.key },
            onTunnelChanged = { phone.tunnelChanges++ },
            onConfirmed = { phone.confirmations++ },
            log = { phone.log += it },
        )
    }

    private fun json(code: Int, body: String) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    private fun grant(
        name: String = "Telefono",
        address: String = "10.66.0.11/32",
        endpoint: String = "server.example.com:51820",
        lan: String = "192.0.2.10:51820",
    ) = json(
        200,
        """{"name":"$name","address":"$address","serverPublicKey":"$serverKey","endpoint":"$endpoint",""" +
            """"lanEndpoint":"$lan","allowedIPs":"10.66.0.0/24","dns":"","persistentKeepalive":25}""",
    )

    private fun bodyOf(r: okhttp3.mockwebserver.RecordedRequest): JsonObject = Json.parseToJsonElement(r.body.readUtf8()) as JsonObject

    // ---------- risposta buona ----------

    @Test
    fun `indirizzo cambiato dalla plancia - si salva e il tunnel si riaccende`() {
        val phone = Phone(registered)
        server.enqueue(grant(address = "10.66.0.42/32"))
        assertEquals(ReconfirmOutcome.TunnelChanged, reconfirm(phone).round())
        assertEquals(registered.copy(address = "10.66.0.42/32"), phone.profile)
        assertEquals(1, phone.saved.size)
        assertEquals(1, phone.tunnelChanges)
        assertEquals(1, phone.confirmations)
        assertTrue(phone.log.single().contains("10.66.0.42"))
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/v1/vpn/devices", r.path)
        assertEquals("Bearer tok", r.getHeader("Authorization"))
        assertEquals("""{"name":"Telefono","publicKey":"$PHONE_KEY","address":"10.66.0.11"}""", r.body.readUtf8())
    }

    @Test
    fun `solo il nome cambiato - si salva senza riaccendere`() {
        val phone = Phone(registered)
        server.enqueue(grant(name = "Telefono di Utente"))
        assertEquals(ReconfirmOutcome.Saved, reconfirm(phone).round())
        assertEquals(registered.copy(deviceName = "Telefono di Utente"), phone.profile)
        assertEquals(1, phone.saved.size)
        assertEquals(0, phone.tunnelChanges)
        assertEquals(1, phone.confirmations)
        assertTrue(phone.log.single().contains("Telefono di Utente"))
    }

    @Test
    fun `nessun cambio - non si fa niente`() {
        val phone = Phone(registered)
        server.enqueue(grant())
        assertEquals(ReconfirmOutcome.Unchanged, reconfirm(phone).round())
        assertEquals(registered, phone.profile)
        assertTrue(phone.saved.isEmpty())
        assertEquals(0, phone.tunnelChanges)
        assertTrue(phone.log.isEmpty())
        // La risposta buona dice comunque che il telefono è nell'account (la scheda «Registra di nuovo» si può togliere).
        assertEquals(1, phone.confirmations)
    }

    @Test
    fun `l'indirizzo del server nella sua rete non lo cambia la riconferma - lo segue l'elenco dei PC`() {
        val phone = Phone(registered)
        server.enqueue(grant(lan = "192.0.2.99:51820"))
        assertEquals(ReconfirmOutcome.Unchanged, reconfirm(phone).round())
        assertEquals("192.0.2.10:51820", phone.profile!!.lanEndpoint)
        assertEquals(0, phone.tunnelChanges)
    }

    @Test
    fun `cambi del profilo - che cosa riaccende il tunnel e che cosa no`() {
        fun g(
            name: String = "Telefono", address: String = "10.66.0.11/32", endpoint: String = "server.example.com:51820",
            key: String = serverKey, allowed: String = "10.66.0.0/24", dns: String = "", keepalive: Int = 25, lan: String = "",
        ) = VpnGrant(name, address, key, endpoint, allowed, dns, keepalive, lan)

        assertEquals(ProfileChange.None, Reconfirm.change(registered, g()))
        assertEquals(ProfileChange.None, Reconfirm.change(registered, g(lan = "192.0.2.99:51820")))
        // Un nome vuoto nella risposta non cancella quello salvato.
        assertEquals(ProfileChange.None, Reconfirm.change(registered, g(name = "")))
        assertEquals(ProfileChange.Saved(registered.copy(deviceName = "Altro")), Reconfirm.change(registered, g(name = "Altro")))
        for (changed in listOf(
            g(address = "10.66.0.12/32"), g(endpoint = "vpn2.example.com:51820"), g(allowed = "10.66.0.0/16"),
            g(dns = "10.66.0.1"), g(keepalive = 0), g(key = "QUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUFBQUE="),
        )) {
            assertTrue(changed.toString(), Reconfirm.change(registered, changed) is ProfileChange.Tunnel)
        }
        val both = Reconfirm.change(registered, g(name = "Altro", address = "10.66.0.12/32")) as ProfileChange.Tunnel
        assertEquals(registered.copy(deviceName = "Altro", address = "10.66.0.12/32"), both.profile)
        // Il collegamento di riserva del profilo (chiave Relay) resta com'è.
        val withRelay = registered.copy(relay = "wss://server.example.com:8443/v1/vpn/relay")
        assertEquals(ProfileChange.None, Reconfirm.change(withRelay, g()))
    }

    // ---------- errori: niente cambia, e la stessa riga non si ripete ----------

    @Test
    fun `409, 503 e rete giù - niente cambia e la riga di registro non si ripete`() {
        val phone = Phone(registered)
        val r = reconfirm(phone)
        server.enqueue(json(409, """{"error":"key_in_use","message":"Questa chiave è di un altro account."}"""))
        server.enqueue(json(409, """{"error":"key_in_use","message":"Questa chiave è di un altro account."}"""))
        server.enqueue(json(503, """{"error":"vpn_disabled","message":"La VPN automatica non è attiva su questo server."}"""))
        server.enqueue(json(503, """{"error":"vpn_disabled","message":"La VPN automatica non è attiva su questo server."}"""))
        server.enqueue(json(409, """{"error":"network_full","message":"Nessun indirizzo libero."}"""))
        server.enqueue(json(409, """{"error":"too_many_devices","message":"Hai già troppi dispositivi nella VPN."}"""))
        repeat(6) { assertEquals(ReconfirmOutcome.Failed, r.round()) }
        server.shutdown() // nessuno ascolta più: rete giù
        repeat(2) { assertEquals(ReconfirmOutcome.Failed, r.round()) }

        assertEquals(registered, phone.profile)
        assertTrue(phone.saved.isEmpty())
        assertEquals(0, phone.tunnelChanges)
        assertEquals(0, phone.confirmations)
        assertEquals(5, phone.log.size)
        assertTrue(phone.log[0], phone.log[0].contains("key_in_use") && phone.log[0].contains("altro account"))
        assertTrue(phone.log[1], phone.log[1].contains("503"))
        assertTrue(phone.log[2], phone.log[2].contains("network_full"))
        assertTrue(phone.log[3], phone.log[3].contains("too_many_devices"))
        assertTrue(phone.log[4], phone.log[4].contains("non risponde"))
        assertEquals(phone.log.toSet().size, phone.log.size)
    }

    @Test
    fun `dopo una riconferma riuscita lo stesso errore si scrive di nuovo`() {
        val phone = Phone(registered)
        val r = reconfirm(phone)
        server.enqueue(json(503, """{"error":"vpn_disabled","message":"Spenta."}"""))
        server.enqueue(grant())
        server.enqueue(json(503, """{"error":"vpn_disabled","message":"Spenta."}"""))
        assertEquals(ReconfirmOutcome.Failed, r.round())
        assertEquals(ReconfirmOutcome.Unchanged, r.round())
        assertEquals(ReconfirmOutcome.Failed, r.round())
        assertEquals(2, phone.log.size)
        assertEquals(phone.log[0], phone.log[1])
    }

    // ---------- 401: nuovo accesso e un solo nuovo tentativo ----------

    @Test
    fun `401 - nuovo accesso e un solo nuovo tentativo`() {
        val phone = Phone(registered)
        val vault = Vault("scaduto")
        server.enqueue(json(401, """{"error":"unauthorized","message":"Token scaduto."}"""))
        server.enqueue(json(200, """{"token":"nuovo"}"""))
        server.enqueue(grant(address = "10.66.0.42/32"))
        assertEquals(ReconfirmOutcome.TunnelChanged, reconfirm(phone, vault).round())
        assertEquals("nuovo", vault.tok)
        assertEquals(3, server.requestCount)
        assertEquals("Bearer scaduto", server.takeRequest().getHeader("Authorization"))
        assertEquals("/v1/login", server.takeRequest().path)
        val again = server.takeRequest()
        assertEquals("/v1/vpn/devices", again.path)
        assertEquals("Bearer nuovo", again.getHeader("Authorization"))
        assertEquals("10.66.0.11", bodyOf(again)["address"]!!.jsonPrimitive.content)
        assertEquals("10.66.0.42/32", phone.profile!!.address)
    }

    @Test
    fun `401 anche dopo il nuovo accesso - ci si ferma e niente cambia`() {
        val phone = Phone(registered)
        server.enqueue(json(401, """{"error":"unauthorized","message":"Token scaduto."}"""))
        server.enqueue(json(200, """{"token":"nuovo"}"""))
        server.enqueue(json(401, """{"error":"unauthorized","message":"Token scaduto."}"""))
        assertEquals(ReconfirmOutcome.Failed, reconfirm(phone, Vault("scaduto")).round())
        assertEquals(3, server.requestCount)
        assertEquals(registered, phone.profile)
        assertEquals(0, phone.tunnelChanges)
        assertEquals(1, phone.log.size)
    }

    // ---------- quando non si riconferma ----------

    @Test
    fun `profilo senza account - nessuna riconferma`() {
        // Profilo importato da un .conf WireGuard: non è registrato sul server.
        val manual = Phone(registered.copy(manual = true))
        assertEquals(ReconfirmOutcome.Skipped, reconfirm(manual).round())
        // Uscito dall'account, oppure il server ha rifiutato la password salvata (serve di nuovo l'accesso).
        val out = Phone(registered).apply { inAccount = false }
        assertEquals(ReconfirmOutcome.Skipped, reconfirm(out).round())
        // Nessun profilo, nessuna chiave, profilo incompleto.
        assertEquals(ReconfirmOutcome.Skipped, reconfirm(Phone(null)).round())
        assertEquals(ReconfirmOutcome.Skipped, reconfirm(Phone(registered).apply { key = null }).round())
        assertEquals(ReconfirmOutcome.Skipped, reconfirm(Phone(registered.copy(endpoint = ""))).round())
        assertEquals(ReconfirmOutcome.Skipped, reconfirm(Phone(registered.copy(deviceName = ""))).round())
        assertEquals(0, server.requestCount)
    }

    @Test
    fun `profilo cambiato durante la chiamata - la risposta non si applica`() {
        // Per esempio «Registra di nuovo» o un cambio di account mentre la richiesta era in viaggio.
        var reads = 0
        var saved: VpnProfile? = null
        var tunnel = 0
        val vault = Vault("tok").apply { serverUrl = server.url("/").toString() }
        val r = Reconfirm(
            session = AccountSession(vault, { "Telefono" }, iterations = 10),
            inAccount = { true },
            readProfile = { if (reads++ == 0) registered else registered.copy(address = "10.66.0.77/32") },
            saveProfile = { saved = it },
            publicKey = { PHONE_KEY },
            onTunnelChanged = { tunnel++ },
        )
        server.enqueue(grant(address = "10.66.0.42/32"))
        assertEquals(ReconfirmOutcome.Superseded, r.round())
        assertNull(saved)
        assertEquals(0, tunnel)
    }

    @Test
    fun `chiave cambiata durante la chiamata - la risposta non si applica`() {
        var keys = 0
        var saved: VpnProfile? = null
        val vault = Vault("tok").apply { serverUrl = server.url("/").toString() }
        val r = Reconfirm(
            session = AccountSession(vault, { "Telefono" }, iterations = 10),
            inAccount = { true },
            readProfile = { registered },
            saveProfile = { saved = it },
            publicKey = { if (keys++ == 0) PHONE_KEY else "chiave-nuova" },
            onTunnelChanged = {},
        )
        server.enqueue(grant(name = "Altro"))
        assertEquals(ReconfirmOutcome.Superseded, r.round())
        assertNull(saved)
    }

    // ---------- i tempi (orologio finto delle coroutine) ----------

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `tempi - 1 minuto dopo l'accensione, poi ogni 15 minuti, e niente con la VPN spenta`() = runTest {
        val rounds = mutableListOf<Long>()
        val up = MutableStateFlow(false)
        val r = Reconfirm(
            session = AccountSession(Vault("tok"), { "Telefono" }),
            inAccount = { rounds += testScheduler.currentTime; false },
            readProfile = { null },
            saveProfile = {},
            publicKey = { null },
            onTunnelChanged = {},
        )
        backgroundScope.launch { r.whileUp(up, StandardTestDispatcher(testScheduler)) }

        // VPN spenta: nessun giro.
        advanceTimeBy(30 * MINUTE)
        runCurrent()
        assertTrue(rounds.isEmpty())

        // Accesa: il primo giro dopo 1 minuto esatto, poi ogni 15.
        val start = testScheduler.currentTime
        up.value = true
        runCurrent()
        advanceTimeBy(MINUTE - 1)
        runCurrent()
        assertTrue(rounds.isEmpty())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(start + MINUTE), rounds)
        advanceTimeBy(15 * MINUTE)
        runCurrent()
        advanceTimeBy(15 * MINUTE)
        runCurrent()
        assertEquals(listOf(start + MINUTE, start + 16 * MINUTE, start + 31 * MINUTE), rounds)

        // Spenta: i giri si fermano.
        up.value = false
        runCurrent()
        advanceTimeBy(60 * MINUTE)
        runCurrent()
        assertEquals(3, rounds.size)

        // Riaccesa: di nuovo 1 minuto, non i 15 del giro di prima.
        val again = testScheduler.currentTime
        up.value = true
        runCurrent()
        advanceTimeBy(MINUTE)
        runCurrent()
        assertEquals(again + MINUTE, rounds.last())
        assertEquals(4, rounds.size)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `tempi - un giro con un errore imprevisto non ferma quelli dopo`() = runTest {
        var rounds = 0
        val r = Reconfirm(
            session = AccountSession(Vault("tok"), { "Telefono" }),
            inAccount = { rounds++; throw IllegalStateException("Keystore non disponibile") },
            readProfile = { null },
            saveProfile = {},
            publicKey = { null },
            onTunnelChanged = {},
        )
        backgroundScope.launch { r.whileUp(MutableStateFlow(true), StandardTestDispatcher(testScheduler)) }
        advanceTimeBy(MINUTE + 1)
        runCurrent()
        assertEquals(1, rounds)
        advanceTimeBy(15 * MINUTE)
        runCurrent()
        assertEquals(2, rounds)
    }

    @Test
    fun `tempi del contratto`() {
        assertEquals(60_000L, Reconfirm.FIRST_DELAY_MS)
        assertEquals(15 * 60_000L, Reconfirm.EVERY_MS)
    }

    private companion object {
        const val PHONE_KEY = "chiave-pubblica-del-telefono"
        const val MINUTE = 60_000L
    }
}
