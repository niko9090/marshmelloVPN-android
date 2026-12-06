package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cosa fare dopo la prova dell'uscita da casa (N6) e quando rimettere su il tunnel caduto (N7). */
class ExitWatchTest {
    @Test
    fun `prova riuscita - attiva, per chiunque l'abbia chiesta`() {
        assertEquals(ExitVerdict.Active, ExitWatch.verdict(true, ExitCheckCause.User, 0))
        assertEquals(ExitVerdict.Active, ExitWatch.verdict(true, ExitCheckCause.Automatic, 0))
    }

    @Test
    fun `solo la prova subito dopo il tocco dell'utente spegne l'uscita`() {
        assertEquals(ExitVerdict.TurnOff, ExitWatch.verdict(false, ExitCheckCause.User, 1))
    }

    @Test
    fun `dopo un cambio automatico l'uscita resta, si riprova e si avvisa una volta sola`() {
        val first = ExitWatch.verdict(false, ExitCheckCause.Automatic, 1)
        assertEquals(ExitVerdict.Retry(15_000, notify = true), first)
        assertEquals(ExitVerdict.Retry(30_000, notify = false), ExitWatch.verdict(false, ExitCheckCause.Automatic, 2))
        assertEquals(ExitVerdict.Retry(60_000, notify = false), ExitWatch.verdict(false, ExitCheckCause.Automatic, 3))
        for (n in 4..10) assertEquals(ExitVerdict.Retry(120_000, notify = false), ExitWatch.verdict(false, ExitCheckCause.Automatic, n))
        // Mai TurnOff dopo un cambio automatico: exitWanted non si tocca.
        for (n in 1..20) assertTrue(ExitWatch.verdict(false, ExitCheckCause.Automatic, n) is ExitVerdict.Retry)
    }

    @Test
    fun `un controllo dell'utente in corso non diventa automatico`() {
        assertEquals(ExitCheckCause.User, ExitWatch.mergeCause(running = ExitCheckCause.User, requested = ExitCheckCause.Automatic))
        assertEquals(ExitCheckCause.User, ExitWatch.mergeCause(running = null, requested = ExitCheckCause.User))
        assertEquals(ExitCheckCause.Automatic, ExitWatch.mergeCause(running = null, requested = ExitCheckCause.Automatic))
        assertEquals(ExitCheckCause.User, ExitWatch.mergeCause(running = ExitCheckCause.Automatic, requested = ExitCheckCause.User))
    }

    @Test
    fun `testi`() {
        assertEquals("Uscita da casa: Internet non raggiungibile, riprovo…", PlanciaText.exitText(ExitState.NonRaggiungibile, true))
        assertEquals("L'uscita da casa non raggiunge Internet: controlla la rete (portale del Wi-Fi?)", ExitWatch.NOTIFICATION_TEXT)
    }

    @Test
    fun `collegamento subito dopo un nostro spegnimento - si aspetta il servizio vecchio e si arma il rimedio`() {
        // «Scollega» e subito «Collega» (importazione o cambio di account con la VPN accesa, «Registra di nuovo»): si lascia
        // chiudere il servizio VPN vecchio prima di accendere.
        assertEquals(1_500L, LateClose.waitBeforeConnect(sinceStopMs = 0))
        assertEquals(1_200L, LateClose.waitBeforeConnect(sinceStopMs = 300))
        assertEquals(0L, LateClose.waitBeforeConnect(sinceStopMs = 1_500))
        assertEquals(0L, LateClose.waitBeforeConnect(sinceStopMs = Long.MAX_VALUE))
        // Orologio tornato indietro: niente attese strane.
        assertEquals(0L, LateClose.waitBeforeConnect(sinceStopMs = -5_000))
        // Entro 10 s da un nostro spegnimento il collegamento conta come cambio di profilo: una chiusura tardiva si rimedia.
        assertTrue(LateClose.armsAfterConnect(sinceStopMs = 2_000))
        assertTrue(LateClose.armsAfterConnect(sinceStopMs = 9_999))
        assertFalse(LateClose.armsAfterConnect(sinceStopMs = 10_000))
        // Primo collegamento a freddo (nessuno spegnimento nostro): resta escluso, come voleva N7.
        assertFalse(LateClose.armsAfterConnect(sinceStopMs = Long.MAX_VALUE))
        assertFalse(LateClose.armsAfterConnect(sinceStopMs = -5_000))
    }

    @Test
    fun `rimedio dei 5 secondi - una volta per ogni nostro cambio, con il permesso VPN`() {
        fun verdict(since: Long = 100, switch: Long = 7, recovered: Long = 6, recent: Int = 0, permission: Boolean = true) =
            LateClose.verdict(since, switch, recovered, recent, permission)
        // Il servizio vecchio di GoBackend che si chiude subito dopo un nostro cambio: si rimette su, sempre (niente più
        // limite globale di 30 s: con due cambi di rete di fila il secondo restava spento).
        assertEquals(LateCloseVerdict.Recover, verdict())
        assertEquals(LateCloseVerdict.Recover, verdict(recent = 2))
        // Questo cambio è già stato rimediato (il rimedio è in corso): niente di nuovo.
        assertEquals(LateCloseVerdict.AlreadyRecovering, verdict(recovered = 7))
        // Tre rimedi in un minuto: basta, e lo si dice.
        assertEquals(LateCloseVerdict.GiveUp, verdict(recent = 3))
        // Un'altra app VPN (o «Disconnetti» di Android) ha preso il permesso: mai rimesso su.
        assertEquals(LateCloseVerdict.Outside, verdict(permission = false))
        assertEquals(LateCloseVerdict.Outside, verdict(permission = false, recent = 3))
        // Troppo tardi dopo il cambio, o nessun cambio nostro (sinceSwitch enorme): è uno spegnimento vero.
        assertEquals(LateCloseVerdict.Outside, verdict(since = 5_000))
        assertEquals(LateCloseVerdict.Outside, verdict(since = Long.MAX_VALUE))
        assertEquals(LateCloseVerdict.Outside, verdict(since = -1))
    }

    @Test
    fun `un'altra VPN accesa si riconosce solo da Android 11`() {
        // Da Android 11 la rete VPN di un'altra app ha il proprietario nascosto, la nostra no.
        assertTrue(LateClose.foreignVpn(sdk = 30, otherVpnVisible = true))
        assertTrue(LateClose.foreignVpn(sdk = 35, otherVpnVisible = true))
        assertFalse(LateClose.foreignVpn(sdk = 33, otherVpnVisible = false))
        // Prima non si sa di chi è, e la nostra rete appena chiusa è ancora nell'elenco: decide solo prepare (I-1.0.2-a).
        assertFalse(LateClose.foreignVpn(sdk = 29, otherVpnVisible = true))
        assertFalse(LateClose.foreignVpn(sdk = 26, otherVpnVisible = true))
    }

    @Test
    fun `rimedi dell'ultimo minuto`() {
        val now = 1_000_000L
        assertEquals(2, LateClose.recentCount(listOf(now - 70_000, now - 59_000, now - 1_000), now))
        assertEquals(0, LateClose.recentCount(emptyList(), now))
        assertTrue(LateClose.GIVE_UP_TEXT.contains("tre volte"))
    }
}
