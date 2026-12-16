package io.github.niko9090.marshmellovpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

/** La VPN voluta ma giù si riaccende da sola, per sempre: tentativi, motivi «subito», Tailscale, Keystore, errori nei cicli. */
class ReconnectTest {
    private val start = 1_000_000L

    @Test
    fun `pause di 30 secondi, 1, 2 e 5 minuti, poi 5 minuti per sempre`() {
        assertEquals(listOf(30_000L, 60_000L, 120_000L, 300_000L, 300_000L, 300_000L), (0..5).map { Reconnect.delayMs(it) })
        assertEquals(300_000L, Reconnect.delayMs(1_000))
        assertEquals(30_000L, Reconnect.delayMs(-1))
    }

    @Test
    fun `dopo 10 tentativi andati male ce n'è ancora uno, fra 5 minuti`() {
        val r = Reconnect()
        var now = start
        assertEquals(30_000L, r.failed(now)) // la caduta
        val waits = mutableListOf<Long>()
        repeat(10) {
            now = r.nextAt
            assertTrue("il tentativo ${it + 1} parte all'ora", r.begin(RetryCause.Timer, now))
            r.done()
            waits += r.failed(now) // non riuscito
        }
        assertEquals(listOf(60_000L, 120_000L, 300_000L), waits.take(3))
        assertTrue(waits.drop(3).all { it == 300_000L })
        assertEquals(10, r.failures)
        assertTrue(r.isActive)
        assertEquals(now + 300_000L, r.nextAt)
        // E il dodicesimo parte all'ora giusta, come gli altri.
        assertFalse(r.begin(RetryCause.Timer, r.nextAt - 5_000))
        assertTrue(r.begin(RetryCause.Timer, r.nextAt))
    }

    @Test
    fun `l'ora programmata vale solo con i tentativi attivi e solo quando è arrivata`() {
        val r = Reconnect()
        assertFalse("niente tentativi programmati", r.begin(RetryCause.Timer, start))
        r.failed(start)
        assertFalse(r.begin(RetryCause.Timer, start + 20_000))
        assertTrue("un secondo prima vale lo stesso", r.begin(RetryCause.Timer, start + 29_500))
    }

    @Test
    fun `mai due tentativi insieme`() {
        val r = Reconnect()
        assertTrue(r.begin(RetryCause.ProcessStart, start))
        assertFalse(r.begin(RetryCause.Network, start + 60_000))
        assertEquals("con uno in corso non si rimanda: basta quello", 0L, r.gapLeft(RetryCause.Network, start + 1_000))
        r.done()
        assertTrue(r.begin(RetryCause.Network, start + 60_000))
    }

    @Test
    fun `cambio di rete con la VPN voluta ma giù - si riprova subito`() {
        assertTrue(Reconnect.retryOnNetworkChange(isUp = false, wanted = true))
        assertFalse("accesa: ci pensa la scelta del modo", Reconnect.retryOnNetworkChange(isUp = true, wanted = true))
        assertFalse("spenta dall'utente", Reconnect.retryOnNetworkChange(isUp = false, wanted = false))

        // Giù da un minuto, prossimo tentativo fra 4 minuti: la rete che cambia non aspetta l'ora programmata.
        val r = Reconnect()
        r.attempted(start)
        r.failed(start)
        r.begin(RetryCause.Timer, start + 30_000)
        r.done()
        r.failed(start + 30_000)
        assertTrue(r.begin(RetryCause.Network, start + 60_000))
    }

    @Test
    fun `i tentativi subito non più spesso di 15 secondi - quello in più si rimanda, non si perde`() {
        val r = Reconnect()
        r.attempted(start) // la caduta (o «Collega»)
        assertFalse(r.begin(RetryCause.Network, start + 5_000))
        assertEquals(10_000L, r.gapLeft(RetryCause.Network, start + 5_000))
        assertTrue(r.begin(RetryCause.Network, start + 15_000))
        r.done()
        assertEquals(0L, r.gapLeft(RetryCause.Timer, start + 16_000))
    }

    @Test
    fun `all'avvio dell'app e al controllo periodico si prova anche senza tentativi programmati`() {
        val r = Reconnect()
        assertFalse(r.isActive)
        assertTrue(r.begin(RetryCause.ProcessStart, start))
        r.done()
        assertTrue(r.begin(RetryCause.Job, start + 20_000))
        r.done()
        assertTrue(r.begin(RetryCause.Unlock, start + 40_000))
    }

    @Test
    fun `collegata o Scollega - niente più tentativi, e la prossima caduta riparte da 30 secondi`() {
        val r = Reconnect()
        r.failed(start)
        r.failed(start + 30_000)
        r.stop()
        assertFalse(r.isActive)
        assertFalse(r.begin(RetryCause.Timer, start + 1_000_000))
        assertEquals(30_000L, r.failed(start + 2_000_000))
        assertEquals(start + 2_000_000, r.downSince)
    }

    @Test
    fun `Tailscale non si riaccende prima di 10 minuti di tentativi andati male`() {
        val r = Reconnect()
        r.failed(start, tailscalePaused = true)
        assertFalse(r.tailscaleDue(true, start + 30_000))
        assertFalse(r.tailscaleDue(true, start + 599_999))
        assertTrue(r.tailscaleDue(true, start + 600_000))
        assertFalse("Tailscale non l'avevamo spento noi", r.tailscaleDue(false, start + 3_600_000))
        r.stop()
        assertFalse("collegata nel frattempo", r.tailscaleDue(true, start + 3_600_000))
    }

    @Test
    fun `con Tailscale spento da noi il tentativo arriva giusto ai 10 minuti`() {
        val r = Reconnect()
        var now = start
        r.failed(now, tailscalePaused = true)
        val at = mutableListOf<Long>()
        while (true) {
            now = r.nextAt
            at += now - start
            if (r.tailscaleDue(true, now)) break
            r.failed(now, tailscalePaused = true)
        }
        // 30 s, 1:30, 3:30, 8:30, poi 10:00 invece di 13:30.
        assertEquals(listOf(30_000L, 90_000L, 210_000L, 510_000L, 600_000L), at)
        // Senza Tailscale di mezzo la scala resta quella solita.
        val plain = Reconnect()
        plain.failed(start)
        repeat(3) { plain.failed(plain.nextAt) }
        assertEquals(300_000L, plain.failed(plain.nextAt))
    }

    @Test
    fun `chiave mancante, chiave che adesso non si legge, chiave buona`() {
        assertEquals(KeyRead.Missing, KeyRead.from(null) { fail("non si decifra niente"); null })
        assertEquals(KeyRead.Missing, KeyRead.from("") { null })
        assertEquals(KeyRead.Unreadable, KeyRead.from("iv:dati") { throw IllegalStateException("Keystore occupato") })
        assertEquals(KeyRead.Unreadable, KeyRead.from("iv:dati") { null })
        assertEquals(KeyRead.Ok("chiave"), KeyRead.from("iv:dati") { "chiave" })
    }

    @Test
    fun `un giro andato male si scrive e il ciclo continua - l'annullamento invece passa`() = runBlocking {
        val errors = mutableListOf<String>()
        var rounds = 0
        repeat(3) { i ->
            Rounds.guarded({ errors += it.javaClass.simpleName }) {
                rounds++
                if (i == 1) error("guasto")
            }
        }
        assertEquals(3, rounds)
        assertEquals(listOf("IllegalStateException"), errors)
        assertNull(Rounds.guarded({}) { throw IllegalArgumentException() })
        try {
            Rounds.guarded({ errors += "non doveva" }) { throw CancellationException("fermato") }
            fail("l'annullamento deve passare")
        } catch (_: CancellationException) {
        }
        assertEquals(1, errors.size)
    }

    @Test
    fun `un'eccezione non prevista nello scope del tunnel finisce nel registro e lo scope resta vivo`() = runBlocking {
        val log = mutableListOf<String>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + Rounds.handler { log += LinkText.unexpected(it) })
        scope.launch { throw IllegalStateException("guasto") }.join()
        var after = false
        scope.launch { after = true }.join()
        assertEquals(listOf("Errore imprevisto nel tunnel (IllegalStateException): continuo."), log)
        assertTrue(after)
    }

    @Test
    fun `chiusa da Android col permesso ancora nostro - è una caduta e la VPN resta voluta`() {
        assertTrue(VpnStop.closedFromOutsideIsLost(permissionOurs = true, foreignVpn = false))
        assertFalse("permesso passato a un'altra app o tolto", VpnStop.closedFromOutsideIsLost(permissionOurs = false, foreignVpn = false))
        assertFalse("un'altra VPN accesa", VpnStop.closedFromOutsideIsLost(permissionOurs = true, foreignVpn = true))
        // Come le altre cadute: si riprova e vpnWanted resta vero (Tailscale non si riaccende subito).
        val plan = VpnStop.afterLost(LinkText.CLOSED_BY_ANDROID, tailscaleRestored = false, wanted = true)
        assertTrue(plan.retry)
        assertTrue(plan.wanted)
        assertTrue(LinkText.lost(plan.text, plan.retry).contains("finché non premi «Scollega»"))
        assertFalse(LinkText.lost(plan.text, plan.retry).contains("30 s, 1, 2 e 5 minuti"))
    }

    @Test
    fun `il testo dice fra quanto e a che ora`() {
        val at = { s: Long -> Instant.parse("2026-12-16T14:31:00Z").plusSeconds(s) }
        assertEquals("Riprovo fra 30 secondi (alle 14:31).", LinkText.retryIn(30_000, at(0), ZoneOffset.UTC))
        assertEquals("Riprovo fra 1 minuto (alle 14:32).", LinkText.retryIn(60_000, at(60), ZoneOffset.UTC))
        assertEquals("Riprovo fra 2 minuti (alle 14:33).", LinkText.retryIn(120_000, at(120), ZoneOffset.UTC))
        assertEquals("Riprovo fra 5 minuti (alle 14:36).", LinkText.retryIn(300_000, at(300), ZoneOffset.UTC))
        assertEquals("Riprovo fra 2 minuti (alle 14:33).", LinkText.retryIn(90_000, at(120), ZoneOffset.UTC))
        assertEquals("sotto il secondo si arrotonda a 1", "Riprovo fra 1 secondo (alle 14:31).", LinkText.retryIn(1, at(0), ZoneOffset.UTC))
        assertEquals("Nuovo tentativo di accendere la VPN (la rete è cambiata).", LinkText.retrying(RetryCause.Network))
    }

    @Test
    fun `keepalive 0 nel profilo - nel tunnel 25 secondi, il file non cambia`() {
        assertEquals(25, VpnDefaults.keepalive(0))
        assertEquals(25, VpnDefaults.keepalive(-1))
        assertEquals(15, VpnDefaults.keepalive(15))
        assertTrue(LinkText.keepaliveAdded(25).contains("il file non cambia"))
    }

    @Test
    fun `plancia e riquadro rapido con i tentativi in corso - giù, riprovo, Scollega li ferma`() {
        val retrying = TunnelSnapshot(TunnelPhase.Error, error = "La VPN si è spenta: x Riprovo fra 5 minuti (alle 14:36).", retrying = true)
        val stuck = TunnelSnapshot(TunnelPhase.Error, error = "Serve il permesso VPN.")
        assertEquals("Scollega", PlanciaText.buttonText(retrying))
        assertTrue(PlanciaText.toggleStops(retrying))
        assertEquals("Collega", PlanciaText.buttonText(stuck))
        assertFalse(PlanciaText.toggleStops(stuck))
        assertEquals(PlanciaText.RETRYING_TITLE, PlanciaText.title(VpnState.Errore, retrying))
        assertEquals("Riprovo…", PlanciaText.tileText(retrying))
        assertTrue(PlanciaText.tileActive(retrying))
        assertFalse(PlanciaText.tileActive(stuck))
        assertTrue(PlanciaText.tileActive(TunnelSnapshot(TunnelPhase.Up)))
        assertTrue(PlanciaText.toggleStops(TunnelSnapshot(TunnelPhase.Up)))
    }

    @Test
    fun `riquadri Samsung - prima la batteria, poi VPN sempre attiva, Non ora li chiude per sempre`() {
        assertTrue(PhoneTips.showBattery(setupDone = true, exempt = false, dismissed = false))
        assertFalse("esenzione già data", PhoneTips.showBattery(setupDone = true, exempt = true, dismissed = false))
        assertFalse("chiuso con Non ora", PhoneTips.showBattery(setupDone = true, exempt = false, dismissed = true))
        assertFalse("prima della registrazione", PhoneTips.showBattery(setupDone = false, exempt = false, dismissed = false))
        assertFalse("uno alla volta", PhoneTips.showAlwaysOn(setupDone = true, batteryShown = true, dismissed = false))
        assertTrue(PhoneTips.showAlwaysOn(setupDone = true, batteryShown = false, dismissed = false))
        assertFalse(PhoneTips.showAlwaysOn(setupDone = true, batteryShown = false, dismissed = true))
        assertTrue(PhoneTips.ALWAYS_ON_TEXT.contains("Blocca connessioni senza VPN"))
    }
}
