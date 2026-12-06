package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PeerProtocolTest {
    private fun text(m: PeerMessage) = String(PeerProtocol.encode(m), Charsets.UTF_8)

    @Test
    fun `codifica come JsonSerializerDefaults Web di dotNET`() {
        // Gli stessi byte che scrive PeerProtocol.Encode di Windows: camelCase, null omessi, 0 e "" scritti.
        assertEquals("""{"v":1,"op":"info","id":"abc","sent":0,"error":""}""", text(PeerMessage(op = "info", id = "abc")))
        assertEquals(
            """{"v":1,"op":"accendi","id":"abc","macs":["AA-BB-CC-DD-EE-01"],"sent":0,"error":""}""",
            text(PeerMessage(op = "accendi", id = "abc", macs = listOf("AA-BB-CC-DD-EE-01"))),
        )
        val info = PeerInfo("PC", listOf("AA-BB-CC-DD-EE-01"), listOf(PeerNetwork("router:00-11-22-33-44-55", "192.168.1.0/24", "192.168.1.1")))
        assertEquals(
            """{"v":1,"op":"info","id":"x","info":{"name":"PC","macs":["AA-BB-CC-DD-EE-01"],"networks":[{"id":"router:00-11-22-33-44-55","subnet":"192.168.1.0/24","gateway":"192.168.1.1"}]},"sent":0,"error":""}""",
            text(PeerMessage(op = "info", id = "x", info = info)),
        )
    }

    @Test
    fun `decodifica una risposta di Windows`() {
        val raw = """{"v":1,"op":"info","id":"x","info":{"name":"Studio","macs":["aa:bb:cc:dd:ee:02"],"networks":[{"id":"rete:192.168.1.0/24@192.168.1.1","subnet":"192.168.1.0/24","gateway":"192.168.1.1"}]},"sent":0,"error":""}"""
        val m = PeerProtocol.decode(raw.toByteArray())!!
        assertEquals("info", m.op)
        assertEquals("Studio", m.info!!.name)
        assertEquals("192.168.1.1", m.info!!.networks.single().gateway)
        val wake = PeerProtocol.decode("""{"v":1,"op":"accendi","id":"y","sent":6,"error":""}""".toByteArray())!!
        assertEquals(6, wake.sent)
        assertNull(wake.info)
        assertNull(wake.macs)
    }

    @Test
    fun `nomi senza badare alle maiuscole e numeri come testo`() {
        val m = PeerProtocol.decode("""{"V":"1","Op":"info","ID":"z","Error":"no"}""".toByteArray())
        assertNotNull(m)
        assertEquals("no", m!!.error)
    }

    @Test
    fun `pacchetti da scartare`() {
        assertNull(PeerProtocol.decode("""{"v":2,"op":"info","id":"x"}""".toByteArray()))
        assertNull(PeerProtocol.decode("""{"v":1,"op":"cancella","id":"x"}""".toByteArray()))
        assertNull(PeerProtocol.decode("""{"v":1,"op":"info","id":""}""".toByteArray()))
        assertNull(PeerProtocol.decode("""{"v":1,"op":"info"}""".toByteArray()))
        assertNull(PeerProtocol.decode("non json".toByteArray()))
        assertNull(PeerProtocol.decode(ByteArray(0)))
        assertNull(PeerProtocol.decode(ByteArray(5000) { '{'.code.toByte() }))
        assertNull(PeerProtocol.decode(("""{"v":1,"op":"info","id":"""" + "a".repeat(65) + "\"}").toByteArray()))
    }

    @Test
    fun `andata e ritorno`() {
        val m = PeerProtocol.wake(listOf("00-11-22-33-44-55"))
        assertEquals(32, m.id.length)
        assertEquals(m, PeerProtocol.decode(PeerProtocol.encode(m)))
    }

    @Test
    fun `indirizzi fisici`() {
        assertEquals("AA-BB-CC-DD-EE-02", PeerProtocol.normalizeMac("aa:bb:cc:dd:ee:02"))
        assertEquals("AA-BB-CC-DD-EE-02", PeerProtocol.normalizeMac("aabb.ccdd.ee02"))
        assertEquals("AA-BB-CC-DD-EE-02", PeerProtocol.normalizeMac("AABBCCDDEE02"))
        assertNull(PeerProtocol.normalizeMac("00:00:00:00:00:00"))
        assertNull(PeerProtocol.normalizeMac("ff:ff:ff:ff:ff:ff"))
        assertNull(PeerProtocol.normalizeMac("01:00:5e:00:00:01")) // multicast
        assertNull(PeerProtocol.normalizeMac("aa:bb:cc:dd:ee"))
        assertNull(PeerProtocol.normalizeMac("aa/bb/cc/dd/ee/02"))
        assertNull(PeerProtocol.normalizeMac(null))
    }

    @Test
    fun `pacchetto magico`() {
        val p = PeerProtocol.magicPacket("00:11:22:33:44:55")
        assertEquals(102, p.size)
        for (i in 0 until 6) assertEquals(0xFF.toByte(), p[i])
        for (i in 0 until 16) assertArrayEquals(byteArrayOf(0x00, 0x11, 0x22, 0x33, 0x44, 0x55), p.copyOfRange(6 + i * 6, 12 + i * 6))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `pacchetto magico per un indirizzo non valido`() {
        PeerProtocol.magicPacket("ff:ff:ff:ff:ff:ff")
    }

    @Test
    fun `broadcast e rete`() {
        assertEquals("192.168.1.255", PeerProtocol.broadcast("192.168.1.57", 24))
        assertEquals("10.0.3.255", PeerProtocol.broadcast("10.0.2.15", 23))
        assertEquals("192.168.1.0", PeerProtocol.network("192.168.1.57", 24))
        assertEquals("10.0.2.0", PeerProtocol.network("10.0.3.15", 23))
        assertEquals("router:00-11-22-33-44-55", PeerProtocol.networkId("192.168.1.0/24", "192.168.1.1", "00:11:22:33:44:55"))
        assertEquals("rete:192.168.1.0/24@192.168.1.1", PeerProtocol.networkId("192.168.1.0/24", "192.168.1.1", null))
    }

    private val casa = PeerNetwork("router:00-11-22-33-44-55", "192.168.1.0/24", "192.168.1.1")
    private val casaIp = PeerNetwork("rete:192.168.1.0/24@192.168.1.1", "192.168.1.0/24", "192.168.1.1")
    private val ufficio = PeerNetwork("router:66-77-88-99-AA-BB", "10.0.0.0/24", "10.0.0.1")

    @Test
    fun `chi accende - stessa rete, prima per router`() {
        val target = PeerInfo("Fisso", listOf("AA-BB-CC-DD-EE-02"), listOf(casa, casaIp))
        val online = listOf(
            WakeRelayCandidate("Zeta", "10.66.0.9", PeerInfo("Zeta", networks = listOf(casaIp))),
            WakeRelayCandidate("Alfa", "10.66.0.3", PeerInfo("Alfa", networks = listOf(casaIp))),
            WakeRelayCandidate("Router", "10.66.0.4", PeerInfo("Router", networks = listOf(casa))),
            WakeRelayCandidate("Ufficio", "10.66.0.5", PeerInfo("Ufficio", networks = listOf(ufficio))),
            WakeRelayCandidate("Muto", "10.66.0.6", null),
            WakeRelayCandidate("Fisso", "10.66.0.2", PeerInfo("Fisso", networks = listOf(casa))),
        )
        assertEquals(listOf("Router", "Alfa", "Zeta"), WakePlanner.relays(target, online).map { it.name })
        assertTrue(WakePlanner.canWake(target))
        assertFalse(WakePlanner.canWake(PeerInfo("x")))
        assertFalse(WakePlanner.canWake(null))
    }

    @Test
    fun `il telefono nella stessa rete - sottorete e router per IP`() {
        val target = PeerInfo("Fisso", listOf("AA-BB-CC-DD-EE-02"), listOf(casa))
        assertTrue(WakePlanner.phoneOnSameNetwork(target, listOf(casaIp)))
        assertFalse(WakePlanner.phoneOnSameNetwork(target, listOf(PeerNetwork("rete:192.168.1.0/24@192.168.1.254", "192.168.1.0/24", "192.168.1.254"))))
        assertFalse(WakePlanner.phoneOnSameNetwork(target, listOf(ufficio)))
        assertFalse(WakePlanner.phoneOnSameNetwork(target, emptyList()))
    }

    @Test
    fun `pc conosciuti - ricordo, cambi e JSON`() {
        val k = KnownPeers()
        val info = PeerInfo("Fisso", listOf("aa:bb:cc:dd:ee:02", "nonvalido", "aa-bb-cc-dd-ee-02"), listOf(casa))
        assertTrue(k.remember("Fisso", "10.66.0.2", info, 1000))
        assertEquals(listOf("AA-BB-CC-DD-EE-02"), k.find("fisso")!!.macs)
        assertFalse(k.remember("FISSO", "10.66.0.2", info, 2000))
        assertEquals(2000L, k.seenEpochMs("Fisso"))
        val copy = KnownPeers.fromJson(k.toJson())
        assertEquals(k.find("Fisso"), copy.find("Fisso"))
        k.rename("Fisso", "Studio")
        assertNull(k.find("Fisso"))
        assertEquals("Studio", k.find("Studio")!!.name)
        assertNull(KnownPeers.fromJson("rovinato").find("x"))
    }

    @Test
    fun `avvisi - la prima occhiata non avvisa`() {
        val w = PresenceWatcher()
        val followed = setOf("Fisso", "Portatile")
        assertTrue(w.update(listOf("Fisso" to true, "Portatile" to false), followed).isEmpty())
        assertTrue(w.update(listOf("Fisso" to true, "Portatile" to false), followed).isEmpty())
        val changes = w.update(listOf("fisso" to false, "Portatile" to true, "Altro" to true), followed)
        assertEquals(listOf(PresenceChange("Fisso", false), PresenceChange("Portatile", true)), changes)
        assertEquals("2 PC sono cambiati" to "In linea: Portatile\nNon più in linea: Fisso", PresenceWatcher.notification(changes))
        assertEquals("Fisso è in linea" to "Si è appena collegato alla VPN.", PresenceWatcher.notification(listOf(PresenceChange("Fisso", true))))
    }

    @Test
    fun `elenco degli avvisi`() {
        val f = FollowList.fromLines("Fisso\n\n  Studio  \n")
        assertTrue(f.contains("fisso"))
        assertTrue(f.set("Portatile", true))
        assertFalse(f.set("portatile", true))
        assertTrue(f.rename("Studio", "Ufficio"))
        assertEquals(listOf("Fisso", "Portatile", "Ufficio"), f.names.toList())
        assertEquals("Fisso\nPortatile\nUfficio", f.toLines())
    }
}
