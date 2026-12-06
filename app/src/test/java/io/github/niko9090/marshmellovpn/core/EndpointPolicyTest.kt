package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * La rete di casa si dimostra, non si indovina (R1), e l'endpoint non cambia senza motivo (R2). Il caso del resoconto:
 * il Wi-Fi di un'altra casa con la stessa 192.168.1.x del NAS sembrava «casa».
 */
class EndpointPolicyTest {
    private var probes = 0
    private fun probe(ok: Boolean): () -> Boolean = { probes++; ok }

    @Test
    fun `casa solo con la stessa barra 24 e la prova riuscita`() {
        assertTrue(EndpointPolicy.choose(hint = true, probe = probe(true)))
        // Stessa 192.168.1.x ma la prova non passa (nessuno, porta chiusa, certificato sbagliato): endpoint pubblico.
        assertFalse(EndpointPolicy.choose(hint = true, probe = probe(false)))
        // Senza la stessa barra 24 non si prova nemmeno.
        assertFalse(EndpointPolicy.choose(hint = false, probe = probe(true)))
        assertEquals(2, probes)
    }

    @Test
    fun `stesse reti locali - l'endpoint resta, con o senza handshake, e niente prova`() {
        // Con l'handshake l'endpoint funziona (R2); senza, decide la rete di sicurezza dei 20 secondi (sotto).
        for (onLan in listOf(true, false)) {
            assertEquals(onLan, EndpointPolicy.afterNetworkChange(onLan, setChanged = false, hint = true, probe = probe(!onLan)))
        }
        assertEquals(0, probes)
    }

    @Test
    fun `reti locali cambiate - si sceglie di nuovo con la prova`() {
        // Dal Wi-Fi di casa al 5G: nessuna rete locale, endpoint pubblico.
        assertFalse(EndpointPolicy.afterNetworkChange(true, setChanged = true, hint = false, probe = probe(true)))
        // Un altro Wi-Fi con la stessa 192.168.1.x: la prova non passa, pubblico.
        assertFalse(EndpointPolicy.afterNetworkChange(false, setChanged = true, hint = true, probe = probe(false)))
        // Di nuovo a casa: la prova passa, endpoint di casa.
        assertTrue(EndpointPolicy.afterNetworkChange(false, setChanged = true, hint = true, probe = probe(true)))
        assertEquals(2, probes)
    }

    @Test
    fun `rete di sicurezza dei 20 secondi`() {
        fun toggle(onLan: Boolean = false, hint: Boolean = true, seen: Boolean = false, since: Long = 20_000, lan: Boolean = true, keepalive: Boolean = true) =
            EndpointPolicy.shouldToggle(onLan, hint, seen, since, lan, keepalive, togglesWithoutHandshake = 0)
        // Casa senza «hairpin» e senza prova possibile: dal pubblico all'endpoint di casa dopo 20 s senza risposta.
        assertTrue(toggle())
        // Dall'endpoint di casa al pubblico sempre, anche senza la stessa barra 24.
        assertTrue(toggle(onLan = true, hint = false))
        // Verso casa solo se la barra 24 è la stessa: da un'altra rete non può funzionare.
        assertFalse(toggle(hint = false))
        // Con un handshake da quando è applicato non si cambia (R2).
        assertFalse(toggle(seen = true))
        assertFalse(toggle(since = 19_999))
        assertFalse(toggle(lan = false))
        assertFalse(toggle(keepalive = false))
    }

    @Test
    fun `server che non risponde da nessuno dei due endpoint - dopo tre cambi uno ogni 2 minuti`() {
        fun toggle(count: Int, since: Long) = EndpointPolicy.shouldToggle(false, true, false, since, true, true, count)
        assertEquals(20_000L, EndpointPolicy.toggleDelay(0))
        assertEquals(20_000L, EndpointPolicy.toggleDelay(2))
        assertEquals(120_000L, EndpointPolicy.toggleDelay(3))
        assertEquals(120_000L, EndpointPolicy.toggleDelay(50))
        assertTrue(toggle(count = 2, since = 20_000))
        // Niente altalena senza fine (prima ogni 21 s per sempre, con 1,5 s di VPN giù a ogni giro).
        assertFalse(toggle(count = 3, since = 20_000))
        assertFalse(toggle(count = 3, since = 119_999))
        assertTrue(toggle(count = 3, since = 120_000))
    }

    @Test
    fun `chiave delle reti locali - l'ordine non conta`() {
        assertEquals(EndpointPolicy.networkKey(listOf("b", "a")), EndpointPolicy.networkKey(listOf("a", "b")))
        assertFalse(EndpointPolicy.networkKey(listOf("a")) == EndpointPolicy.networkKey(listOf("a", "b")))
        assertEquals("", EndpointPolicy.networkKey(emptyList()))
    }

    @Test
    fun `indirizzo locale nella stessa barra 24 dell'endpoint di casa`() {
        assertEquals("192.168.1.57", VpnEndpointChoice.matchingLocal("192.168.1.10:51820", listOf("10.0.0.3", "192.168.1.57")))
        assertNull(VpnEndpointChoice.matchingLocal("192.168.1.10:51820", listOf("192.168.2.57")))
        assertNull(VpnEndpointChoice.matchingLocal("nas.local:51820", listOf("192.168.1.57")))
    }
}
