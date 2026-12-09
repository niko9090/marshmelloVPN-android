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
