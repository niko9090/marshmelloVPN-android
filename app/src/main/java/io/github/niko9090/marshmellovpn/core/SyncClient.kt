package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * Le chiamate HTTP del contratto rdpm-sync che servono all'app (stessi percorsi, JSON e intestazioni del client Windows).
 * Bloccanti: si chiamano fuori dal thread principale. Nessuna logica di accesso qui (vedi [AccountSession]).
 */
class SyncClient(baseUrl: String, http: OkHttpClient = defaultHttp(), quickSeconds: Long = 20) {
    val baseUrl: String = ServerUrl.normalize(baseUrl)
    private val base: HttpUrl = this.baseUrl.toHttpUrl()

    /** Da dove passerebbe adesso una richiesta a questo server: [CleartextRoute.Tunnel] anche per ogni «https://». */
    fun route(): CleartextRoute = if (base.isHttps) CleartextRoute.Tunnel else cleartextRoute(base.host)
    private val quick: OkHttpClient = http.newBuilder().callTimeout(quickSeconds, TimeUnit.SECONDS).build()
    /**
     * Per i file: nessun limite alla durata della chiamata (un file grande su una rete lenta può volerci ore), ma una
     * connessione ferma per 2 minuti si chiude.
     */
    private val transfer: OkHttpClient = http.newBuilder()
        .readTimeout(2, TimeUnit.MINUTES).writeTimeout(2, TimeUnit.MINUTES).build()
    /**
     * Per la fine di un invio a pezzi e per il suo annullamento. Alla fine il server legge tutto il file per calcolarne
     * l'impronta: per un file da decine di GB servono minuti, e un annullamento che arriva intanto aspetta. Nessun limite
     * alla durata della chiamata; una risposta che non arriva in [FINISH_WAIT_MINUTES] minuti si lascia e si richiede.
     */
    internal val finishing: OkHttpClient = http.newBuilder()
        .callTimeout(0, TimeUnit.SECONDS).readTimeout(FINISH_WAIT_MINUTES, TimeUnit.MINUTES).build()

    companion object {
        const val DEVICE_HEADER = "X-Device-Name"
        const val FILE_NAME_HEADER = "X-File-Name"
        const val PART_SHA_HEADER = "X-Part-Sha256"
        const val FILE_SHA_HEADER = "X-File-Sha256"

        /** Quanto si aspetta la risposta di `complete` (e di un annullamento) prima di richiederla: almeno 30 minuti. */
        const val FINISH_WAIT_MINUTES = 30L
        private val JSON_TYPE: MediaType = "application/json; charset=utf-8".toMediaType()
        private val OCTET: MediaType = "application/octet-stream".toMediaType()
        private val json = Json { ignoreUnknownKeys = true }

        /** User-Agent di ogni chiamata (niente dati dell'utente). */
        var userAgent: String = "marshmelloVPN-Android"

        /**
         * Da dove passerebbe adesso una richiesta «http://» verso questo host (vedi [CleartextPolicy]). Di base da
         * nessuna parte: l'app lo collega allo stato del tunnel e alle reti del telefono.
         */
        @Volatile
        var cleartextRoute: (host: String) -> CleartextRoute = { CleartextRoute.Blocked }

        /**
         * L'indirizzo interno del server (per esempio `http://10.66.0.1:8787`) si può usare adesso? Un «http://» solo con
         * la VPN accesa e l'indirizzo dentro le reti del tunnel.
         */
        fun insideUsable(url: String): Boolean {
            val u = runCatching { ServerUrl.normalize(url).toHttpUrl() }.getOrNull() ?: return false
            return u.isHttps || cleartextRoute(u.host) == CleartextRoute.Tunnel
        }

        /**
         * Per l'indirizzo interno del server, dentro il tunnel ([PcList]): attese brevi, perché un tunnel che non porta
         * da nessuna parte non deve fermare il giro (file e testi in arrivo aspettano dietro).
         */
        fun insideHttp(): OkHttpClient = defaultHttp().newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .writeTimeout(6, TimeUnit.SECONDS)
            .build()

        /** Quanto dura al massimo una chiamata all'indirizzo interno ([insideHttp]). */
        const val INSIDE_CALL_SECONDS = 8L

        fun defaultHttp(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            // Nessun reindirizzamento: il server non ne usa, e un 307 manderebbe altrove anche il segreto di accesso.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        /**
         * Come [defaultHttp], ma i socket si aprono con [socketFactory] e i nomi si cercano con [dns]: per esempio quelli
         * della rete vera (Wi-Fi, dati mobili o cavo), fuori dal tunnel. Nessuna connessione tenuta da parte: la rete può
         * cambiare fra una chiamata e l'altra.
         */
        fun boundHttp(socketFactory: SocketFactory, dns: Dns): OkHttpClient = defaultHttp().newBuilder()
            .socketFactory(socketFactory)
            .dns(dns)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .build()
    }

    // ---------- account ----------

    /** Registra un account dall'app; il codice solo se il server lo chiede. */
    fun register(username: String, authSecret: String, registrationCode: String?) {
        val body = buildJsonObject {
            put("username", username)
            put("password", authSecret)
            if (!registrationCode.isNullOrBlank()) put("registrationCode", registrationCode.trim())
        }
        send(quick, post("v1/register", body)).close()
    }

    /** Accesso: restituisce il token. */
    fun login(username: String, authSecret: String, deviceName: String): String {
        val body = buildJsonObject {
            put("username", username)
            put("password", authSecret)
            put("deviceName", deviceName)
        }
        send(quick, post("v1/login", body)).use { r ->
            val obj = parseObject(r)
            return (obj["token"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }
                ?: throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
        }
    }

    /** Uscita: revoca il token (un 401 va bene, è già scaduto). */
    fun logout(token: String) {
        try {
            send(quick, request("v1/logout", token).post(ByteArray(0).toRequestBody(null)).build()).close()
        } catch (e: SyncServerException) {
            if (e.status != 401) throw e
        }
    }

    // ---------- dispositivi VPN ----------

    /**
     * Chiede la VPN per questo telefono: manda nome e chiave PUBBLICA; stesso telefono = stessa risposta.
     * [address] (facoltativo, senza «/32»): l'indirizzo che il telefono aveva. Il server (rdpm-sync 1.4.0) lo usa solo se
     * crea una riga nuova e l'indirizzo è libero; un server più vecchio lo ignora.
     */
    fun requestVpnDevice(token: String, name: String, publicKey: String, address: String? = null): VpnGrant {
        val wanted = address?.let { DashboardModel.stripMask(it) }?.takeIf { it.isNotEmpty() }
        val body = buildJsonObject {
            put("name", name)
            put("publicKey", publicKey)
            if (wanted != null) put("address", wanted)
        }
        send(quick, request("v1/vpn/devices", token).post(body.toString().toRequestBody(JSON_TYPE)).build()).use { r ->
            return try {
                VpnGrant.parse(parseObject(r))
            } catch (e: IllegalArgumentException) {
                throw SyncServerException(r.code, "invalid_response", e.message ?: SyncErrorText.INVALID_RESPONSE)
            }
        }
    }

    /** I dispositivi del proprio account (`GET /v1/vpn/devices`): nome, indirizzo e chiave pubblica. */
    fun listDevices(token: String): List<VpnDevice> {
        send(quick, request("v1/vpn/devices", token).get().build()).use { r ->
            val arr = parse(r) as? JsonArray ?: throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
            return arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val n = o.str("name") ?: return@mapNotNull null
                VpnDevice(n, o.str("address") ?: "", o.str("publicKey") ?: "")
            }
        }
    }

    /** Toglie dalla rete un dispositivo del proprio account (`DELETE /v1/vpn/devices/{nome}`). */
    fun deleteDevice(token: String, name: String) {
        val url = base.newBuilder().addPathSegments("v1/vpn/devices").addPathSegment(name).build()
        send(quick, authorized(url, token).delete().build()).close()
    }

    /** Rinomina un dispositivo del proprio account; restituisce il nome dato dal server. */
    fun renameDevice(token: String, name: String, newName: String): String {
        val url = base.newBuilder().addPathSegments("v1/vpn/devices").addPathSegment(name).addPathSegment("rename").build()
        val body = buildJsonObject { put("name", newName) }
        send(quick, authorized(url, token).post(body.toString().toRequestBody(JSON_TYPE)).build()).use { r ->
            return runCatching { parseObject(r).str("name") }.getOrNull() ?: newName
        }
    }

    /** Tutti i PC della VPN (`GET /v1/vpn/overview`). */
    fun overview(token: String): List<DashboardDevice> = overviewWithLan(token).devices

    /**
     * Tutti i PC della VPN e, in più, l'indirizzo che il server ha adesso nella sua rete (`lanEndpoint` della stessa
     * risposta, vedi [ServerLan]; vuoto con un server che non lo pubblica) e `vpnRequired` (rdpm-sync 1.6.0: vero quando
     * la richiesta non arriva dalla VPN, e allora l'elenco è vuoto; null con un server vecchio). L'elenco vale solo
     * dall'indirizzo interno ([PcList]).
     */
    fun overviewWithLan(token: String): VpnOverview {
        send(quick, request("v1/vpn/overview", token).get().build()).use { r ->
            try {
                val root = parseObject(r)
                val devices = root["devices"] as? JsonArray ?: throw IllegalArgumentException()
                val list = devices.map { el ->
                    val d = el as JsonObject
                    DashboardDevice(
                        name = d.str("name") ?: throw IllegalArgumentException(),
                        address = d.str("address") ?: throw IllegalArgumentException(),
                        connected = (d["connected"] as? JsonPrimitive)?.let { !it.isString && it.content == "true" } ?: false,
                        lastContact = d.str("lastContact")?.let { parseInstant(it) },
                        deviceId = d.str("deviceId")?.takeIf { it.isNotEmpty() },
                        owner = d.str("owner")?.takeIf { it.isNotEmpty() },
                    )
                }
                val vpnRequired = (root["vpnRequired"] as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toBooleanStrictOrNull()
                return VpnOverview(list, ServerLan.normalize(root.str("lanEndpoint")), vpnRequired)
            } catch (e: SyncServerException) {
                throw e
            } catch (e: Exception) {
                throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
            }
        }
    }

    // ---------- file e testi ----------

    /**
     * Invia un file al PC [to] (un altro dispositivo dell'account) in un'unica richiesta: la rotta di prima di rdpm-sync
     * 1.4.0, per i server vecchi. [device] è il nome di questo telefono nella VPN.
     */
    fun sendFile(token: String, device: String, to: String, fileName: String, body: RequestBody, abort: Abort? = null) {
        val url = base.newBuilder().addPathSegments("v1/vpn/files")
            .addQueryParameter("to", to).addQueryParameter("name", fileName).build()
        send(transfer, authorized(url, token).header(DEVICE_HEADER, device).post(body).build(), abort).close()
    }

    // ---------- file a pezzi (rdpm-sync 1.4.0) ----------

    private fun uploads(): HttpUrl.Builder = base.newBuilder().addPathSegments("v1/vpn/files/uploads")

    /**
     * Comincia un invio a pezzi (`POST /v1/vpn/files/uploads`). Un server vecchio risponde 404 o 405 (vedi
     * [FileParts.oldServer]); senza spazio sul server 507 `server_full`.
     */
    fun startUpload(token: String, device: String, to: String, fileName: String, size: Long, abort: Abort? = null): UploadStart {
        val body = buildJsonObject {
            put("to", to)
            put("name", fileName)
            put("size", size)
        }
        val req = authorized(uploads().build(), token).header(DEVICE_HEADER, device).post(body.toString().toRequestBody(JSON_TYPE)).build()
        send(quick, req, abort).use { r ->
            try {
                val o = parseObject(r)
                val id = o.str("id") ?: throw IllegalArgumentException()
                val partSize = (o["partSize"] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 } ?: throw IllegalArgumentException()
                val parts = (o["parts"] as? JsonPrimitive)?.longOrNull?.toInt() ?: FileParts.count(size, partSize)
                return UploadStart(id, partSize, parts)
            } catch (e: SyncServerException) {
                throw e
            } catch (e: Exception) {
                throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
            }
        }
    }

    /**
     * Manda il pezzo [index] con la sua impronta SHA-256 (`PUT …/uploads/{id}/parts/{n}`, risposta 204). Errori: 422
     * `part_corrupt` (si rimanda); 400 `part_size`, `part_sha_missing` o `invalid_part`; 404 `upload_not_found`; 409
     * `upload_closed` se il caricamento si sta chiudendo o è già finito.
     */
    fun putPart(token: String, device: String, id: String, index: Int, body: RequestBody, sha256: String, abort: Abort? = null) {
        val url = uploads().addPathSegment(id).addPathSegment("parts").addPathSegment(index.toString()).build()
        val req = authorized(url, token).header(DEVICE_HEADER, device).header(PART_SHA_HEADER, sha256).put(body).build()
        send(transfer, req, abort).close()
    }

    /**
     * Cosa ha già il server di un invio (`GET …/uploads/{id}`): per riprendere solo i pezzi mancanti. Per un invio già
     * pronto il server dice che ha tutti i pezzi. Un invio che non c'è più (o di un altro dispositivo): 404
     * `upload_not_found`.
     */
    fun uploadStatus(token: String, device: String, id: String, abort: Abort? = null): UploadStatus {
        val req = authorized(uploads().addPathSegment(id).build(), token).header(DEVICE_HEADER, device).get().build()
        send(quick, req, abort).use { r -> return parseStatus(r) }
    }

    /** Gli invii di questo telefono che il server ha ancora (`GET /v1/vpn/files/uploads`, risposta `{"uploads":[…]}`). */
    fun listUploads(token: String, device: String): List<UploadStatus> {
        val req = authorized(uploads().build(), token).header(DEVICE_HEADER, device).get().build()
        send(quick, req).use { r ->
            try {
                val arr = parseObject(r)["uploads"] as? JsonArray ?: throw IllegalArgumentException()
                return arr.map { statusOf(it as JsonObject) }
            } catch (e: SyncServerException) {
                throw e
            } catch (e: Exception) {
                throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
            }
        }
    }

    /**
     * Tutti i pezzi ci sono: il file diventa visibile al destinatario (`POST …/uploads/{id}/complete`, risposta 201). Il
     * server calcola prima l'impronta di tutto il file, quindi la chiamata può durare minuti (vedi [finishing]). Se la
     * risposta si perde si richiama: un `complete` ripetuto aspetta il primo e risponde di nuovo 201, anche su un file già
     * pronto. Mancano pezzi: 409 `parts_missing`; l'invio non c'è più: 404 `upload_not_found`.
     */
    fun completeUpload(token: String, device: String, id: String, abort: Abort? = null) {
        val url = uploads().addPathSegment(id).addPathSegment("complete").build()
        send(finishing, authorized(url, token).header(DEVICE_HEADER, device).post(ByteArray(0).toRequestBody(null)).build(), abort).close()
    }

    /**
     * Annulla un invio a pezzi: il server cancella quello che ha (`DELETE …/uploads/{id}`, risposta 204). Se il file è già
     * pronto per il destinatario risponde 409 `upload_closed`: ormai lo può solo rifiutare chi lo riceve. Durante il
     * controllo finale di `complete` aspetta che finisca: per questo ha lo stesso tempo lungo.
     */
    fun cancelUpload(token: String, device: String, id: String) {
        send(finishing, authorized(uploads().addPathSegment(id).build(), token).header(DEVICE_HEADER, device).delete().build()).close()
    }

    /**
     * Scarica il file pronto [id], tutto o solo i byte [range] (`GET /v1/vpn/files/{id}/content` con `Range`). Non
     * cancella niente sul server. [sink] riceve le intestazioni e il flusso. Un server vecchio risponde 404 senza codice;
     * un file che non c'è più, 404 `not_found`. L'impronta `X-File-Sha256` manca nei file arrivati sul server prima di
     * rdpm-sync 1.4.0: allora [ContentInfo.fileSha256] è vuota.
     */
    fun content(token: String, device: String, id: String, range: LongRange?, abort: Abort? = null, sink: (ContentInfo, InputStream) -> Unit) {
        val url = base.newBuilder().addPathSegments("v1/vpn/files").addPathSegment(id).addPathSegment("content").build()
        val req = authorized(url, token).header(DEVICE_HEADER, device)
        if (range != null) req.header("Range", "bytes=${range.first}-${range.last}")
        send(transfer, req.get().build(), abort).use { r ->
            val start = if (r.code == 206) contentStart(r.header("Content-Range")) else 0L
            val info = ContentInfo(r.header(FILE_SHA_HEADER)?.trim()?.lowercase() ?: "", start)
            val body = r.body ?: throw SyncUnreachableException(SyncErrorText.NO_ANSWER)
            try {
                body.byteStream().use { sink(info, it) }
            } catch (e: InterruptedIOException) {
                throw SyncUnreachableException(SyncErrorText.NO_ANSWER, e)
            } catch (e: IOException) {
                if (e is FileChangedException) throw e
                throw SyncUnreachableException(SyncErrorText.UNREACHABLE, e)
            }
        }
    }

    /** Chi riceve ha tutto il file: il server lo cancella (`POST /v1/vpn/files/{id}/done`). */
    fun fileDone(token: String, device: String, id: String, abort: Abort? = null) {
        val url = base.newBuilder().addPathSegments("v1/vpn/files").addPathSegment(id).addPathSegment("done").build()
        send(quick, authorized(url, token).header(DEVICE_HEADER, device).post(ByteArray(0).toRequestBody(null)).build(), abort).close()
    }

    private fun parseStatus(r: Response): UploadStatus = try {
        statusOf(parseObject(r))
    } catch (e: SyncServerException) {
        throw e
    } catch (e: Exception) {
        throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
    }

    private fun statusOf(o: JsonObject): UploadStatus {
        val received = (o["received"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.longOrNull?.toInt() }?.toSet() ?: emptySet()
        return UploadStatus(
            id = o.str("id") ?: throw IllegalArgumentException(),
            to = o.str("to") ?: "",
            name = o.str("name") ?: "",
            size = (o["size"] as? JsonPrimitive)?.longOrNull ?: 0L,
            partSize = (o["partSize"] as? JsonPrimitive)?.longOrNull ?: 0L,
            received = received,
        )
    }

    fun sendBytes(token: String, device: String, to: String, fileName: String, bytes: ByteArray) =
        sendFile(token, device, to, fileName, bytes.toRequestBody(OCTET))

    fun listIncoming(token: String, device: String): List<IncomingFile> {
        send(quick, request("v1/vpn/files", token).header(DEVICE_HEADER, device).get().build()).use { r ->
            try {
                val files = parseObject(r)["files"] as? JsonArray ?: throw IllegalArgumentException()
                return files.map { el ->
                    val f = el as JsonObject
                    IncomingFile(
                        id = f.str("id") ?: throw IllegalArgumentException(),
                        from = f.str("from") ?: throw IllegalArgumentException(),
                        fileName = f.str("name") ?: throw IllegalArgumentException(),
                        size = (f["size"] as? JsonPrimitive)?.longOrNull ?: throw IllegalArgumentException(),
                        createdUtc = f.str("createdUtc")?.let { parseInstant(it) },
                    )
                }
            } catch (e: SyncServerException) {
                throw e
            } catch (e: Exception) {
                throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
            }
        }
    }

    /**
     * Scarica il file: [sink] riceve il flusso e restituisce quanti byte ha scritto. Il server lo cancella solo a
     * scaricamento finito. @throws IOException se arriva incompleto.
     */
    fun accept(token: String, device: String, file: IncomingFile, abort: Abort? = null, sink: (InputStream) -> Long) {
        val url = base.newBuilder().addPathSegments("v1/vpn/files").addPathSegment(file.id).addPathSegment("accept").build()
        send(transfer, authorized(url, token).header(DEVICE_HEADER, device).post(ByteArray(0).toRequestBody(null)).build(), abort).use { r ->
            val body = r.body ?: throw IOException("Risposta vuota.")
            val written = try {
                body.byteStream().use(sink)
            } catch (e: InterruptedIOException) {
                throw SyncUnreachableException(SyncErrorText.NO_ANSWER, e)
            }
            if (written != file.size) throw IOException("Il file è arrivato incompleto: riprova ad accettarlo.")
        }
    }

    /** Scarica un testo («Invia testo» da un altro PC). */
    fun acceptBytes(token: String, device: String, file: IncomingFile): ByteArray {
        var data = ByteArray(0)
        accept(token, device, file) { input -> input.readBytes().also { data = it }.size.toLong() }
        return data
    }

    fun reject(token: String, device: String, file: IncomingFile) {
        val url = base.newBuilder().addPathSegments("v1/vpn/files").addPathSegment(file.id).addPathSegment("reject").build()
        send(quick, authorized(url, token).header(DEVICE_HEADER, device).post(ByteArray(0).toRequestBody(null)).build()).close()
    }

    // ---------- interni ----------

    private fun request(path: String, token: String): Request.Builder = authorized(base.resolve(path)!!, token)

    private fun authorized(url: HttpUrl, token: String): Request.Builder =
        Request.Builder().url(url).header("Authorization", "Bearer $token").header("User-Agent", userAgent)

    private fun post(path: String, body: JsonObject): Request =
        Request.Builder().url(base.resolve(path)!!).header("User-Agent", userAgent)
            .post(body.toString().toRequestBody(JSON_TYPE)).build()

    /** Esegue la chiamata e traduce rete e codici HTTP nelle eccezioni del contratto. La risposta va chiusa. */
    private fun send(client: OkHttpClient, request: Request, abort: Abort? = null): Response {
        // «http://» solo dentro il tunnel: altrimenti la richiesta (col token o col segreto di accesso) non parte.
        if (!request.url.isHttps && cleartextRoute(request.url.host) != CleartextRoute.Tunnel) throw CleartextBlockedException(baseUrl)
        val response = try {
            val call = client.newCall(request)
            abort?.attach(call)
            call.execute()
        } catch (e: InterruptedIOException) {
            throw SyncUnreachableException(SyncErrorText.NO_ANSWER, e)
        } catch (e: IOException) {
            throw SyncUnreachableException(SyncErrorText.UNREACHABLE, e)
        }
        if (response.code == 502 || response.code == 504) {
            val code = response.code
            response.close()
            throw SyncUnreachableException("${SyncErrorText.SERVER_DOWN} (errore $code).", serverDown = true)
        }
        if (!response.isSuccessful) {
            val raw = try {
                response.body?.string() ?: ""
            } catch (_: IOException) {
                ""
            } finally {
                response.close()
            }
            throw error(response.code, raw)
        }
        return response
    }

    private fun parse(r: Response): JsonElement {
        val text = try {
            r.body?.string() ?: ""
        } catch (e: InterruptedIOException) {
            throw SyncUnreachableException(SyncErrorText.NO_ANSWER, e)
        } catch (e: IOException) {
            throw SyncUnreachableException(SyncErrorText.UNREACHABLE, e)
        }
        return try {
            json.parseToJsonElement(text)
        } catch (e: SerializationException) {
            throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
        }
    }

    private fun parseObject(r: Response): JsonObject =
        parse(r) as? JsonObject ?: throw SyncServerException(r.code, "invalid_response", SyncErrorText.INVALID_RESPONSE)
}

/** Il primo byte di `Content-Range: bytes a-b/n` (0 se manca o non si legge). */
internal fun contentStart(header: String?): Long {
    val h = header?.trim() ?: return 0L
    if (!h.startsWith("bytes", ignoreCase = true)) return 0L
    return h.substring(5).trim().substringBefore('-').trim().toLongOrNull() ?: 0L
}

/** L'errore del server dal corpo `{"error":"<codice>","message":"…","retryAfterSeconds":n}`. */
internal fun error(status: Int, raw: String): SyncServerException {
    var code = if (status == 401) "unauthorized" else "error"
    var message = if (status == 401) "Accesso scaduto o rifiutato." else "Errore del server ($status)."
    var retry: Int? = null
    try {
        val body = Json.parseToJsonElement(raw) as? JsonObject
        body?.str("error")?.let { code = it }
        body?.str("message")?.let { message = it }
        retry = (body?.get("retryAfterSeconds") as? JsonPrimitive)?.takeIf { !it.isString }?.content?.toIntOrNull()
    } catch (_: Exception) {
        // corpo non JSON: restano i valori generici
    }
    if (code == "error" && status == 400) {
        code = "bad_request"
        message = ServerUrl.badRequestMessage(raw)
    }
    return SyncServerException(status, code, message, retry)
}

internal fun JsonObject.str(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** Data e ora ISO 8601 come le scrive .NET (con fuso o «Z»); null se non si legge. */
fun parseInstant(text: String): Instant? = try {
    OffsetDateTime.parse(text).toInstant()
} catch (_: Exception) {
    try {
        Instant.parse(text)
    } catch (_: Exception) {
        null
    }
}

/** Corpo per l'invio di un file letto a pezzi, con l'avanzamento in byte. */
class StreamBody(
    private val length: Long,
    private val open: () -> InputStream,
    private val progress: (Long) -> Unit = {},
) : RequestBody() {
    override fun contentType(): MediaType = "application/octet-stream".toMediaType()

    override fun contentLength(): Long = length

    override fun writeTo(sink: BufferedSink) {
        open().use { input ->
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                sink.write(buffer, 0, n)
                total += n
                progress(total)
            }
        }
    }
}

/**
 * La risposta di `GET /v1/vpn/overview`: i PC, l'indirizzo del server nella sua rete adesso (vuoto se non lo pubblica) e
 * [vpnRequired] (true: la richiesta non è arrivata dalla VPN e l'elenco è vuoto; null con un server prima della 1.6.0).
 */
data class VpnOverview(val devices: List<DashboardDevice>, val lanEndpoint: String = "", val vpnRequired: Boolean? = null)

/** Un dispositivo VPN del proprio account, come lo elenca il server. */
data class VpnDevice(val name: String, val address: String, val publicKey: String)
