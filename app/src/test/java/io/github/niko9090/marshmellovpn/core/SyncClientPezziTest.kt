package io.github.niko9090.marshmellovpn.core

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Le rotte dei file a pezzi (rdpm-sync 1.4.0) come le chiama l'app: percorsi, intestazioni e corpi. */
class SyncClientPezziTest {
    private lateinit var server: MockWebServer
    private lateinit var client: SyncClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = SyncClient(server.url("/").toString())
        SyncClient.cleartextRoute = { CleartextRoute.Tunnel }
    }

    @After
    fun tearDown() {
        server.shutdown()
        SyncClient.cleartextRoute = { CleartextRoute.Blocked }
    }

    private fun json(code: Int, body: String) = MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json").setBody(body)

    @Test
    fun `inizio dell'invio - corpo, intestazioni e risposta`() {
        server.enqueue(json(201, """{"id":"abc","partSize":8388608,"parts":3}"""))
        val start = client.startUpload("tok", "Telefono", "PC-UFFICIO", "foto.jpg", 20_000_000)
        assertEquals(UploadStart("abc", 8388608, 3), start)
        val r = server.takeRequest()
        assertEquals("POST", r.method)
        assertEquals("/v1/vpn/files/uploads", r.path)
        assertEquals("Bearer tok", r.getHeader("Authorization"))
        assertEquals("Telefono", r.getHeader("X-Device-Name"))
        assertEquals("""{"to":"PC-UFFICIO","name":"foto.jpg","size":20000000}""", r.body.readUtf8())
    }

    @Test
    fun `un pezzo - PUT con l'impronta`() {
        server.enqueue(MockResponse().setResponseCode(204))
        val bytes = "ciao a tutti".toByteArray()
        client.putPart("tok", "Telefono", "abc", 2, BytesBody(bytes), FileParts.sha256(bytes))
        val r = server.takeRequest()
        assertEquals("PUT", r.method)
        assertEquals("/v1/vpn/files/uploads/abc/parts/2", r.path)
        assertEquals(FileParts.sha256(bytes), r.getHeader("X-Part-Sha256"))
        assertArrayEquals(bytes, r.body.readByteArray())
    }

    @Test
    fun `stato, fine e annulla dell'invio - le risposte come le dà il server 1-4-0`() {
        server.enqueue(
            json(
                200,
                """{"id":"abc","to":"PC-UFFICIO","name":"foto.jpg","size":20,"partSize":8,"parts":3,"state":"uploading",""" +
                    """"createdUtc":"2026-12-14T10:00:00+00:00","received":[0,2]}""",
            ),
        )
        server.enqueue(json(201, """{"id":"abc","from":"Telefono","to":"PC-UFFICIO","name":"foto.jpg","size":20,"createdUtc":"2026-12-14T10:00:00+00:00"}"""))
        server.enqueue(MockResponse().setResponseCode(204))
        server.enqueue(
            json(
                200,
                """{"uploads":[{"id":"abc","to":"PC-UFFICIO","name":"foto.jpg","size":20,"partSize":8,"parts":3,""" +
                    """"state":"uploading","createdUtc":"2026-12-14T10:00:00+00:00","received":[]}]}""",
            ),
        )
        assertEquals(UploadStatus("abc", "PC-UFFICIO", "foto.jpg", 20, 8, setOf(0, 2)), client.uploadStatus("tok", "Telefono", "abc"))
        client.completeUpload("tok", "Telefono", "abc")
        client.cancelUpload("tok", "Telefono", "abc")
        assertEquals(listOf("abc"), client.listUploads("tok", "Telefono").map { it.id })
        assertEquals("GET /v1/vpn/files/uploads/abc", server.takeRequest().let { "${it.method} ${it.path}" })
        assertEquals("POST /v1/vpn/files/uploads/abc/complete", server.takeRequest().let { "${it.method} ${it.path}" })
        assertEquals("DELETE /v1/vpn/files/uploads/abc", server.takeRequest().let { "${it.method} ${it.path}" })
        assertEquals("GET /v1/vpn/files/uploads", server.takeRequest().let { "${it.method} ${it.path}" })
    }

    @Test
    fun `scaricamento con Range - intestazioni e inizio del pezzo`() {
        server.enqueue(
            MockResponse().setResponseCode(206).setHeader("Content-Range", "bytes 100-104/1000")
                .setHeader("X-File-Sha256", "ABCDEF").setBody(Buffer().write("12345".toByteArray())),
        )
        var info: ContentInfo? = null
        var body = ""
        client.content("tok", "Telefono", "f1", 100L..104L) { i, input ->
            info = i
            body = input.readBytes().toString(Charsets.UTF_8)
        }
        assertEquals(ContentInfo("abcdef", 100), info)
        assertEquals("12345", body)
        val r = server.takeRequest()
        assertEquals("GET /v1/vpn/files/f1/content", "${r.method} ${r.path}")
        assertEquals("bytes=100-104", r.getHeader("Range"))
        assertEquals("Telefono", r.getHeader("X-Device-Name"))
    }

    @Test
    fun `conferma di chi riceve`() {
        server.enqueue(MockResponse().setResponseCode(204))
        client.fileDone("tok", "Telefono", "f1")
        assertEquals("POST /v1/vpn/files/f1/done", server.takeRequest().let { "${it.method} ${it.path}" })
    }

    @Test
    fun `server vecchio - 404 senza codice, 404 vero con il suo codice, 507 con il messaggio`() {
        server.enqueue(MockResponse().setResponseCode(404))
        server.enqueue(json(404, """{"error":"not_found","message":"Nessun file in arrivo con questo identificativo."}"""))
        server.enqueue(json(507, """{"error":"server_full","message":"Sul server ci sono 12,3 GB liberi: il file ne occupa 20,0"}"""))
        try {
            client.startUpload("tok", "Telefono", "PC", "x", 1)
            fail()
        } catch (e: SyncServerException) {
            assertTrue(FileParts.oldServer(e))
        }
        try {
            client.content("tok", "Telefono", "f1", null) { _, _ -> }
            fail()
        } catch (e: SyncServerException) {
            assertEquals("not_found", e.code)
            assertTrue(!FileParts.oldServer(e))
        }
        try {
            client.startUpload("tok", "Telefono", "PC", "x", 1)
            fail()
        } catch (e: SyncServerException) {
            assertEquals(507, e.status)
            assertEquals("server_full", e.code)
            assertEquals("Sul server ci sono 12,3 GB liberi: il file ne occupa 20,0", FileModel.sendError(e))
            assertTrue(!FileParts.retryable(e))
        }
    }

    @Test
    fun `errori del server 1-4-0 - con il loro codice, nessuno da riprovare da soli`() {
        server.enqueue(json(409, """{"error":"parts_missing","message":"Mancano 2 pezzi: mandali e riprova.","missing":[1,3]}"""))
        server.enqueue(json(409, """{"error":"upload_closed","message":"Il file è già pronto per il destinatario: ora lo può solo rifiutare lui."}"""))
        server.enqueue(json(404, """{"error":"upload_not_found","message":"Nessun caricamento con questo identificativo da questo PC."}"""))
        server.enqueue(json(400, """{"error":"part_sha_missing","message":"Serve l'intestazione X-Part-Sha256."}"""))
        val errors = listOf<() -> Unit>(
            { client.completeUpload("tok", "Telefono", "abc") },
            { client.cancelUpload("tok", "Telefono", "abc") },
            { client.uploadStatus("tok", "Telefono", "abc") },
            { client.putPart("tok", "Telefono", "abc", 0, BytesBody(ByteArray(1)), "") },
        ).map { call ->
            try {
                call()
                fail()
                throw IllegalStateException()
            } catch (e: SyncServerException) {
                e
            }
        }
        assertEquals(listOf(409 to "parts_missing", 409 to "upload_closed", 404 to "upload_not_found", 400 to "part_sha_missing"), errors.map { it.status to it.code })
        errors.forEach { assertTrue(it.code, !FileParts.retryable(it) && !FileParts.oldServer(it)) }
    }

    @Test
    fun `fine e annullamento dell'invio - tempo lungo, perché il server legge tutto il file`() {
        assertEquals(0, client.finishing.callTimeoutMillis)
        assertTrue(client.finishing.readTimeoutMillis >= 30 * 60 * 1000)
        assertTrue(SyncClient.FINISH_WAIT_MINUTES >= 30)
        // La risposta arriva dopo più dei 20 secondi delle chiamate brevi: qui basta che non ci sia un limite più corto.
        server.enqueue(json(201, """{"id":"abc"}""").setHeadersDelay(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        client.completeUpload("tok", "Telefono", "abc")
        assertEquals("POST /v1/vpn/files/uploads/abc/complete", server.takeRequest().let { "${it.method} ${it.path}" })
    }

    @Test
    fun `scaricamento di un file arrivato prima della 1-4-0 - niente impronta, niente Range nella risposta`() {
        server.enqueue(MockResponse().setResponseCode(200).setHeader("X-File-Name", "a.bin").setBody(Buffer().write("12345".toByteArray())))
        var info: ContentInfo? = null
        client.content("tok", "Telefono", "f1", null) { i, input ->
            info = i
            input.readBytes()
        }
        assertEquals(ContentInfo("", 0), info)
        assertEquals(null, server.takeRequest().getHeader("Range"))
    }

    @Test
    fun `Content-Range - il primo byte`() {
        assertEquals(100L, contentStart("bytes 100-199/1000"))
        assertEquals(0L, contentStart(null))
        assertEquals(0L, contentStart("qualcosa"))
    }

    @Test
    fun `una chiamata interrotta non aspetta la fine`() {
        server.enqueue(MockResponse().setResponseCode(204).setHeadersDelay(5, java.util.concurrent.TimeUnit.SECONDS))
        val abort = Abort()
        val t = Thread {
            Thread.sleep(200)
            abort.abort()
        }
        t.start()
        val started = System.currentTimeMillis()
        try {
            client.completeUpload("tok", "Telefono", "abc", abort)
            fail()
        } catch (e: SyncUnreachableException) {
            assertTrue(System.currentTimeMillis() - started < 3000)
        }
        t.join()
    }
}
