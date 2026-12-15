package io.github.niko9090.marshmellovpn.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** La chat «Messaggi ricevuti», il ritmo dei controlli e il salvataggio automatico dei file in arrivo. */
class MessaggiRicevutiTest {
    private val rome: ZoneId = ZoneId.of("Europe/Rome")
    private val now: Long = Instant.parse("2026-12-12T21:00:00Z").toEpochMilli() // le 22:00 in Italia
    private val day = 24L * 60 * 60 * 1000

    private data class Msg(val id: Int, val at: Long)

    @Test
    fun `i messaggi restano - si tolgono solo quelli oltre i 30 giorni`() {
        val list = listOf(Msg(1, now - 31 * day), Msg(2, now - 30 * day), Msg(3, now - day), Msg(4, now))
        assertEquals(listOf(2, 3, 4), ReceivedTexts.trim(list, now) { it.at }.map { it.id })
        assertEquals(emptyList<Msg>(), ReceivedTexts.trim(emptyList<Msg>(), now) { it.at })
    }

    @Test
    fun `si tengono gli ultimi 50 nell'ordine di arrivo`() {
        val list = (1..60).map { Msg(it, now - (60 - it) * 1000L) }
        val kept = ReceivedTexts.trim(list, now) { it.at }
        assertEquals(ReceivedTexts.MAX, kept.size)
        assertEquals(11, kept.first().id)
        assertEquals(60, kept.last().id)
    }

    @Test
    fun `intestazione - solo l'ora oggi, giorno e ora gli altri giorni`() {
        val today = Instant.parse("2026-12-12T20:35:00Z").toEpochMilli()
        val yesterday = Instant.parse("2026-12-11T20:35:00Z").toEpochMilli()
        assertEquals("PC-FISSO · 21:35", ReceivedTexts.header("PC-FISSO", today, now, rome))
        assertEquals("PC-FISSO · 11/12 21:35", ReceivedTexts.header("PC-FISSO", yesterday, now, rome))
        // Poco dopo mezzanotte in Italia è già «ieri» anche se in UTC è lo stesso giorno.
        val justAfterMidnight = Instant.parse("2026-12-12T23:10:00Z").toEpochMilli()
        assertEquals("PC-FISSO · 12/12 21:35", ReceivedTexts.header("PC-FISSO", today, justAfterMidnight, rome))
    }

    @Test
    fun `conteggi e frasi`() {
        assertEquals("1 messaggio", ReceivedTexts.count(1))
        assertEquals("7 messaggi", ReceivedTexts.count(7))
        assertEquals("1 messaggio nuovo", ReceivedTexts.newCount(1))
        assertEquals("3 messaggi nuovi", ReceivedTexts.newCount(3))
        assertEquals("Testo da PC-FISSO: lo trovi in «Messaggi ricevuti».", ReceivedTexts.arrivedText("PC-FISSO"))
    }

    @Test
    fun `con l'app davanti gli arrivi ogni 5 secondi e l'elenco dei PC ogni 30`() {
        assertEquals(5_000L, PollSchedule.waitMs(foreground = true))
        assertEquals(30_000L, PollSchedule.overviewEveryMs(foreground = true))
        // Il primo giro e una richiesta esplicita rileggono sempre l'elenco.
        assertTrue(PollSchedule.overviewDue(foreground = true, asked = false, lastMs = null, nowMs = 0))
        assertTrue(PollSchedule.overviewDue(foreground = true, asked = true, lastMs = 1_000, nowMs = 2_000))
        // Giri ogni 5 secondi (più il tempo del giro): l'elenco al sesto, non prima.
        val giri = (1..6).map { it * 5_050L }
        assertEquals(listOf(false, false, false, false, false, true), giri.map { PollSchedule.overviewDue(true, false, 0L, it) })
    }

    @Test
    fun `con l'app dietro gli arrivi ogni 30 secondi e l'elenco dei PC ogni 2 minuti`() {
        assertEquals(30_000L, PollSchedule.waitMs(foreground = false))
        assertEquals(120_000L, PollSchedule.overviewEveryMs(foreground = false))
        val giri = (1..4).map { it * 30_200L }
        assertEquals(listOf(false, false, false, true), giri.map { PollSchedule.overviewDue(false, false, 0L, it) })
    }

    @Test
    fun `un file non salvato si riprova da solo - tre volte dopo un minuto, poi ogni dieci, senza fermarsi`() {
        assertTrue(AutoReceive.shouldTry(null, 0))
        val first = AutoReceive.failed(null, 1_000)
        assertEquals(AutoReceive.Attempt(1, 1_000), first)
        assertFalse(AutoReceive.tell(first))
        assertFalse(AutoReceive.shouldTry(first, 1_000 + AutoReceive.RETRY_AFTER_MS - 1))
        assertTrue(AutoReceive.shouldTry(first, 1_000 + AutoReceive.RETRY_AFTER_MS))
        val second = AutoReceive.failed(first, 70_000)
        val third = AutoReceive.failed(second, 140_000)
        assertFalse(AutoReceive.tell(second))
        // Al terzo un avviso, una volta sola: nessuna domanda, e si continua a riprovare.
        assertTrue(AutoReceive.tell(third))
        assertFalse(AutoReceive.shouldTry(third, 140_000 + AutoReceive.RETRY_AFTER_MS))
        assertTrue(AutoReceive.shouldTry(third, 140_000 + AutoReceive.RETRY_SLOW_MS))
        var a = third
        repeat(20) { a = AutoReceive.failed(a, a.lastFailMs + AutoReceive.RETRY_SLOW_MS) }
        assertFalse(AutoReceive.tell(a))
        assertTrue("non si aspetta mai l'utente", AutoReceive.shouldTry(a, a.lastFailMs + AutoReceive.RETRY_SLOW_MS))
        // Si ferma solo un file con cui riprovare non serve (sempre rovinato): lo si dice subito.
        val broken = AutoReceive.failed(null, 0, final = true)
        assertTrue(AutoReceive.tell(broken))
        assertFalse(AutoReceive.shouldTry(broken, 24 * 3_600_000L))
    }

    @Test
    fun `file ricevuti - direttamente in Download, la radice`() {
        // Come ha chiesto l'utente: niente più Download/marshmelloVPN per i file nuovi.
        // Il nome di Environment.DIRECTORY_DOWNLOADS (nelle prove JVM Android non c'è).
        assertEquals("Download", ReceiveFolder.DOWNLOADS)
        assertEquals("Download/", ReceiveFolder.RELATIVE_PATH)
        assertEquals("Download/relazione.pdf", ReceiveFolder.where("relazione.pdf"))
        assertFalse(ReceiveFolder.RELATIVE_PATH.contains("marshmelloVPN"))
    }

    @Test
    fun `lavoro in sottofondo - acceso finché qualcosa arriva, al massimo nove minuti`() {
        assertTrue(InboxSchedule.keepRunning(receiving = true, elapsedMs = 0))
        assertFalse(InboxSchedule.keepRunning(receiving = false, elapsedMs = 0))
        assertFalse(InboxSchedule.keepRunning(receiving = true, elapsedMs = InboxSchedule.MAX_RUN_MS))
        assertTrue("Android lo ferma comunque a 10 minuti", InboxSchedule.MAX_RUN_MS < 10 * 60_000L)
        assertEquals(15 * 60_000L, InboxSchedule.PERIOD_MS)
    }

    @Test
    fun `frasi dei file - niente più Accetta`() {
        assertEquals("«foto.jpg» inviato a PC-FISSO.", FileModel.sentText("PC-FISSO", "foto.jpg"))
        assertEquals("3 file inviati a PC-FISSO.", FileModel.sentManyText("PC-FISSO", 3))
        assertEquals("Ricevuto «foto.jpg» da PC-FISSO", FileModel.receivedTitle("foto.jpg", "PC-FISSO"))
        assertEquals("Salvato in Download/foto.jpg. Tocca per aprirlo.", FileModel.savedText(ReceiveFolder.where("foto.jpg")))
        assertEquals("«foto.jpg» rifiutato.", FileModel.rejectedText("foto.jpg"))
        assertEquals("Rifiuta", TransferText.REJECT)
        assertEquals(
            "File ricevuto da PC-FISSO: salvato in Download/foto.jpg",
            FileModel.receivedText("PC-FISSO", ReceiveFolder.where("foto.jpg")),
        )
        assertEquals("File da PC-FISSO non ancora salvato", FileModel.waitingTitle("PC-FISSO"))
        assertEquals("«foto.jpg»: Il server non risponde.", FileModel.waitingText("foto.jpg", "Il server non risponde."))
    }
}
