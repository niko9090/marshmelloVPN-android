package io.github.niko9090.marshmellovpn.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * I file in arrivo senza nessuna domanda (come su Windows e Linux): dal server finto (le rotte di rdpm-sync 1.4.0) al
 * file salvato e all'unico avviso «Ricevuto «nome» da PC», passando dal giro del Poller ([Inbox.sync]) e dal motore a
 * pezzi. Ogni domanda ([ReceiveDialogs]: accettare, scegliere la cartella, confermare) fa fallire la prova.
 */
class RicezioneSenzaDomandeTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var fake: FileAPezziTest.FakeFiles
    private lateinit var platform: FlakyPlatform
    private lateinit var session: AccountSession
    private lateinit var engine: TransferEngine
    private lateinit var inbox: Inbox
    private val scopes = mutableListOf<CoroutineScope>()
    private val ui = RecordingUi()
    private val questions = AtomicInteger()

    /** L'orologio della casella (le attese fra un tentativo e l'altro): lo muove la prova. */
    @Volatile private var clock = 0L

    /** Ogni domanda fa fallire la prova (e si conta, nel caso un thread del motore inghiottisse l'errore). */
    private val noDialogs = object : ReceiveDialogs {
        override fun askToSave(file: IncomingFile): Boolean = asked("salvo «${file.fileName}»?")

        override fun chooseFolder(): String? = asked("in quale cartella?")

        override fun confirm(text: String): Boolean = asked("confermi? $text")

        private fun asked(what: String): Nothing {
            questions.incrementAndGet()
            throw AssertionError("La ricezione ha fatto una domanda: $what")
        }
    }

    @Before
    fun setUp() {
        fake = FileAPezziTest.FakeFiles()
        server = MockWebServer()
        server.dispatcher = fake
        server.start()
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
        platform = FlakyPlatform(FileAPezziTest.TestPlatform(folder.newFolder("Download")))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        session = AccountSession(FileAPezziTest.Vault(server.url("/").toString()), { "Telefono" }, iterations = 10, onSignInRequired = {})
        lateinit var box: Inbox
        engine = TransferEngine(
            session, platform, scope, Dispatchers.IO, backoff = { 20L }, downloadPartSize = FileAPezziTest.PART.toLong(),
            onEvent = { box.onEvent(it) },
        )
        box = Inbox(
            engine,
            rejectOnServer = { f -> session.call { c, t -> c.reject(t, "Telefono", f) } },
            ui = ui,
            dialogs = noDialogs,
            now = { clock },
        )
        inbox = box
    }

    @After
    fun tearDown() {
        fake.release.countDown()
        scopes.forEach { it.cancel() }
        server.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
        assertEquals("nessuna domanda", 0, questions.get())
    }

    /** Un giro del Poller: l'elenco dal server (come [io.github.niko9090.marshmellovpn.work.Transfers.check]), poi la casella. */
    private fun round() = inbox.sync(Inbox.files(session.call { c, t -> c.listIncoming(t, "Telefono") }))

    private fun ready(id: String, name: String, size: Int, from: String = "PC-CASA"): ByteArray {
        val bytes = Random(size).nextBytes(size)
        fake.ready[id] = FileAPezziTest.FakeFiles.Ready(from, "Telefono", name, bytes)
        return bytes
    }

    private fun waitUntil(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) fail("Non succede: $what")
            Thread.sleep(10)
        }
    }

    @Test
    fun `un file in arrivo si salva da solo e alla fine c'è solo l'avviso «Ricevuto … da …»`() {
        val bytes = ready("f1", "relazione.pdf", FileAPezziTest.PART * 3 + 11)
        round()
        waitUntil("file salvato") { ui.saved.isNotEmpty() }
        val (file, where, open) = ui.saved.single()
        assertEquals("relazione.pdf", file.fileName)
        assertEquals("PC-CASA", file.from)
        assertEquals("Ricevuto «relazione.pdf» da PC-CASA", FileModel.receivedTitle(file.fileName, file.from))
        assertArrayEquals(bytes, File(where).readBytes())
        // Toccando l'avviso si apre il file stesso (qui un percorso; nel telefono l'URI di Download).
        assertEquals(where, open)
        assertTrue(ui.said.contains(FileModel.receivedText("PC-CASA", where)))
        // Il server sa che è arrivato; niente rifiuti, niente file fermi, niente avvisi di problemi.
        waitUntil("conferma al server") { !fake.ready.containsKey("f1") }
        assertTrue(fake.log.contains("POST done"))
        assertFalse(fake.log.contains("POST reject"))
        assertTrue(ui.waiting.isEmpty())
        assertTrue(ui.stuck.isEmpty())
        // Il giro dopo non trova più niente da fare.
        round()
        Thread.sleep(200)
        assertEquals(1, ui.saved.size)
    }

    @Test
    fun `più file da più PC - tutti da soli, nello stesso giro`() {
        val a = ready("f1", "foto.jpg", 2_000, from = "PC-CASA")
        val b = ready("f2", "nota.txt", 10, from = "PC-UFFICIO")
        val c = ready("f3", "vuoto.bin", 0, from = "PC-CASA")
        round()
        waitUntil("tre file salvati") { ui.saved.size == 3 }
        val byName = ui.saved.associate { it.first.fileName to File(it.second).readBytes() }
        assertArrayEquals(a, byName["foto.jpg"])
        assertArrayEquals(b, byName["nota.txt"])
        assertArrayEquals(c, byName["vuoto.bin"])
        assertEquals(setOf("PC-CASA", "PC-UFFICIO"), ui.saved.map { it.first.from }.toSet())
    }

    @Test
    fun `salvataggio che non riesce - si riprova da solo, anche dopo il terzo tentativo, senza aspettare l'utente`() {
        val bytes = ready("f1", "grande.zip", 3_000)
        platform.failures.set(4)
        round()
        waitUntil("primo errore") { ui.said.size == 1 }
        assertEquals(listOf("f1"), ui.waiting.map { it.id })
        // Secondo e terzo tentativo, un minuto dopo l'altro.
        for (n in 2..3) {
            clock += AutoReceive.RETRY_AFTER_MS
            round()
            waitUntil("errore $n") { ui.said.size == n }
        }
        // Al terzo un avviso, una volta sola: nessuna domanda e nessun pulsante da premere per forza.
        assertEquals(1, ui.stuck.size)
        // Dopo il terzo si aspetta di più, ma si riprova lo stesso.
        clock += AutoReceive.RETRY_AFTER_MS
        round()
        Thread.sleep(200)
        assertEquals("ancora fermo: non è il momento", 3, platform.opened.get())
        clock += AutoReceive.RETRY_SLOW_MS
        round()
        waitUntil("quarto errore") { ui.said.size == 4 }
        assertEquals(1, ui.stuck.size)
        // Il quinto tentativo riesce: file salvato, elenco vuoto, avviso finale.
        clock += AutoReceive.RETRY_SLOW_MS
        round()
        waitUntil("file salvato") { ui.saved.isNotEmpty() }
        assertArrayEquals(bytes, File(ui.saved.single().second).readBytes())
        assertTrue(ui.waiting.isEmpty())
        assertEquals(5, platform.opened.get())
    }

    @Test
    fun `Rifiuta su una ricezione in corso - via il file a metà, rifiuto sul server, e non torna più`() {
        platform.inner.width = 1
        fake.holdRange = FileAPezziTest.PART.toLong()
        ready("f1", "film.mkv", FileAPezziTest.PART * 3)
        round()
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        // Come «Rifiuta» nell'elenco dei trasferimenti (Transfers.reject).
        engine.cancel(engine.views.value.single { it.serverId == "f1" }.key)
        waitUntil("rifiuto sul server") { fake.log.contains("POST reject") }
        fake.release.countDown()
        assertFalse(fake.ready.containsKey("f1"))
        assertTrue(ui.forgotten.contains("f1"))
        assertTrue(ui.said.contains(FileModel.rejectedText("film.mkv")))
        waitUntil("file a metà tolto") { platform.inner.dir.listFiles()!!.isEmpty() }
        round()
        Thread.sleep(200)
        assertTrue(ui.saved.isEmpty())
        assertFalse(fake.log.contains("POST done"))
    }

    @Test
    fun `Rifiuta su un file fermo - e se il server intanto non risponde, il file non si riceve lo stesso`() {
        ready("f1", "doc.pdf", 500)
        platform.failures.set(1)
        round()
        waitUntil("errore") { ui.waiting.isNotEmpty() }
        val stopped = ui.waiting.single()
        // Il rifiuto non arriva (server giù): lo si dice, e il file resta escluso.
        fake.rejectDown.set(1)
        assertEquals(FileModel.rejectLaterText("doc.pdf"), inbox.reject(stopped))
        assertTrue(ui.waiting.isEmpty())
        assertTrue(ui.forgotten.contains("f1"))
        // Il server torna: al giro dopo il rifiuto arriva, e il file non si scarica.
        clock += AutoReceive.RETRY_SLOW_MS
        round()
        assertTrue(fake.log.contains("POST reject"))
        assertFalse(fake.ready.containsKey("f1"))
        Thread.sleep(200)
        assertTrue(ui.saved.isEmpty())
        assertEquals(1, platform.opened.get())
    }

    /** Gli avvisi, registrati. */
    private class RecordingUi : ReceiveUi {
        val saved = CopyOnWriteArrayList<Triple<IncomingFile, String, String>>()
        val stuck = CopyOnWriteArrayList<String>()
        val forgotten = CopyOnWriteArrayList<String>()
        val said = CopyOnWriteArrayList<String>()

        @Volatile var waiting: List<IncomingFile> = emptyList()

        override fun saved(file: IncomingFile, where: String, open: String) {
            saved += Triple(file, where, open)
        }

        override fun stuck(file: IncomingFile, why: String) {
            stuck += file.id
        }

        override fun forget(id: String) {
            forgotten += id
        }

        override fun say(text: String) {
            said += text
        }

        override fun waiting(files: List<IncomingFile>) {
            waiting = files
        }
    }

    /** Il telefono finto, con il disco che può dire di no qualche volta (Download pieno, per esempio). */
    private class FlakyPlatform(val inner: FileAPezziTest.TestPlatform) : TransferPlatform by inner {
        val failures = AtomicInteger()
        val opened = AtomicInteger()

        override fun openTarget(record: TransferRecord): OpenedTarget {
            opened.incrementAndGet()
            if (failures.getAndDecrement() > 0) throw IOException("Non riesco a scrivere in Download.")
            return inner.openTarget(record)
        }
    }
}
