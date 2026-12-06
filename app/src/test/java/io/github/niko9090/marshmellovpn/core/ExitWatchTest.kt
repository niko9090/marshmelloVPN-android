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
    fun `rimedio dei 5 secondi - solo dopo un cambio di profilo nostro e con il permesso VPN`() {
        // Il servizio vecchio di GoBackend che si chiude subito dopo un nostro cambio: si rimette su.
        assertTrue(LateClose.shouldRecover(sinceSwitchMs = 100, sinceLastRecoveryMs = Long.MAX_VALUE, vpnPermission = true))
        // Un'altra app VPN ha preso il posto (il permesso non è più nostro): non si riaccende.
        assertFalse(LateClose.shouldRecover(sinceSwitchMs = 100, sinceLastRecoveryMs = Long.MAX_VALUE, vpnPermission = false))
        // Troppo tardi dopo il cambio, o nessun cambio dopo il collegamento (sinceSwitch enorme): è uno spegnimento vero.
        assertFalse(LateClose.shouldRecover(sinceSwitchMs = 5_000, sinceLastRecoveryMs = Long.MAX_VALUE, vpnPermission = true))
        assertFalse(LateClose.shouldRecover(sinceSwitchMs = Long.MAX_VALUE, sinceLastRecoveryMs = Long.MAX_VALUE, vpnPermission = true))
        // Al massimo un rimedio ogni 30 s.
        assertFalse(LateClose.shouldRecover(sinceSwitchMs = 100, sinceLastRecoveryMs = 10_000, vpnPermission = true))
        assertTrue(LateClose.shouldRecover(sinceSwitchMs = 100, sinceLastRecoveryMs = 30_001, vpnPermission = true))
    }
}
