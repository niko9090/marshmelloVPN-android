package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Aggiorna marshmelloVPN» fra i dispositivi dell'account: stesso comando e stessi testi del client Windows 2.6.0. */
class AggiornaDaLontanoTest {
    private fun cmd(name: String = RemoteUpdate.FILE_NAME, size: Long = 60) = IncomingFile("u1", "PC-FISSO", name, size, null)

    @Test
    fun comandoSoloConIlNomeGiustoEPiccolo() {
        assertEquals("aggiorna.mvpn.cmd", RemoteUpdate.FILE_NAME)
        assertTrue(RemoteUpdate.isCommand(cmd()))
        assertTrue(RemoteUpdate.isCommand(cmd("AGGIORNA.MVPN.CMD")))
        assertFalse(RemoteUpdate.isCommand(cmd(size = RemoteUpdate.MAX_BYTES + 1)))
        assertFalse(RemoteUpdate.isCommand(cmd("aggiorna.mvpn.cmd.apk")))
        assertFalse(RemoteUpdate.isCommand(cmd(VpnTextMessage.FILE_NAME)))
        assertFalse(VpnTextMessage.isTextMessage(cmd()))
        assertTrue(RemoteUpdate.body("S25 di nik").size <= RemoteUpdate.MAX_BYTES)
    }

    @Test
    fun avanzamentoComeSuWindows() {
        val s = RemoteUpdate.parseStatus(RemoteUpdate.statusBody(UpdatePhase.SCARICO, 45, "2.7.0").toString(Charsets.UTF_8))!!
        assertEquals(RemoteUpdateStatus(UpdatePhase.SCARICO, 45, "2.7.0", ""), s)
        assertEquals("Scarico la 2.7.0… 45%", RemoteUpdate.statusLine(s))
        assertEquals(41, RemoteUpdate.overall(s))
        // lo stesso testo che scrive Windows
        assertEquals(UpdatePhase.FATTO, RemoteUpdate.parseStatus("fatto|100|2.7.0|")!!.phase)
        assertEquals("Fatto: gira la 2.7.0.", RemoteUpdate.statusLine(RemoteUpdate.parseStatus("fatto|100|2.7.0|")!!))
        assertEquals(UpdatePhase.GIA, RemoteUpdate.parseStatus("gia|100|2.7.0")!!.phase)
        assertEquals(null, RemoteUpdate.parseStatus("boh|1|2"))
        assertTrue(RemoteUpdate.isControl(cmd(RemoteUpdate.STATUS_FILE_NAME)))
        assertFalse(RemoteUpdate.isCommand(cmd(RemoteUpdate.STATUS_FILE_NAME)))
        val a = RemoteUpdateStatus(UpdatePhase.SCARICO, 11, "2.7.0")
        assertFalse(RemoteUpdate.worthSending(a, a.copy(percent = 19)))
        assertTrue(RemoteUpdate.worthSending(a, a.copy(percent = 20)))
    }

    @Test
    fun testiComeSuWindows() {
        assertEquals("S25: marshmelloVPN aggiornata alla 1.3.0.", RemoteUpdate.updatedReply("S25", "1.3.0"))
        assertEquals("S25: marshmelloVPN è già aggiornata (1.3.0).", RemoteUpdate.upToDateReply("S25", "1.3.0"))
        assertTrue(RemoteUpdate.failedReply("S25", "x").startsWith("S25: aggiornamento di marshmelloVPN non riuscito. "))
        assertTrue(RemoteUpdate.sentAllText(3).contains("3 dispositivi"))
    }
}
