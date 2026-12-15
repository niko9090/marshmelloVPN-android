package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Il relay di una sessione dell'app con un ponte finto: il ponte si apre prima del profilo col relay, il WebSocket parte
 * solo quando il profilo è su, il ponte si chiude tornando all'UDP, il profilo di prima resta col suo ponte se il cambio
 * non riesce, e un server senza relay non si riprova per un'ora o fino al cambio di rete.
 */
class RelaySwitchTest {
    private class FakeBridge(
        val url: String,
        val path: RelayPath,
        val listener: RelayBridge.Listener,
        private val port: Int,
        private val failOpen: Boolean,
    ) : RelayBridge {
        var opened = 0
        var connects = 0
        var reconnects = 0
        var closed = false

        override fun open(): Int {
            opened++
            if (failOpen) throw IOException("nessuna porta libera")
            return port
        }

        override fun connect() {
            connects++
        }

        override fun reconnect() {
            reconnects++
        }

        override fun close() {
            closed = true
        }
    }

    private val made = mutableListOf<FakeBridge>()
    private val log = mutableListOf<String>()
    private val withoutRelay = mutableListOf<Int>()
    private var broken = 0
    private var clock = 1_000_000L
    private var failOpen = false

    private val relay = RelaySwitch(
        newBridge = { url, path, listener -> FakeBridge(url, path, listener, 40_000 + made.size, failOpen).also { made += it } },
        log = { log += it },
        onServerWithoutRelay = { withoutRelay += it },
        onBroken = { broken++ },
        now = { clock },
    )

    private val url = "wss://vpn.example.com:8443/v1/vpn/relay"

    private fun path(ip: String?) = RelayPath(pins = ip?.let { mapOf("vpn.example.com" to it) }.orEmpty(), excludedIp = ip)

    @Test
    fun `il ponte si apre prima e il WebSocket parte col profilo su`() {
        assertEquals(40_000, relay.prepare(url, path("203.0.113.5")))
        val b = made.single()
        assertEquals(1, b.opened)
        assertEquals(0, b.connects)
        assertFalse(relay.inUse)
        relay.commit(relayApplied = true)
        assertEquals(1, b.connects)
        assertTrue(relay.inUse)
        assertEquals(path("203.0.113.5"), b.path)
    }

    @Test
    fun `stesso relay di nuovo (per esempio l'uscita da casa cambiata) - stesso ponte e stessa porta`() {
        relay.prepare(url, path("203.0.113.5"))
        relay.commit(true)
        assertEquals(40_000, relay.prepare(url, path("203.0.113.5")))
        relay.commit(true)
        assertEquals(1, made.size)
        assertFalse(made[0].closed)
    }

    @Test
    fun `tornando all'UDP il ponte si chiude`() {
        relay.prepare(url, path("203.0.113.5"))
        relay.commit(true)
        relay.commit(relayApplied = false)
        assertTrue(made[0].closed)
        assertFalse(relay.inUse)
    }

    @Test
    fun `cambio verso il relay non riuscito - il ponte nuovo si chiude, l'UDP di prima resta`() {
        relay.prepare(url, path("203.0.113.5"))
        relay.rollback()
        assertTrue(made[0].closed)
        assertEquals(0, made[0].connects)
        assertFalse(relay.inUse)
    }

    @Test
    fun `cambio dal relay non riuscito - il profilo di prima ritrova il suo ponte`() {
        relay.prepare(url, path("203.0.113.5"))
        relay.commit(true)
        // Verso l'UDP: il cambio non riesce, torna il profilo col relay.
        relay.rollback()
        assertFalse(made[0].closed)
        assertTrue(relay.inUse)
        // Il server del relay ha cambiato IPv4: ponte nuovo, ma il vecchio resta finché il cambio non riesce.
        assertEquals(40_001, relay.prepare(url, path("203.0.113.9")))
        relay.rollback()
        assertTrue(made[1].closed)
        assertFalse(made[0].closed)
        relay.prepare(url, path("203.0.113.9"))
        relay.commit(true)
        assertTrue(made[0].closed)
        assertFalse(made[2].closed)
        assertEquals(1, made[2].connects)
    }

    @Test
    fun `server senza relay - non si riprova per un'ora`() {
        assertTrue(relay.available)
        assertNull(relay.unsupportedCode)
        relay.prepare(url, path(null))
        relay.commit(true)
        made[0].listener.onUnsupported(404)
        assertFalse(relay.available)
        assertEquals(404, relay.unsupportedCode)
        assertTrue(made[0].closed)
        assertFalse(relay.inUse)
        assertEquals(listOf(404), withoutRelay)
        assertTrue(log.toString(), log.contains(LinkText.noRelay(404)))
        // Un secondo avviso dallo stesso ponte non conta.
        made[0].listener.onUnsupported(404)
        assertEquals(listOf(404), withoutRelay)
        // Può essere stato un proxy aziendale: dopo un'ora si riprova.
        clock += 3_599_999
        assertFalse(relay.available)
        clock += 1
        assertTrue(relay.available)
        assertNull(relay.unsupportedCode)
    }

    @Test
    fun `server senza relay in automatico - si riprova dopo 2 minuti`() {
        var always = false
        var udp = false
        val auto = RelaySwitch(
            newBridge = { u, p, listener -> FakeBridge(u, p, listener, 41_000 + made.size, false).also { made += it } },
            log = { log += it },
            onServerWithoutRelay = { withoutRelay += it },
            now = { clock },
            retryMs = { LinkPolicy.relayRetryMs(always, udp) },
        )
        auto.prepare(url, path(null))
        auto.commit(true)
        made.last().listener.onUnsupported(400)
        assertFalse(auto.available)
        assertEquals(400, auto.unsupportedCode)
        clock += 119_999
        assertFalse(auto.available)
        clock += 1
        assertTrue(auto.available)
        // «Sempre via HTTPS» con l'UDP muto: la VPN è giù, bastano i 2 minuti.
        always = true
        assertTrue(auto.available)
        // Con l'UDP che risponde il relay si proverebbe spegnendo un tunnel che va: lì resta l'ora.
        udp = true
        assertFalse(auto.available)
        clock += 3_600_000 - 120_000
        assertTrue(auto.available)
    }

    @Test
    fun `server senza relay - si riprova anche quando cambia la rete`() {
        relay.prepare(url, path(null))
        relay.commit(true)
        made[0].listener.onUnsupported(426)
        assertFalse(relay.available)
        relay.networkChanged()
        assertTrue(relay.available)
    }

    @Test
    fun `rete cambiata col relay in uso - il WebSocket si riapre subito`() {
        // Dal Wi-Fi al 5G con «sempre via HTTPS»: il WebSocket di prima è morto, non si aspetta che il ping se ne accorga.
        relay.networkChanged()
        relay.prepare(url, path("203.0.113.5"))
        assertEquals(0, made[0].reconnects)
        relay.commit(true)
        relay.networkChanged()
        assertEquals(1, made[0].reconnects)
        relay.commit(false)
        relay.networkChanged()
        assertEquals(1, made[0].reconnects)
    }

    @Test
    fun `ponte guasto - chiuso e segnalato, il tentativo cade subito`() {
        relay.prepare(url, path("203.0.113.5"))
        relay.commit(true)
        made[0].listener.onBroken("guasto nel ponte locale")
        assertTrue(made[0].closed)
        assertFalse(relay.inUse)
        assertEquals(1, broken)
        assertTrue(relay.available)
        assertTrue(log.toString(), log.contains("Collegamento via HTTPS guasto: guasto nel ponte locale"))
        // Un avviso da un ponte non più in uso non conta.
        made[0].listener.onBroken("ancora")
        assertEquals(1, broken)
    }

    @Test
    fun `ponte che non si apre - chiuso subito, niente preparato`() {
        failOpen = true
        assertThrows(IOException::class.java) { relay.prepare(url, path("203.0.113.5")) }
        assertTrue(made.single().closed)
        // Il profilo nuovo non sale: rollback e commit non trovano niente di preparato.
        relay.rollback()
        relay.commit(relayApplied = true)
        assertEquals(0, made.single().connects)
        assertFalse(relay.inUse)
    }

    @Test
    fun `avvisi di un ponte già chiuso - ignorati`() {
        relay.prepare(url, path(null))
        relay.commit(true)
        relay.commit(false)
        made[0].listener.onUnsupported(426)
        made[0].listener.onConnected()
        assertTrue(relay.available)
        assertEquals(emptyList<Int>(), withoutRelay)
        assertTrue(log.toString(), log.isEmpty())
    }

    @Test
    fun `registro - aperto e problemi del ponte in uso`() {
        relay.prepare(url, path(null))
        relay.commit(true)
        made[0].listener.onConnected()
        made[0].listener.onProblem("connessione rifiutata")
        assertEquals(listOf("Collegamento via HTTPS aperto ($url)", "Collegamento via HTTPS non riuscito: connessione rifiutata"), log)
    }

    @Test
    fun `spegnendo la VPN si chiude tutto`() {
        relay.prepare(url, path(null))
        relay.commit(true)
        relay.prepare(url, path("203.0.113.9"))
        relay.stop()
        assertTrue(made.all { it.closed })
        assertFalse(relay.inUse)
        assertSame(true, relay.available)
    }
}
