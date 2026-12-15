package io.github.niko9090.marshmellovpn.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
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
import java.io.FileNotFoundException
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * I file a pezzi (rdpm-sync 1.4.0) contro un server finto che fa come quello vero (`server/rdpm-sync/VpnFiles.cs`): invio
 * a pezzi in parallelo, pausa e ripresa (anche dopo un riavvio), file cambiato, server vecchio, Range, impronta sbagliata
 * o assente, 507, annulla, e una fine (`complete`) lenta o la cui risposta si perde.
 */
class FileAPezziTest {
    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var server: MockWebServer
    private lateinit var fake: FakeFiles
    private lateinit var platform: TestPlatform
    private val scopes = mutableListOf<CoroutineScope>()
    private val events = LinkedBlockingQueue<TransferEvent>()
    /** Tutti gli eventi, anche quelli che [next] salta. */
    private val seen = CopyOnWriteArrayList<TransferEvent>()
    /** Quante volte la sessione ha detto che serve di nuovo l'accesso dell'utente. */
    private val signIns = AtomicInteger()

    @Before
    fun setUp() {
        fake = FakeFiles()
        server = MockWebServer()
        server.dispatcher = fake
        server.start()
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
        platform = TestPlatform(folder.newFolder("arrivo"))
    }

    @After
    fun tearDown() {
        fake.release.countDown()
        scopes.forEach { it.cancel() }
        server.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    internal class Vault(override val serverUrl: String) : AccountVault {
        @Volatile var tok: String? = "tok"
        override val username = "utente"
        override fun password() = "pw"
        override fun token() = tok
        override fun saveToken(token: String?) {
            tok = token
        }
    }

    private fun engine(): TransferEngine {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        val session = AccountSession(Vault(server.url("/").toString()), { "Telefono" }, iterations = 10, onSignInRequired = { signIns.incrementAndGet() })
        return TransferEngine(
            session, platform, scope, Dispatchers.IO, backoff = { 20L }, downloadPartSize = PART.toLong(), onEvent = { events.add(it); seen.add(it) },
        )
    }

    private fun file(size: Int, name: String = "foto.jpg"): Pair<File, ByteArray> {
        val bytes = Random(size).nextBytes(size)
        val f = File(folder.root, name)
        f.writeBytes(bytes)
        return f to bytes
    }

    private inline fun <reified T : TransferEvent> next(ms: Long = 15_000): T {
        val deadline = System.currentTimeMillis() + ms
        while (true) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) fail("Nessun evento ${T::class.simpleName}")
            val e = events.poll(left, TimeUnit.MILLISECONDS) ?: fail("Nessun evento ${T::class.simpleName}")
            if (e is T) return e
            if (e is TransferEvent.Failed) fail("Non riuscito: ${e.message}")
        }
    }

    private fun waitUntil(ms: Long = 10_000, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ms
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) fail("Non succede: $what")
            Thread.sleep(10)
        }
    }

    // ---------- invio ----------

    @Test
    fun `invio a pezzi - ogni pezzo con la sua impronta, in parallelo, poi complete`() {
        val (f, bytes) = file(PART * 5 + 300)
        val e = engine()
        e.send("PC-UFFICIO", "foto.jpg", f.path)
        val sent = next<TransferEvent.Sent>()
        assertEquals("foto.jpg", sent.record.name)
        val ready = fake.ready.values.single()
        assertArrayEquals(bytes, ready.bytes)
        assertEquals("PC-UFFICIO", ready.to)
        assertEquals(6, fake.log.count { it.startsWith("PUT ") })
        assertTrue("i pezzi vanno in parallelo", fake.maxInFlight.get() > 1)
        assertTrue(fake.maxInFlight.get() <= 4)
        assertEquals("POST complete", fake.log.last())
        assertTrue(platform.saved.isEmpty())
        assertTrue(e.views.value.isEmpty())
    }

    @Test
    fun `invio - quanti pezzi insieme lo dice l'impostazione`() {
        platform.width = 2
        val (f, _) = file(PART * 8)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertTrue(fake.maxInFlight.get() <= 2)
    }

    @Test
    fun `invio - un file che si legge solo come flusso va un pezzo alla volta, in ordine`() {
        platform.stream = true
        val (f, bytes) = file(PART * 4 + 10)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
        assertEquals(1, fake.maxInFlight.get())
        assertEquals(listOf("PUT 0", "PUT 1", "PUT 2", "PUT 3", "PUT 4"), fake.log.filter { it.startsWith("PUT ") })
    }

    @Test
    fun `invio - file vuoto - zero pezzi e complete subito`() {
        val (f, _) = file(0)
        engine().send("PC-UFFICIO", "vuoto.txt", f.path)
        next<TransferEvent.Sent>()
        assertEquals(listOf("POST uploads", "POST complete"), fake.log.toList())
        assertEquals(0, fake.ready.values.single().bytes.size)
    }

    @Test
    fun `pausa e ripresa - si salva lo stato e dopo si mandano solo i pezzi mancanti, anche dopo un riavvio`() {
        platform.width = 1
        fake.holdPart = 3
        val (f, bytes) = file(PART * 6)
        val e = engine()
        val key = e.send("PC-UFFICIO", "foto.jpg", f.path)
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        e.pause(key)
        waitUntil(what = "in pausa") { e.views.value.single().paused && platform.saved.single().pausedByUser }
        fake.release.countDown()
        val saved = platform.saved.single()
        assertEquals("0-2", saved.parts)
        assertTrue(saved.serverId.isNotEmpty())
        assertEquals(f.path, saved.source)
        assertEquals(bytes.size.toLong(), saved.size)
        assertEquals(f.lastModified(), saved.modified)

        // Riavvio dell'app: un motore nuovo con lo stato salvato. Era in pausa: resta in pausa e non chiama il server.
        scopes.forEach { it.cancel() }
        fake.log.clear()
        fake.holdPart = -1
        val again = engine()
        again.restore()
        Thread.sleep(200)
        assertTrue(fake.log.isEmpty())
        assertTrue(again.views.value.single().paused)

        again.resume(key)
        next<TransferEvent.Sent>()
        assertEquals("GET status", fake.log.first())
        assertEquals(listOf("PUT 3", "PUT 4", "PUT 5"), fake.log.filter { it.startsWith("PUT ") })
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
        assertTrue(platform.saved.isEmpty())
    }

    @Test
    fun `riavvio - un invio non in pausa riparte da solo`() {
        platform.width = 1
        fake.holdPart = 2
        val (f, bytes) = file(PART * 4)
        val e = engine()
        e.send("PC-UFFICIO", "foto.jpg", f.path)
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        // L'app si chiude di colpo (niente pausa): lo stato salvato ha i pezzi fatti.
        scopes.forEach { it.cancel() }
        fake.release.countDown()
        waitUntil(what = "stato salvato") { platform.saved.singleOrNull()?.parts == "0-1" }
        fake.holdPart = -1
        fake.log.clear()
        engine().restore()
        next<TransferEvent.Sent>()
        assertFalse(fake.log.contains("PUT 0"))
        assertFalse(fake.log.contains("PUT 1"))
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
    }

    @Test
    fun `file cambiato mentre era in pausa - l'invio si annulla e lo si dice`() {
        platform.width = 1
        fake.holdPart = 1
        val (f, _) = file(PART * 3)
        val e = engine()
        val key = e.send("PC-UFFICIO", "foto.jpg", f.path)
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        e.pause(key)
        waitUntil(what = "in pausa") { e.views.value.single().paused }
        fake.release.countDown()
        val id = platform.saved.single().serverId
        f.appendBytes(ByteArray(10))
        e.resume(key)
        val failed = events.poll(10, TimeUnit.SECONDS)
        assertTrue(failed is TransferEvent.Failed)
        assertTrue((failed as TransferEvent.Failed).message.contains("è cambiato"))
        waitUntil(what = "annullato sul server") { fake.log.contains("DELETE $id") }
        assertFalse(fake.uploads.containsKey(id))
        assertTrue(platform.saved.isEmpty())
    }

    @Test
    fun `rete che cade e pezzo rovinato - il pezzo si riprova da solo`() {
        fake.failOnce += 1
        fake.corruptOnce += 2
        val (f, bytes) = file(PART * 4)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertEquals(2, fake.log.count { it == "PUT 1" })
        assertEquals(2, fake.log.count { it == "PUT 2" })
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
    }

    @Test
    fun `caricamento scaduto sul server - si ricomincia da capo una volta e lo si dice`() {
        platform.width = 1
        fake.holdPart = 1
        val (f, bytes) = file(PART * 3)
        val e = engine()
        val key = e.send("PC-UFFICIO", "foto.jpg", f.path)
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        e.pause(key)
        waitUntil(what = "in pausa") { e.views.value.single().paused }
        fake.release.countDown()
        fake.holdPart = -1
        fake.uploads.clear() // scaduto
        e.resume(key)
        val note = next<TransferEvent.Note>()
        assertTrue(note.message.contains("ricomincio da capo"))
        next<TransferEvent.Sent>()
        assertEquals(2, fake.log.count { it == "POST uploads" })
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
    }

    @Test
    fun `server pieno - 507 con il messaggio del server, senza nuovi tentativi`() {
        fake.full = "Sul server ci sono 1,0 GB liberi: il file ne occupa 2,0"
        val (f, _) = file(PART * 2)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        val failed = events.poll(10, TimeUnit.SECONDS) as TransferEvent.Failed
        assertEquals("«foto.jpg»: Sul server ci sono 1,0 GB liberi: il file ne occupa 2,0", failed.message)
        assertEquals(listOf("POST uploads"), fake.log.toList())
        assertTrue(platform.saved.isEmpty())
    }

    @Test
    fun `annulla - il server butta via il caricamento e non partono altri pezzi`() {
        platform.width = 1
        fake.holdPart = 1
        val (f, _) = file(PART * 4)
        val e = engine()
        val key = e.send("PC-UFFICIO", "foto.jpg", f.path)
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        val id = platform.saved.single().serverId
        e.cancel(key)
        next<TransferEvent.Cancelled>()
        fake.release.countDown()
        assertTrue(fake.log.contains("DELETE $id"))
        assertFalse(fake.uploads.containsKey(id))
        Thread.sleep(200)
        assertFalse(fake.log.contains("PUT 2"))
        assertTrue(platform.saved.isEmpty())
        assertTrue(e.views.value.isEmpty())
    }

    @Test
    fun `server vecchio - 404 su uploads, il file va con la rotta di prima in un'unica richiesta`() {
        fake.old = true
        val (f, bytes) = file(PART * 3)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertEquals(listOf("POST uploads", "POST files"), fake.log.toList())
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
    }

    @Test
    fun `destinatario sconosciuto - un 404 con il suo codice non è un server vecchio`() {
        fake.unknownRecipient = true
        val (f, _) = file(10)
        engine().send("PC-SPARITO", "foto.jpg", f.path)
        val failed = events.poll(10, TimeUnit.SECONDS) as TransferEvent.Failed
        assertTrue(failed.message.contains("non è nel tuo account"))
        assertEquals(listOf("POST uploads"), fake.log.toList())
    }

    @Test
    fun `file da inviare sparito - lo si dice`() {
        engine().send("PC-UFFICIO", "foto.jpg", File(folder.root, "non-ce.jpg").path)
        val failed = events.poll(10, TimeUnit.SECONDS) as TransferEvent.Failed
        assertTrue(failed.message, failed.message.contains("non esiste più"))
    }

    @Test
    fun `fine dell'invio - la risposta si perde, si richiama complete e il server risponde di nuovo 201`() {
        fake.dropComplete = 1
        val (f, bytes) = file(PART * 3)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertTrue(fake.log.count { it == "POST complete" } >= 2)
        assertEquals(1, fake.log.count { it == "POST uploads" })
        assertEquals(3, fake.log.count { it.startsWith("PUT ") })
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
    }

    @Test
    fun `fine dell'invio - mentre il server controlla il file l'elenco lo dice`() {
        fake.holdComplete = true
        val (f, _) = file(PART * 2)
        val e = engine()
        e.send("PC-UFFICIO", "foto.jpg", f.path)
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        waitUntil(what = "fase di controllo") { e.views.value.singleOrNull()?.phase == TransferPhase.Checking }
        assertEquals("Il server controlla il file…", TransferText.line(e.views.value.single()))
        assertTrue(platform.saved.single().completing)
        fake.release.countDown()
        next<TransferEvent.Sent>()
    }

    @Test
    fun `fine dell'invio - il server non ha più l'invio dopo complete - probabilmente già ricevuto, non si rimanda`() {
        fake.collectOnComplete = true
        val (f, _) = file(PART * 2)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        val failed = events.poll(10, TimeUnit.SECONDS) as TransferEvent.Failed
        assertTrue(failed.message, failed.message.contains("probabilmente PC-UFFICIO l'ha già ricevuto"))
        assertTrue(failed.final)
        assertEquals(1, fake.log.count { it == "POST uploads" })
        assertEquals(2, fake.log.count { it.startsWith("PUT ") })
        assertTrue(platform.saved.isEmpty())
    }

    @Test
    fun `annulla durante il controllo del server - 409 upload_closed, il file arriva lo stesso e lo si dice`() {
        fake.holdComplete = true
        val (f, bytes) = file(PART * 2)
        val e = engine()
        val key = e.send("PC-UFFICIO", "foto.jpg", f.path)
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        val id = platform.saved.single().serverId
        e.cancel(key)
        // Il server vero fa aspettare l'annullamento finché il controllo non è finito.
        waitUntil(what = "annullamento arrivato") { fake.log.contains("DELETE $id") }
        fake.release.countDown()
        val failed = events.poll(10, TimeUnit.SECONDS) as TransferEvent.Failed
        assertTrue(failed.message, failed.message.contains("non si può più annullare"))
        assertTrue(failed.final)
        assertArrayEquals(bytes, fake.ready[id]!!.bytes)
        assertTrue(platform.saved.isEmpty())
        assertTrue(e.views.value.isEmpty())
    }

    @Test
    fun `pezzo arrivato a invio già chiuso - 409 upload_closed, si chiede la fine e basta`() {
        platform.width = 1
        val (f, bytes) = file(PART * 4)
        fake.closeAtPart = 2
        fake.truth = bytes
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertEquals(listOf("POST uploads", "PUT 0", "PUT 1", "PUT 2", "POST complete"), fake.log.toList())
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
    }

    @Test
    fun `mancano pezzi alla fine - 409 parts_missing, si chiedono i pezzi e si rimandano`() {
        platform.width = 1
        fake.loseParts += 1
        val (f, bytes) = file(PART * 3)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertEquals(
            listOf("POST uploads", "PUT 0", "PUT 1", "PUT 2", "POST complete", "GET status", "PUT 1", "POST complete"),
            fake.log.toList(),
        )
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
    }

    @Test
    fun `sessione scaduta con 8 pezzi insieme - un solo nuovo accesso, poi tutti col token nuovo`() {
        platform.width = 8
        fake.expireAfterStart = true
        fake.unauthorizedTogether = CountDownLatch(8)
        val (f, bytes) = file(PART * 8)
        engine().send("PC-UFFICIO", "foto.jpg", f.path)
        next<TransferEvent.Sent>()
        assertEquals(8, fake.unauthorized.get())
        assertEquals(1, fake.logins.get())
        assertEquals(8, fake.log.count { it.startsWith("PUT ") })
        assertArrayEquals(bytes, fake.ready.values.single().bytes)
        assertEquals(0, signIns.get())
    }

    @Test
    fun `sessione scaduta e password rifiutata con 8 pezzi insieme - un solo tentativo di accesso`() {
        platform.width = 8
        fake.expireAfterStart = true
        fake.refuseLogin = true
        fake.unauthorizedTogether = CountDownLatch(8)
        val (f, _) = file(PART * 8)
        val e = engine()
        e.send("PC-UFFICIO", "foto.jpg", f.path)
        waitUntil(what = "fermo in attesa dell'accesso") { e.views.value.singleOrNull()?.let { it.paused && it.note?.contains("password") == true } == true }
        Thread.sleep(300)
        assertEquals(8, fake.unauthorized.get())
        // Il server conta gli accessi sbagliati (5 in 15 minuti bloccano): uno solo, anche con 8 pezzi in attesa.
        assertEquals(1, fake.logins.get())
        assertEquals(1, signIns.get())
        assertTrue(fake.log.none { it.startsWith("PUT ") })
    }

    // ---------- ricezione ----------

    private fun incoming(bytes: ByteArray, name: String = "relazione.pdf"): IncomingFile {
        fake.ready["f1"] = FakeFiles.Ready("PC-CASA", "Telefono", name, bytes)
        return IncomingFile("f1", "PC-CASA", name, bytes.size.toLong(), null)
    }

    @Test
    fun `ricezione - pezzi in parallelo con Range, impronta giusta, nome vero e done`() {
        val bytes = Random(7).nextBytes(PART * 5 + 77)
        val e = engine()
        assertTrue(e.receive(incoming(bytes)))
        assertFalse("già in arrivo", e.receive(incoming(bytes)))
        val got = next<TransferEvent.Received>()
        assertArrayEquals(bytes, File(got.where).readBytes())
        assertEquals("relazione.pdf", File(got.where).name)
        assertFalse(File(platform.dir, "relazione.pdf.part").exists())
        val ranges = fake.ranges.toSet()
        assertEquals((0 until 6).map { i -> "bytes=${i * PART}-${minOf((i + 1) * PART, bytes.size) - 1}" }.toSet(), ranges)
        assertTrue("i pezzi arrivano in parallelo", fake.maxInFlight.get() > 1)
        assertEquals("POST done", fake.log.last())
        assertFalse(fake.ready.containsKey("f1"))
        assertTrue(platform.saved.isEmpty())
    }

    @Test
    fun `ricezione - pausa e ripresa, si scaricano solo i pezzi mancanti`() {
        platform.width = 1
        fake.holdRange = PART * 2L
        val bytes = Random(8).nextBytes(PART * 4)
        val e = engine()
        e.receive(incoming(bytes))
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        val key = e.views.value.single().key
        e.pause(key)
        waitUntil(what = "in pausa") { e.views.value.single().paused }
        fake.release.countDown()
        assertEquals("0-1", platform.saved.single().parts)
        fake.holdRange = -1
        fake.ranges.clear()
        e.resume(key)
        val got = next<TransferEvent.Received>()
        assertEquals(listOf("bytes=${PART * 2}-${PART * 3 - 1}", "bytes=${PART * 3}-${PART * 4 - 1}"), fake.ranges.toList())
        assertArrayEquals(bytes, File(got.where).readBytes())
    }

    @Test
    fun `impronta sbagliata una volta - si riscarica tutto e va bene`() {
        fake.corruptRounds = 1
        val bytes = Random(9).nextBytes(PART * 3)
        engine().receive(incoming(bytes))
        val note = next<TransferEvent.Note>()
        assertTrue(note.message.contains("rovinato"))
        val got = next<TransferEvent.Received>()
        assertArrayEquals(bytes, File(got.where).readBytes())
        assertEquals(6, fake.ranges.size)
    }

    @Test
    fun `impronta sempre sbagliata - «File arrivato rovinato», niente done e niente file`() {
        fake.wrongSha = true
        val bytes = Random(10).nextBytes(PART * 2)
        engine().receive(incoming(bytes))
        val deadline = System.currentTimeMillis() + 15_000
        var failed: TransferEvent.Failed? = null
        while (failed == null && System.currentTimeMillis() < deadline) failed = events.poll(1, TimeUnit.SECONDS) as? TransferEvent.Failed
        assertTrue(failed!!.message.startsWith("File arrivato rovinato"))
        assertTrue(failed.final)
        assertEquals(4, fake.ranges.size)
        assertFalse(fake.log.contains("POST done"))
        assertTrue(fake.ready.containsKey("f1"))
        assertTrue(platform.dir.listFiles()!!.isEmpty())
    }

    @Test
    fun `ricezione - file arrivato sul server prima della 1-4-0, senza impronta - niente confronto e niente lettura`() {
        fake.noSha = true
        val bytes = Random(13).nextBytes(PART * 4 + 9)
        engine().receive(incoming(bytes))
        val got = next<TransferEvent.Received>()
        assertArrayEquals(bytes, File(got.where).readBytes())
        assertEquals(0, platform.shaReads.get())
        assertEquals(5, fake.ranges.size)
        assertFalse(seen.any { it is TransferEvent.Note })
        assertEquals("POST done", fake.log.last())
    }

    @Test
    fun `ricezione - con l'impronta il file si rilegge una volta per controllarlo`() {
        val bytes = Random(14).nextBytes(PART * 2)
        engine().receive(incoming(bytes))
        next<TransferEvent.Received>()
        assertEquals(1, platform.shaReads.get())
    }

    @Test
    fun `ricezione - file sparito dal server`() {
        engine().receive(IncomingFile("nessuno", "PC-CASA", "x.bin", 10, null))
        val gone = next<TransferEvent.Gone>()
        assertEquals("nessuno", gone.record.serverId)
        assertTrue(platform.dir.listFiles()!!.isEmpty())
    }

    @Test
    fun `server vecchio - 404 su content, si scarica con accept`() {
        fake.old = true
        val bytes = Random(11).nextBytes(PART * 2 + 5)
        engine().receive(incoming(bytes))
        val got = next<TransferEvent.Received>()
        assertArrayEquals(bytes, File(got.where).readBytes())
        assertEquals(listOf("GET content", "POST accept"), fake.log.toList())
    }

    @Test
    fun `ricezione annullata - via il file a metà, sul server resta`() {
        platform.width = 1
        fake.holdRange = PART.toLong()
        val bytes = Random(12).nextBytes(PART * 3)
        val e = engine()
        e.receive(incoming(bytes))
        assertTrue(fake.held.await(10, TimeUnit.SECONDS))
        e.cancel(e.views.value.single().key)
        next<TransferEvent.Cancelled>()
        fake.release.countDown()
        assertTrue(platform.dir.listFiles()!!.isEmpty())
        assertTrue(fake.ready.containsKey("f1"))
        assertFalse(fake.log.contains("POST done"))
    }

    // ---------- le regole ----------

    @Test
    fun `pezzi in poche parole`() {
        assertEquals("", FileParts.encode(emptySet()))
        assertEquals("0-5,7,9-12", FileParts.encode(setOf(0, 1, 2, 3, 4, 5, 7, 9, 10, 11, 12)))
        assertEquals(setOf(0, 1, 2, 3, 4, 5, 7, 9, 10, 11, 12), FileParts.decode("0-5,7,9-12"))
        assertEquals(setOf(3), FileParts.decode("3"))
        assertEquals(emptySet<Int>(), FileParts.decode(""))
    }

    @Test
    fun `pezzi - quanti, dove e quanto lunghi`() {
        assertEquals(0, FileParts.count(0, 8))
        assertEquals(1, FileParts.count(8, 8))
        assertEquals(2, FileParts.count(9, 8))
        assertEquals(8L to 1, FileParts.part(1, 9, 8))
        assertEquals(9L, FileParts.bytesOf(setOf(0, 1), 9, 8))
    }

    @Test
    fun `attese crescenti fino a un minuto`() {
        assertEquals(listOf(1000L, 2000L, 4000L, 8000L, 16000L, 32000L, 60000L, 60000L), (1..8).map { FileParts.backoffMs(it) })
    }

    @Test
    fun `server vecchio o errore vero`() {
        assertTrue(FileParts.oldServer(SyncServerException(404, "error", "x")))
        assertTrue(FileParts.oldServer(SyncServerException(405, "error", "x")))
        assertFalse(FileParts.oldServer(SyncServerException(404, "not_found", "x")))
        assertFalse(FileParts.oldServer(SyncServerException(404, "recipient_not_found", "x")))
        assertFalse(FileParts.oldServer(SyncServerException(404, "upload_not_found", "x")))
        assertTrue(FileParts.retryable(SyncUnreachableException("giù")))
        assertTrue(FileParts.retryable(SyncServerException(503, "error", "x")))
        assertTrue(FileParts.retryable(SyncServerException(422, "part_corrupt", "x")))
        assertFalse(FileParts.retryable(SyncServerException(507, "server_full", "x")))
        assertFalse(FileParts.retryable(SyncServerException(400, "part_size", "x")))
        assertFalse(FileParts.retryable(SyncServerException(400, "part_sha_missing", "x")))
        assertFalse(FileParts.retryable(SyncServerException(409, "upload_closed", "x")))
        assertFalse(FileParts.retryable(SyncServerException(409, "parts_missing", "x")))
        assertFalse(FileParts.retryable(SyncServerException(429, "too_many_files", "x")))
    }

    @Test
    fun `flusso - si saltano i byte già mandati e si torna indietro riaprendo`() {
        val (f, bytes) = file(100)
        var opened = 0
        StreamSource(100, null) { opened++; f.inputStream() }.use { s ->
            assertArrayEquals(bytes.copyOfRange(40, 60), s.read(40, 20))
            assertArrayEquals(bytes.copyOfRange(80, 100), s.read(80, 20))
            assertEquals(1, opened)
            assertArrayEquals(bytes.copyOfRange(0, 10), s.read(0, 10))
            assertEquals(2, opened)
            try {
                s.read(95, 20)
                fail()
            } catch (_: FileChangedException) {
            }
        }
    }

    @Test
    fun `testi dell'elenco`() {
        val v = TransferView("k", true, "foto.jpg", "PC-UFFICIO", "", 10L * 1024 * 1024, 5L * 1024 * 1024, TransferPhase.Running, 1024L * 1024, 5L, null, true)
        assertEquals("«foto.jpg» a PC-UFFICIO", TransferText.title(v))
        assertEquals("50% · 5 MB di 10 MB · 1 MB/s · mancano 5 s", TransferText.line(v))
        assertEquals("In pausa · 50%", TransferText.line(v.copy(phase = TransferPhase.Paused)))
        assertEquals("mancano 2 min", FileParts.leftText(100))
        assertEquals("mancano 1 h 5 min", FileParts.leftText(3900))
        assertEquals("0,5%", FileParts.percentText(5, 1000))
    }

    // ---------- il telefono e il server finti ----------

    internal class TestPlatform(val dir: File) : TransferPlatform {
        @Volatile var width = 4
        @Volatile var stream = false
        @Volatile var saved: List<TransferRecord> = emptyList()
        val shaReads = AtomicInteger()

        override fun me(): String = "Telefono"
        override fun parallel(): Int = width
        override fun load(): List<TransferRecord> = saved
        override fun save(records: List<TransferRecord>) {
            saved = records
        }

        override fun openSource(record: TransferRecord): UploadSource {
            val f = File(record.source)
            if (!f.exists()) throw FileNotFoundException(f.path)
            if (stream) return StreamSource(f.length(), f.lastModified()) { f.inputStream() }
            val raf = RandomAccessFile(f, "r")
            return ChannelSource(raf.channel, f.length(), f.lastModified(), { f.inputStream() }) { raf.close() }
        }

        override fun openTarget(record: TransferRecord): OpenedTarget {
            val old = record.target.takeIf { it.isNotEmpty() }?.let { File(it) }
            val part = if (old != null && old.isFile) old else File(dir, record.name + ".part")
            val raf = RandomAccessFile(part, "rw")
            val inner = ChannelTarget(raf.channel, raf.channel, onFinish = {
                val out = File(dir, record.name)
                raf.close()
                check(part.renameTo(out))
                out.path
            }, onClose = { raf.close() })
            val counted = object : DownloadTarget by inner {
                override fun sha256(size: Long): String {
                    shaReads.incrementAndGet()
                    return inner.sha256(size)
                }
            }
            return OpenedTarget(counted, part.path, fresh = part != old)
        }

        override fun discardTarget(record: TransferRecord) {
            File(record.target).delete()
        }
    }

    /**
     * Il server finto: le rotte dei file di rdpm-sync 1.4.0 (e quelle di prima) con gli stessi codici e le stesse forme
     * del server vero, più i guasti a richiesta. Come lì, un invio completato resta una riga «pronta» con lo stesso id,
     * finché il destinatario non lo ritira.
     */
    internal class FakeFiles : Dispatcher() {
        class Upload(val to: String, val name: String, val size: Long) {
            val parts = ConcurrentHashMap<Int, ByteArray>()
            @Volatile var ready = false
            /** Chi chiude (complete o annulla) passa uno alla volta, come `UploadGuard.CloseAsync`. */
            val closer = Any()
        }

        class Ready(val from: String, val to: String, val name: String, val bytes: ByteArray)

        val uploads = ConcurrentHashMap<String, Upload>()
        val ready = ConcurrentHashMap<String, Ready>()
        val log = CopyOnWriteArrayList<String>()
        val ranges = CopyOnWriteArrayList<String>()
        val inFlight = AtomicInteger()
        val maxInFlight = AtomicInteger()
        private val counter = AtomicInteger()

        @Volatile var old = false
        @Volatile var full: String? = null
        @Volatile var unknownRecipient = false
        @Volatile var wrongSha = false
        /** File arrivato sul server prima della 1.4.0: niente `X-File-Sha256`. */
        @Volatile var noSha = false
        @Volatile var corruptRounds = 0
        @Volatile var holdPart = -1
        @Volatile var holdRange = -1L
        /** complete si ferma (il controllo dell'impronta di un file grande) finché la prova non lo lascia andare. */
        @Volatile var holdComplete = false
        /** Quante volte complete finisce il lavoro ma chiude la connessione senza rispondere. */
        @Volatile var dropComplete = 0
        /** complete finisce, il destinatario ritira subito il file e la risposta si perde. */
        @Volatile var collectOnComplete = false
        /** A questo pezzo l'invio risulta già completato (da un complete di prima) con il file [truth]. */
        @Volatile var closeAtPart = -1
        @Volatile var truth: ByteArray? = null
        /** Pezzi che il server «perde» una volta: alla fine mancano. */
        val loseParts: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val failOnce: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val corruptOnce: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)

        /** Il token che il server accetta adesso. */
        @Volatile var token = "tok"
        /** Appena comincia l'invio la sessione scade: da lì vale solo il token di un nuovo accesso. */
        @Volatile var expireAfterStart = false
        /** Il server rifiuta la password salvata (cambiata dal web, per esempio). */
        @Volatile var refuseLogin = false
        /** Quante volte il rifiuto di un file trova il server giù (503). */
        val rejectDown = AtomicInteger()
        /** Le risposte 401 partono solo quando ne sono pronte tante quante il conto: i pezzi le ricevono insieme. */
        @Volatile var unauthorizedTogether: CountDownLatch? = null
        val unauthorized = AtomicInteger()
        val logins = AtomicInteger()

        private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)
        private fun err(code: Int, error: String, message: String = error) = json(code, """{"error":"$error","message":"$message"}""")
        private fun uploadNotFound() = err(404, "upload_not_found", "Nessun caricamento con questo identificativo da questo PC.")
        private fun uploadClosed() = err(409, "upload_closed", "Il caricamento è già finito: il file è pronto per il destinatario.")
        private fun view(id: String, up: Upload) =
            """{"id":"$id","from":"Telefono","to":"${up.to}","name":"${up.name}","size":${up.size},"createdUtc":"2026-12-14T10:00:00+00:00"}"""

        private fun busy(block: () -> MockResponse): MockResponse {
            val now = inFlight.incrementAndGet()
            maxInFlight.updateAndGet { maxOf(it, now) }
            try {
                Thread.sleep(40)
                return block()
            } finally {
                inFlight.decrementAndGet()
            }
        }

        private fun assemble(up: Upload): ByteArray {
            val all = Buffer()
            for (i in 0 until FileParts.count(up.size, PART.toLong())) all.write(up.parts[i]!!)
            return all.readByteArray()
        }

        override fun dispatch(request: RecordedRequest): MockResponse {
            if (request.requestUrl!!.encodedPath == "/v1/login") {
                logins.incrementAndGet()
                Thread.sleep(150)
                return if (refuseLogin) err(401, "invalid_credentials", "Utente o password sbagliati.") else json(200, """{"token":"$token"}""")
            }
            if (request.getHeader("Authorization") != "Bearer $token") {
                unauthorized.incrementAndGet()
                unauthorizedTogether?.let {
                    it.countDown()
                    it.await(5, TimeUnit.SECONDS)
                }
                return err(401, "unauthorized")
            }
            if (request.getHeader("X-Device-Name") != "Telefono") return err(400, "device_unknown")
            val url = request.requestUrl!!
            val seg = url.pathSegments
            val method = request.method!!
            if (seg.size < 3 || seg[0] != "v1" || seg[1] != "vpn" || seg[2] != "files") return MockResponse().setResponseCode(404)
            val rest = seg.drop(3)
            return when {
                method == "POST" && rest == listOf("uploads") -> {
                    log += "POST uploads"
                    when {
                        old -> MockResponse().setResponseCode(404)
                        full != null -> err(507, "server_full", full!!)
                        unknownRecipient -> err(404, "recipient_not_found", "Il PC destinatario non è nel tuo account.")
                        else -> {
                            val o = Json.parseToJsonElement(request.body.readUtf8()) as JsonObject
                            val size = o["size"]!!.jsonPrimitive.long
                            val id = "u" + counter.incrementAndGet()
                            uploads[id] = Upload(o["to"]!!.jsonPrimitive.content, o["name"]!!.jsonPrimitive.content, size)
                            if (expireAfterStart) token = "nuovo"
                            json(201, """{"id":"$id","partSize":$PART,"parts":${FileParts.count(size, PART.toLong())}}""")
                        }
                    }
                }
                method == "GET" && rest == listOf("uploads") -> {
                    log += "GET uploads"
                    val list = uploads.entries.filter { !it.value.ready }.joinToString(",") { (id, up) ->
                        """{"id":"$id","to":"${up.to}","name":"${up.name}","size":${up.size},"partSize":$PART,"state":"uploading","received":[${up.parts.keys.sorted().joinToString(",")}]}"""
                    }
                    json(200, """{"uploads":[$list]}""")
                }
                method == "PUT" && rest.size == 4 && rest[0] == "uploads" && rest[2] == "parts" -> {
                    val id = rest[1]
                    val n = rest[3].toInt()
                    log += "PUT $n"
                    val up = uploads[id] ?: return uploadNotFound()
                    val bytes = request.body.readByteArray()
                    if (up.ready) return uploadClosed()
                    if (n == closeAtPart) {
                        // Un complete di prima (la cui risposta si è persa) ha già chiuso l'invio.
                        up.ready = true
                        ready[id] = Ready("Telefono", up.to, up.name, truth!!)
                        return uploadClosed()
                    }
                    val sha = request.getHeader("X-Part-Sha256") ?: return err(400, "part_sha_missing")
                    busy {
                        val (_, length) = FileParts.part(n, up.size, PART.toLong())
                        when {
                            n == holdPart -> {
                                held.countDown()
                                release.await(10, TimeUnit.SECONDS)
                                MockResponse().setResponseCode(503)
                            }
                            failOnce.remove(n) -> MockResponse().setResponseCode(503)
                            bytes.size != length -> err(400, "part_size")
                            corruptOnce.remove(n) -> err(422, "part_corrupt")
                            FileParts.sha256(bytes) != sha -> err(422, "part_corrupt")
                            else -> {
                                if (!loseParts.remove(n)) up.parts[n] = bytes
                                MockResponse().setResponseCode(204)
                            }
                        }
                    }
                }
                method == "GET" && rest.size == 2 && rest[0] == "uploads" -> {
                    log += "GET status"
                    val up = uploads[rest[1]] ?: return uploadNotFound()
                    // Per un invio già pronto il server dice che ha tutti i pezzi.
                    val received = if (up.ready) (0 until FileParts.count(up.size, PART.toLong())).toList() else up.parts.keys.sorted()
                    val state = if (up.ready) "ready" else "uploading"
                    json(
                        200,
                        """{"id":"${rest[1]}","to":"${up.to}","name":"${up.name}","size":${up.size},"partSize":$PART,""" +
                            """"parts":${FileParts.count(up.size, PART.toLong())},"state":"$state","createdUtc":"2026-12-14T10:00:00+00:00",""" +
                            """"received":[${received.joinToString(",")}]}""",
                    )
                }
                method == "POST" && rest.size == 3 && rest[0] == "uploads" && rest[2] == "complete" -> {
                    val id = rest[1]
                    log += "POST complete"
                    val up = uploads[id] ?: return uploadNotFound()
                    synchronized(up.closer) {
                        if (holdComplete) {
                            held.countDown()
                            release.await(10, TimeUnit.SECONDS)
                        }
                        if (uploads[id] !== up) return uploadNotFound()
                        if (up.ready) return json(201, view(id, up)) // già completato: stessa risposta
                        val missing = (0 until FileParts.count(up.size, PART.toLong())).filter { !up.parts.containsKey(it) }
                        if (missing.isNotEmpty()) {
                            return json(
                                409,
                                """{"error":"parts_missing","message":"Mancano ${missing.size} pezzi: mandali e riprova.","missing":[${missing.joinToString(",")}]}""",
                            )
                        }
                        ready[id] = Ready("Telefono", up.to, up.name, assemble(up))
                        up.ready = true
                        if (collectOnComplete) {
                            // Il destinatario ritira il file (done) prima che chi invia richiami complete.
                            ready.remove(id)
                            uploads.remove(id)
                            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        }
                        if (dropComplete > 0) {
                            dropComplete--
                            return MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
                        }
                        return json(201, view(id, up))
                    }
                }
                method == "DELETE" && rest.size == 2 && rest[0] == "uploads" -> {
                    val id = rest[1]
                    log += "DELETE $id"
                    val up = uploads[id] ?: return uploadNotFound()
                    synchronized(up.closer) {
                        if (uploads[id] !== up) return uploadNotFound()
                        if (up.ready) return err(409, "upload_closed", "Il file è già pronto per il destinatario: ora lo può solo rifiutare lui.")
                        uploads.remove(id)
                        return MockResponse().setResponseCode(204)
                    }
                }
                method == "GET" && rest.isEmpty() -> {
                    // L'elenco dei file in arrivo per questo telefono, come `GET /v1/vpn/files`.
                    log += "GET files"
                    val list = ready.entries.filter { it.value.to == "Telefono" }.joinToString(",") { (id, f) ->
                        """{"id":"$id","from":"${f.from}","name":"${f.name}","size":${f.bytes.size},"createdUtc":"2026-12-14T10:00:00+00:00"}"""
                    }
                    json(200, """{"files":[$list]}""")
                }
                method == "POST" && rest.size == 2 && rest[1] == "reject" -> {
                    if (rejectDown.getAndDecrement() > 0) return MockResponse().setResponseCode(503)
                    log += "POST reject"
                    ready.remove(rest[0]) ?: return err(404, "not_found")
                    MockResponse().setResponseCode(204)
                }
                method == "POST" && rest.isEmpty() -> {
                    log += "POST files"
                    val bytes = request.body.readByteArray()
                    ready["l1"] = Ready("Telefono", url.queryParameter("to")!!, url.queryParameter("name")!!, bytes)
                    json(201, """{"id":"l1"}""")
                }
                method == "GET" && rest.size == 2 && rest[1] == "content" -> {
                    if (old) {
                        log += "GET content"
                        return MockResponse().setResponseCode(404)
                    }
                    val f = ready[rest[0]] ?: return err(404, "not_found")
                    val range = request.getHeader("Range")
                    if (range != null) ranges += range
                    busy {
                        val (a, b) = range?.removePrefix("bytes=")?.split('-')?.let { it[0].toLong() to it[1].toLong() } ?: (0L to f.bytes.size - 1L)
                        if (a == holdRange) {
                            held.countDown()
                            release.await(10, TimeUnit.SECONDS)
                            return@busy MockResponse().setResponseCode(503)
                        }
                        val slice = if (f.bytes.isEmpty()) ByteArray(0) else f.bytes.copyOfRange(a.toInt(), b.toInt() + 1)
                        if (a == 0L && corruptRounds > 0 && slice.isNotEmpty()) {
                            corruptRounds--
                            slice[0] = (slice[0] + 1).toByte()
                        }
                        val r = MockResponse().setResponseCode(if (range != null) 206 else 200)
                            .setHeader("X-File-Name", f.name)
                            .setBody(Buffer().write(slice))
                        // Content-Range solo con 206, come ASP.NET; l'impronta manca nei file di prima della 1.4.0.
                        if (range != null) r.setHeader("Content-Range", "bytes $a-$b/${f.bytes.size}")
                        if (!noSha) r.setHeader("X-File-Sha256", if (wrongSha) "0".repeat(64) else FileParts.sha256(f.bytes))
                        r
                    }
                }
                method == "POST" && rest.size == 2 && rest[1] == "done" -> {
                    log += "POST done"
                    ready.remove(rest[0]) ?: return err(404, "not_found")
                    uploads.remove(rest[0])
                    MockResponse().setResponseCode(204)
                }
                method == "POST" && rest.size == 2 && rest[1] == "accept" -> {
                    log += "POST accept"
                    val f = ready.remove(rest[0]) ?: return err(404, "not_found")
                    uploads.remove(rest[0])
                    MockResponse().setResponseCode(200).setBody(Buffer().write(f.bytes))
                }
                else -> MockResponse().setResponseCode(404)
            }
        }
    }

    internal companion object {
        const val PART = 1024
    }
}
