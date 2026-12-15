package io.github.niko9090.marshmellovpn.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.IOException
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Un trasferimento come resta salvato sul telefono: sopravvive a una pausa, a un riavvio dell'app o del telefono. */
@Serializable
data class TransferRecord(
    /** Chiave locale, diversa per ogni trasferimento. */
    val key: String,
    val outgoing: Boolean,
    val name: String,
    /** A chi (invio) o da chi (ricezione): il nome del dispositivo nell'account. */
    val peer: String,
    /** Byte del file; -1 finché non si sa (un file da inviare che non dice la sua grandezza). */
    val size: Long,
    /** Invio: il file da leggere (sul telefono, l'URI). */
    val source: String = "",
    /** Invio: la data di modifica letta al primo giro (null se il fornitore non la dice). */
    val modified: Long? = null,
    /** Invio: l'id del caricamento sul server; ricezione: l'id del file. */
    val serverId: String = "",
    val partSize: Long = 0,
    /** I pezzi già arrivati a destinazione, in poche parole (vedi [FileParts.encode]). */
    val parts: String = "",
    /** Ricezione: l'impronta SHA-256 di tutto il file, come la dice il server. */
    val sha256: String = "",
    /** Ricezione: dove si scrive il file a metà (sul telefono, un URI o un percorso). */
    val target: String = "",
    /** Ricezione: il file è a posto ed è qui (in parole); manca solo la conferma al server. */
    val savedAt: String = "",
    val pausedByUser: Boolean = false,
    /** Invio: già ricominciato da capo una volta perché il server non l'aveva più. */
    val restarted: Boolean = false,
    /**
     * Invio: la fine (`complete`) è già stata chiesta al server. Se poi il server non ha più l'invio, quasi sempre l'ha
     * finito e il destinatario ha già ritirato il file: non si ricomincia, per non mandarlo due volte.
     */
    val completing: Boolean = false,
    /** Ricezione: già riscaricato una volta perché l'impronta non tornava. */
    val retried: Boolean = false,
)

enum class TransferPhase { Queued, Running, Retrying, Checking, Paused }

/** Un trasferimento come lo mostrano l'elenco «Trasferimenti» e la notifica. */
data class TransferView(
    val key: String,
    val outgoing: Boolean,
    val name: String,
    val peer: String,
    val serverId: String,
    /** -1 finché non si sa. */
    val size: Long,
    val done: Long,
    val phase: TransferPhase,
    val bytesPerSecond: Long,
    val secondsLeft: Long?,
    val note: String?,
    /** Falso con un server vecchio: il file va in un'unica richiesta, senza pausa. */
    val canPause: Boolean,
) {
    val fraction: Float get() = if (size > 0) (done.toFloat() / size).coerceIn(0f, 1f) else 0f
    val paused: Boolean get() = phase == TransferPhase.Paused
}

/** Com'è finito un trasferimento (lo dice il motore a chi lo usa). */
sealed interface TransferEvent {
    data class Sent(val record: TransferRecord) : TransferEvent

    data class Received(val record: TransferRecord, val where: String) : TransferEvent

    /** Ricezione: il file non c'è più sul server (scaduto, rifiutato o ritirato altrove). */
    data class Gone(val record: TransferRecord) : TransferEvent

    /** Non riuscito: [message] per l'utente. [final]: inutile riprovare da soli (ricezione). */
    data class Failed(val record: TransferRecord, val message: String, val final: Boolean) : TransferEvent

    data class Cancelled(val record: TransferRecord) : TransferEvent

    /** Una frase da dire e basta («ricomincio da capo»). */
    data class Note(val message: String) : TransferEvent
}

/** Il file di arrivo aperto: dove sta ([location], da salvare) e se è nuovo (allora i pezzi si riscaricano tutti). */
class OpenedTarget(val target: DownloadTarget, val location: String, val fresh: Boolean)

/** Quello che serve al motore dal telefono (o dalle prove). */
interface TransferPlatform {
    /** Il nome di questo telefono nell'account (null: niente account). */
    fun me(): String?

    /** Quanti pezzi alla volta (da 1 a 8). */
    fun parallel(): Int

    fun load(): List<TransferRecord>

    fun save(records: List<TransferRecord>)

    fun openSource(record: TransferRecord): UploadSource

    /** Apre il file di arrivo; se non c'è ancora (o è sparito) ne crea uno nuovo. */
    fun openTarget(record: TransferRecord): OpenedTarget

    /** Via il file a metà di una ricezione. */
    fun discardTarget(record: TransferRecord)
}

/**
 * I file a pezzi (rdpm-sync 1.4.0), in partenza e in arrivo: pezzi da 8 MB, alcuni alla volta, ognuno con la sua
 * impronta; Pausa, Riprendi e Annulla; ripresa dopo un riavvio; nuovi tentativi senza fine per la rete e il server;
 * ripiego sulla rotta di prima con un server vecchio. Un invio e una ricezione alla volta: gli altri aspettano in coda.
 * Le chiamate di rete vanno su [io], mai sul thread principale.
 */
class TransferEngine(
    private val session: AccountSession,
    private val platform: TransferPlatform,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val backoff: (Int) -> Long = FileParts::backoffMs,
    /** La grandezza dei pezzi che si scaricano con Range (nelle prove, più piccola). */
    private val downloadPartSize: Long = FileParts.PART_SIZE,
    private val onEvent: (TransferEvent) -> Unit = {},
) {
    private val lock = Any()
    private val records = LinkedHashMap<String, TransferRecord>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val live = ConcurrentHashMap<String, Live>()

    /** Fermi senza una pausa dell'utente (accesso da rifare, Android che chiude il lavoro): perché. */
    private val holds = ConcurrentHashMap<String, String>()
    private val cancelling: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val uploadSlot = Mutex()
    private val downloadSlot = Mutex()

    private val _views = MutableStateFlow<List<TransferView>>(emptyList())
    val views: StateFlow<List<TransferView>> = _views.asStateFlow()

    @Volatile private var lastPublish = 0L

    /** Lo stato di un trasferimento mentre gira (non si salva). */
    private class Live {
        val parts: MutableSet<Int> = ConcurrentHashMap.newKeySet()
        val confirmed = AtomicLong()
        val inflight = ConcurrentHashMap<Int, Long>()
        @Volatile var phase = TransferPhase.Queued
        @Volatile var note: String? = null
        @Volatile var legacy = false
        /** Ricezione: è già arrivata una risposta di `content` (con l'impronta o senza, per i file di prima della 1.4.0). */
        @Volatile var probed = false
        val samples = ArrayDeque<LongArray>()

        fun done(): Long = confirmed.get() + inflight.values.sum()

        fun reset(record: TransferRecord, fresh: Set<Int>) {
            parts.clear()
            parts.addAll(fresh)
            inflight.clear()
            confirmed.set(FileParts.bytesOf(fresh, record.size, record.partSize))
        }
    }

    private class Hold(message: String) : Exception(message)

    /** Ricezione: il file non c'è più sul server. */
    private class FileGone : Exception()

    /** Invio: il server non ha più il caricamento (404 `upload_not_found`: scaduto, annullato o già ritirato). */
    private class UploadGone : Exception()

    /** La rotta nuova non c'è: server più vecchio di rdpm-sync 1.4.0. */
    private class OldServer : Exception()

    // ---------- comandi ----------

    /** All'avvio dell'app: i trasferimenti salvati ripartono da soli, tranne quelli messi in pausa dall'utente. */
    fun restore() {
        val saved = runCatching { platform.load() }.getOrDefault(emptyList())
        synchronized(lock) { for (r in saved) if (r.key !in records) records[r.key] = r }
        publish(force = true)
        for (r in saved) if (!r.pausedByUser) launch(r.key)
    }

    /** Invia il file [source] (grandezza e data si leggono al primo giro) al dispositivo [to]. Restituisce la chiave. */
    fun send(to: String, name: String, source: String, size: Long = -1): String {
        val record = TransferRecord(UUID.randomUUID().toString(), outgoing = true, name = name, peer = to, size = size, source = source)
        add(record)
        launch(record.key)
        return record.key
    }

    /** Riceve il file [file] dal server. Falso se lo si sta già ricevendo. */
    fun receive(file: IncomingFile): Boolean {
        val record = TransferRecord(
            UUID.randomUUID().toString(), outgoing = false, name = file.fileName, peer = file.from, size = file.size,
            serverId = file.id, partSize = downloadPartSize,
        )
        synchronized(lock) {
            if (records.values.any { !it.outgoing && it.serverId == file.id }) return false
            records[record.key] = record
            save()
        }
        publish(force = true)
        launch(record.key)
        return true
    }

    /** Vero se il file [serverId] è già fra quelli in arrivo (anche in pausa). */
    fun receiving(serverId: String): Boolean = synchronized(lock) { records.values.any { !it.outgoing && it.serverId == serverId } }

    fun pause(key: String) {
        if (live[key]?.legacy == true) return
        update(key) { it.copy(pausedByUser = true) } ?: return
        jobs[key]?.cancel()
        publish(force = true)
    }

    fun resume(key: String) {
        holds.remove(key)
        update(key) { it.copy(pausedByUser = false) } ?: return
        launch(key)
        publish(force = true)
    }

    fun pauseAll() = keys().forEach { pause(it) }

    fun resumeAll() {
        for (k in keys()) {
            val r = record(k) ?: continue
            if (r.pausedByUser || (holds.containsKey(k) && jobs[k]?.isActive != true)) resume(k)
        }
    }

    /**
     * Ferma tutto senza che sia una pausa dell'utente (Android chiude il lavoro di fondo): al prossimo avvio dell'app,
     * o con «Riprendi», si riparte da dove si era.
     */
    fun holdAll(why: String) {
        for (k in keys()) {
            if (live[k]?.legacy == true) continue
            holds[k] = why
            jobs[k]?.cancel()
        }
        publish(force = true)
    }

    /** Annulla: si ferma, e il server (invio) o il telefono (ricezione) buttano via quello che avevano. */
    fun cancel(key: String) {
        if (!cancelling.add(key)) return
        val job = jobs[key]
        scope.launch(io) {
            try {
                job?.cancelAndJoin()
                val r = remove(key) ?: return@launch
                if (cleanup(r)) {
                    onEvent(TransferEvent.Cancelled(r))
                } else {
                    onEvent(TransferEvent.Failed(r, tooLateText(r), final = true))
                }
            } finally {
                cancelling.remove(key)
            }
        }
    }

    /** Dimentica tutto (uscita dall'account): niente più chiamate con l'account di prima. */
    fun clear() {
        val all = synchronized(lock) { records.values.toList() }
        jobs.values.forEach { it.cancel() }
        synchronized(lock) {
            records.clear()
            save()
        }
        live.clear()
        holds.clear()
        publish(force = true)
        scope.launch(io) {
            for (r in all) if (!r.outgoing && r.savedAt.isEmpty() && r.target.isNotEmpty()) runCatching { platform.discardTarget(r) }
        }
    }

    // ---------- lo stato ----------

    private fun keys(): List<String> = synchronized(lock) { records.keys.toList() }

    private fun record(key: String): TransferRecord? = synchronized(lock) { records[key] }

    private fun add(record: TransferRecord) {
        synchronized(lock) {
            records[record.key] = record
            save()
        }
        publish(force = true)
    }

    private fun update(key: String, change: (TransferRecord) -> TransferRecord): TransferRecord? = synchronized(lock) {
        val old = records[key] ?: return null
        val next = change(old)
        records[key] = next
        save()
        next
    }

    private fun remove(key: String): TransferRecord? {
        val r = synchronized(lock) {
            records.remove(key)?.also { save() }
        }
        live.remove(key)
        holds.remove(key)
        publish(force = true)
        return r
    }

    /** Chiamato sotto [lock]. */
    private fun save() {
        runCatching { platform.save(records.values.toList()) }
    }

    private fun launch(key: String) {
        synchronized(lock) {
            if (key in cancelling || records[key] == null) return
            val old = jobs[key]
            if (old?.isActive == true) return
            val job = scope.launch(io, start = CoroutineStart.LAZY) {
                old?.join()
                run(key)
            }
            jobs[key] = job
            job.invokeOnCompletion {
                jobs.remove(key, job)
                publish(force = true)
            }
            job.start()
        }
    }

    private fun publish(force: Boolean = false) {
        val now = clock()
        if (!force && now - lastPublish < PUBLISH_MS) return
        lastPublish = now
        val list = synchronized(lock) { records.values.toList() }
        _views.value = list.map { view(it, now) }
    }

    private fun view(r: TransferRecord, now: Long): TransferView {
        val l = live[r.key]
        val running = jobs[r.key]?.isActive == true
        val phase = when {
            r.pausedByUser -> TransferPhase.Paused
            !running && holds.containsKey(r.key) -> TransferPhase.Paused
            !running || l == null -> TransferPhase.Queued
            else -> l.phase
        }
        val done = l?.done() ?: FileParts.bytesOf(FileParts.decode(r.parts), r.size, r.partSize)
        var speed = 0L
        if (l != null && (phase == TransferPhase.Running || phase == TransferPhase.Retrying)) {
            synchronized(l.samples) {
                l.samples.addLast(longArrayOf(now, done))
                while (l.samples.size > 2 && now - l.samples.first()[0] > SPEED_WINDOW_MS) l.samples.removeFirst()
                val first = l.samples.first()
                val ms = now - first[0]
                if (ms >= 1000 && done >= first[1]) speed = (done - first[1]) * 1000 / ms
            }
        } else if (l != null) {
            synchronized(l.samples) { l.samples.clear() }
        }
        val left = if (speed > 0 && r.size > 0) (r.size - done).coerceAtLeast(0) / speed else null
        val note = when {
            r.pausedByUser -> null
            phase == TransferPhase.Paused -> holds[r.key]
            phase == TransferPhase.Queued -> null
            else -> l?.note
        }
        return TransferView(
            key = r.key, outgoing = r.outgoing, name = r.name, peer = r.peer, serverId = r.serverId, size = r.size,
            done = done, phase = phase, bytesPerSecond = speed, secondsLeft = left, note = note, canPause = l?.legacy != true,
        )
    }

    // ---------- un trasferimento ----------

    private suspend fun run(key: String) {
        val first = record(key) ?: return
        val l = live.getOrPut(key) { Live() }
        l.reset(first, FileParts.decode(first.parts))
        l.legacy = false
        l.note = null
        l.phase = TransferPhase.Queued
        publish(force = true)
        val slot = if (first.outgoing) uploadSlot else downloadSlot
        try {
            slot.withLock {
                holds.remove(key)
                l.phase = TransferPhase.Running
                publish(force = true)
                if (first.outgoing) upload(key, l) else download(key, l)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            failed(key, e)
        } finally {
            l.inflight.clear()
        }
    }

    /** Un errore che ferma il trasferimento: si dice perché e si butta via quello che serve. */
    private suspend fun failed(key: String, e: Exception) {
        val r = record(key) ?: return
        if (e is Hold) {
            holds[key] = e.message ?: ""
            publish(force = true)
            return
        }
        if (r.outgoing) {
            remove(key)
            cleanup(r)
            val why = when (e) {
                is FileChangedException -> "è cambiato durante l'invio: l'invio è annullato. Mandalo di nuovo."
                is UploadGone -> "il server ha perso l'invio due volte: mandalo di nuovo."
                // Un file condiviso da un'altra app: dopo un riavvio Android può non lasciarlo più leggere.
                is SecurityException -> "non posso più leggere il file (l'app da cui viene non lo permette più): mandalo di nuovo."
                else -> FileModel.sendError(e)
            }
            onEvent(TransferEvent.Failed(r, "«${r.name}»: $why", final = true))
            return
        }
        if (e is FileGone) {
            remove(key)
            cleanup(r)
            onEvent(TransferEvent.Gone(r))
            return
        }
        if (r.savedAt.isNotEmpty()) {
            // Il file è già a posto sul telefono: manca solo la conferma al server. Si riprova più tardi.
            holds[key] = "Il file è salvato in ${r.savedAt}, ma il server non ha ancora la conferma: riprovo più tardi."
            publish(force = true)
            return
        }
        remove(key)
        cleanup(r)
        val cause = if (e is LocalFileException) (e.cause ?: e) else e
        onEvent(TransferEvent.Failed(r, FileModel.receiveError(cause), final = false))
    }

    /**
     * Invio: il server butta via il caricamento. Ricezione: via il file a metà. Gli errori non contano, tranne uno: falso
     * se il server risponde 409 `upload_closed`, cioè il file è già pronto per il destinatario e non si toglie più.
     */
    private suspend fun cleanup(r: TransferRecord): Boolean {
        if (r.outgoing) {
            if (r.serverId.isEmpty()) return true
            val me = platform.me() ?: return true
            val e = runCatching { withContext(io) { session.call { c, t -> c.cancelUpload(t, me, r.serverId) } } }.exceptionOrNull()
            return !(e is SyncServerException && e.code == UPLOAD_CLOSED)
        }
        if (r.savedAt.isEmpty() && r.target.isNotEmpty()) runCatching { withContext(io) { platform.discardTarget(r) } }
        return true
    }

    private fun tooLateText(r: TransferRecord) =
        "«${r.name}» era già pronto sul server per ${r.peer}: l'invio non si può più annullare, ora solo ${r.peer} può rifiutarlo."

    private fun deliveredText(r: TransferRecord) =
        "«${r.name}»: il server ha finito l'invio, ma ora non ce l'ha più: probabilmente ${r.peer} l'ha già ricevuto. " +
            "Se non gli è arrivato, mandalo di nuovo."

    // ---------- invio ----------

    private suspend fun upload(key: String, l: Live) {
        var r = record(key) ?: return
        val source = withContext(io) { platform.openSource(r) }
        source.use { src ->
            if (r.serverId.isEmpty()) {
                r = update(key) { it.copy(size = src.size, modified = src.modified) } ?: return
            } else if (src.size != r.size || (r.modified != null && src.modified != null && src.modified != r.modified)) {
                // Il file è cambiato mentre era in pausa (o con l'app chiusa): i pezzi già sul server non valgono più.
                remove(key)
                cleanup(r)
                onEvent(TransferEvent.Failed(r, "«${r.name}» è cambiato mentre l'invio era fermo: l'invio è annullato. Mandalo di nuovo.", final = true))
                return
            }
            while (true) {
                try {
                    uploadRound(key, l, src)
                    break
                } catch (e: UploadGone) {
                    val now = record(key) ?: return
                    if (now.completing) {
                        // La fine era già stata chiesta e la risposta si è persa: il server l'ha fatta e il destinatario ha
                        // già ritirato (o rifiutato) il file. Ricominciare lo manderebbe due volte.
                        remove(key)
                        onEvent(TransferEvent.Failed(now, deliveredText(now), final = true))
                        return
                    }
                    if (now.restarted) throw e
                    onEvent(TransferEvent.Note("Il server non aveva più l'invio di «${now.name}» (forse era scaduto): ricomincio da capo."))
                    val fresh = update(key) { it.copy(serverId = "", parts = "", restarted = true) } ?: return
                    l.reset(fresh, emptySet())
                    publish(force = true)
                }
            }
        }
        val done = remove(key) ?: return
        onEvent(TransferEvent.Sent(done))
    }

    /** Un giro dell'invio: crea (o ritrova) il caricamento, manda i pezzi che mancano e lo completa. */
    private suspend fun uploadRound(key: String, l: Live, src: UploadSource) {
        var r = record(key) ?: throw CancellationException()
        if (r.serverId.isEmpty()) {
            val start = try {
                retrying(l) { call { c, t, me, a -> c.startUpload(t, me, r.peer, r.name, r.size, a) } }
            } catch (e: SyncServerException) {
                if (FileParts.oldServer(e)) {
                    legacyUpload(key, l, src)
                    return
                }
                throw e
            }
            val created = update(key) { it.copy(serverId = start.id, partSize = start.partSize, parts = "") }
            if (created == null) {
                // Annullato mentre il server creava il caricamento.
                cleanup(r.copy(serverId = start.id))
                throw CancellationException()
            }
            r = created
            l.reset(r, emptySet())
        } else {
            refreshStatus(key, l)
            r = record(key) ?: throw CancellationException()
        }
        repeat(3) {
            try {
                sendParts(l, src, record(key) ?: throw CancellationException())
            } catch (e: SyncServerException) {
                // Il server ha già chiuso l'invio ai pezzi (un `complete` di prima, la cui risposta si è persa): lo dice la
                // fine, che risponde 201 se il file è pronto.
                if (e.code != UPLOAD_CLOSED) throw e
            }
            try {
                complete(key, l)
                return
            } catch (e: SyncServerException) {
                if (e.code != "parts_missing") throw e
                // Il server dice che manca qualche pezzo: la fine non c'è stata. Si chiede quali e si mandano.
                update(key) { it.copy(completing = false) } ?: throw CancellationException()
                refreshStatus(key, l)
                l.phase = TransferPhase.Running
                l.note = null
            }
        }
        throw SyncServerException(409, "parts_missing", "Il server dice che mancano ancora dei pezzi del file: mandalo di nuovo.")
    }

    /**
     * La fine dell'invio: il server controlla tutto il file (per uno grande servono minuti). Se la risposta non arriva si
     * richiede: un `complete` ripetuto aspetta il primo e risponde di nuovo 201.
     */
    private suspend fun complete(key: String, l: Live) {
        val r = update(key) { it.copy(completing = true) } ?: throw CancellationException()
        retrying(l) {
            l.phase = TransferPhase.Checking
            l.note = TransferText.SERVER_CHECK
            publish(force = true)
            uploadCall { c, t, me, a -> c.completeUpload(t, me, r.serverId, a) }
        }
    }

    private suspend fun refreshStatus(key: String, l: Live) {
        val r = record(key) ?: throw CancellationException()
        val status = retrying(l) { uploadCall { c, t, me, a -> c.uploadStatus(t, me, r.serverId, a) } }
        val next = update(key) { it.copy(partSize = if (status.partSize > 0) status.partSize else it.partSize, parts = FileParts.encode(status.received)) }
            ?: throw CancellationException()
        l.reset(next, status.received)
        publish(force = true)
    }

    private suspend fun sendParts(l: Live, src: UploadSource, r: TransferRecord) = coroutineScope {
        val missing = (0 until FileParts.count(r.size, r.partSize)).filter { it !in l.parts }
        if (missing.isEmpty()) return@coroutineScope
        // Un file che si legge solo in ordine: un pezzo alla volta.
        val width = if (src.parallel) FileParts.parallel(platform.parallel()) else 1
        val queue = Channel<Int>(Channel.UNLIMITED)
        missing.forEach { queue.trySend(it) }
        queue.close()
        repeat(minOf(width, missing.size)) {
            launch {
                for (i in queue) sendPart(l, src, r, i)
            }
        }
    }

    private suspend fun sendPart(l: Live, src: UploadSource, r: TransferRecord, index: Int) {
        val (offset, length) = FileParts.part(index, r.size, r.partSize)
        val bytes = withContext(io) { src.read(offset, length) }
        val sha = FileParts.sha256(bytes)
        try {
            retrying(l) {
                l.inflight[index] = 0
                uploadCall { c, t, me, a ->
                    c.putPart(t, me, r.serverId, index, BytesBody(bytes) { sent -> l.inflight[index] = sent; publish() }, sha, a)
                }
            }
        } finally {
            l.inflight.remove(index)
        }
        partDone(r.key, l, index, length)
    }

    private fun partDone(key: String, l: Live, index: Int, length: Int) {
        if (l.parts.add(index)) l.confirmed.addAndGet(length.toLong())
        update(key) { it.copy(parts = FileParts.encode(l.parts.toSet())) }
        publish()
    }

    /** Server vecchio: il file intero in un'unica richiesta, come prima, senza pausa né pezzi. */
    private suspend fun legacyUpload(key: String, l: Live, src: UploadSource) {
        val r = record(key) ?: throw CancellationException()
        l.legacy = true
        l.inflight[0] = 0
        publish(force = true)
        call { c, t, me, a ->
            c.sendFile(t, me, r.peer, r.name, StreamBody(r.size, { src.openStream() }) { sent -> l.inflight[0] = sent; publish() }, a)
        }
    }

    // ---------- ricezione ----------

    private suspend fun download(key: String, l: Live) {
        var r = record(key) ?: return
        if (r.savedAt.isNotEmpty()) {
            confirmDone(key, l)
            return
        }
        val opened = try {
            withContext(io) { platform.openTarget(r) }
        } catch (e: IOException) {
            throw LocalFileException(e)
        }
        opened.target.use { target ->
            r = update(key) { it.copy(target = opened.location, parts = if (opened.fresh) "" else it.parts) } ?: return
            l.reset(r, if (opened.fresh) emptySet() else FileParts.decode(r.parts))
            while (true) {
                try {
                    fetchParts(key, l, target)
                } catch (e: OldServer) {
                    legacyDownload(key, l, target)
                    val where = withContext(io) { target.finish() }
                    val done = update(key) { it.copy(savedAt = where) }?.let { remove(key) } ?: return
                    onEvent(TransferEvent.Received(done, where))
                    return
                }
                r = record(key) ?: return
                // Un file arrivato sul server prima di rdpm-sync 1.4.0 non ha l'impronta: niente da confrontare, e niente
                // lettura di tutto il file per calcolarla.
                var right = true
                if (r.sha256.isNotEmpty()) {
                    l.phase = TransferPhase.Checking
                    l.note = "Controllo il file…"
                    publish(force = true)
                    val sha = try {
                        withContext(io) { target.sha256(r.size) }
                    } catch (e: IOException) {
                        throw LocalFileException(e)
                    }
                    right = sha.equals(r.sha256, ignoreCase = true)
                }
                if (right) {
                    val where = try {
                        withContext(io) { target.finish() }
                    } catch (e: IOException) {
                        throw LocalFileException(e)
                    }
                    update(key) { it.copy(savedAt = where) } ?: return
                    l.phase = TransferPhase.Running
                    l.note = null
                    confirmDone(key, l)
                    return
                }
                if (r.retried) {
                    val gone = remove(key) ?: return
                    // Chiuso prima di buttarlo via (un file aperto non sempre si cancella).
                    target.close()
                    cleanup(gone)
                    onEvent(TransferEvent.Failed(gone, corruptText(gone), final = true))
                    return
                }
                onEvent(TransferEvent.Note("«${r.name}» è arrivato rovinato: lo scarico di nuovo."))
                val again = update(key) { it.copy(parts = "", retried = true) } ?: return
                l.reset(again, emptySet())
                l.phase = TransferPhase.Running
                l.note = null
                publish(force = true)
            }
        }
    }

    private fun corruptText(r: TransferRecord) =
        "File arrivato rovinato: «${r.name}» da ${r.peer} non è stato salvato. È ancora sul server: puoi riprovare."

    /** Il file è salvato: lo si dice al server (che lo cancella) e il trasferimento è finito. */
    private suspend fun confirmDone(key: String, l: Live) {
        val r = record(key) ?: return
        try {
            retrying(l) { downloadCall { c, t, me, a -> c.fileDone(t, me, r.serverId, a) } }
        } catch (_: FileGone) {
            // Già tolto dal server: va bene lo stesso.
        } catch (_: OldServer) {
        }
        val done = remove(key) ?: return
        onEvent(TransferEvent.Received(done, done.savedAt))
    }

    private suspend fun fetchParts(key: String, l: Live, target: DownloadTarget) {
        val r = record(key) ?: throw CancellationException()
        if (r.size <= 0L) {
            // Un file vuoto: una richiesta sola, per l'impronta e per sapere se il server è nuovo.
            retrying(l) {
                downloadCall { c, t, me, a -> c.content(t, me, r.serverId, null, a) { info, _ -> rememberSha(key, l, info) } }
            }
            return
        }
        val missing = (0 until FileParts.count(r.size, r.partSize)).filter { it !in l.parts }
        if (missing.isEmpty()) return
        var rest = missing
        if (r.sha256.isEmpty() && !l.probed) {
            // Il primo pezzo da solo: dice se il server è nuovo e porta l'impronta del file (se c'è: i file arrivati sul
            // server prima della 1.4.0 non ce l'hanno, e allora non si chiede più).
            fetchPart(key, l, target, r, missing.first())
            rest = missing.drop(1)
        }
        if (rest.isEmpty()) return
        coroutineScope {
            val queue = Channel<Int>(Channel.UNLIMITED)
            rest.forEach { queue.trySend(it) }
            queue.close()
            repeat(minOf(FileParts.parallel(platform.parallel()), rest.size)) {
                launch {
                    for (i in queue) fetchPart(key, l, target, r, i)
                }
            }
        }
    }

    private fun rememberSha(key: String, l: Live, info: ContentInfo) {
        l.probed = true
        if (info.fileSha256.isEmpty()) return
        if (record(key)?.sha256?.isNotEmpty() == true) return
        update(key) { it.copy(sha256 = info.fileSha256) }
    }

    private suspend fun fetchPart(key: String, l: Live, target: DownloadTarget, r: TransferRecord, index: Int) {
        val (offset, length) = FileParts.part(index, r.size, r.partSize)
        try {
            retrying(l) {
                l.inflight[index] = 0
                downloadCall { c, t, me, a ->
                    c.content(t, me, r.serverId, offset until offset + length, a) { info, input ->
                        rememberSha(key, l, info)
                        skipFully(input, offset - info.start)
                        val buffer = ByteArray(64 * 1024)
                        var got = 0
                        while (got < length) {
                            val n = input.read(buffer, 0, minOf(buffer.size, length - got))
                            if (n < 0) break
                            try {
                                target.write(offset + got, buffer, n)
                            } catch (e: IOException) {
                                throw LocalFileException(e)
                            }
                            got += n
                            l.inflight[index] = got.toLong()
                            publish()
                        }
                        if (got < length) throw IOException("Il pezzo è arrivato incompleto.")
                    }
                }
            }
        } finally {
            l.inflight.remove(index)
        }
        partDone(key, l, index, length)
    }

    private fun skipFully(input: InputStream, count: Long) {
        if (count < 0) throw SyncServerException(206, "invalid_response", SyncErrorText.INVALID_RESPONSE)
        var left = count
        val scratch = ByteArray(64 * 1024)
        while (left > 0) {
            val n = input.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (n < 0) throw IOException("Il pezzo è arrivato incompleto.")
            left -= n
        }
    }

    /** Server vecchio: il file intero con `/accept` (che lo cancella dal server a fine scaricamento). */
    private suspend fun legacyDownload(key: String, l: Live, target: DownloadTarget) {
        val r = record(key) ?: throw CancellationException()
        l.legacy = true
        l.reset(r, emptySet())
        l.inflight[0] = 0
        publish(force = true)
        call { c, t, me, a ->
            c.accept(t, me, IncomingFile(r.serverId, r.peer, r.name, r.size, null), a) { input ->
                val buffer = ByteArray(64 * 1024)
                var pos = 0L
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    try {
                        target.write(pos, buffer, n)
                    } catch (e: IOException) {
                        throw LocalFileException(e)
                    }
                    pos += n
                    l.inflight[0] = pos
                    publish()
                }
                pos
            }
        }
    }

    // ---------- chiamate ----------

    /**
     * Ripete [block] finché la rete o il server non tornano (attese crescenti fino a un minuto), senza fine: lo ferma
     * solo una pausa o un annulla. Gli altri errori passano.
     */
    private suspend fun <T> retrying(l: Live, block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                val result = block()
                if (l.phase == TransferPhase.Retrying) {
                    l.phase = TransferPhase.Running
                    l.note = null
                    publish(force = true)
                }
                return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignInRequiredException) {
                throw Hold(e.message ?: "Serve di nuovo l'accesso all'account.")
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (!FileParts.retryable(e)) throw e
                attempt++
                val wait = backoff(attempt)
                l.phase = TransferPhase.Retrying
                l.note = retryText(e, wait)
                publish(force = true)
                delay(wait)
            }
        }
    }

    private fun retryText(e: Exception, waitMs: Long): String {
        val seconds = ((waitMs + 999) / 1000).coerceAtLeast(1)
        val why = when {
            e is SyncServerException && e.code == "part_corrupt" -> "un pezzo è arrivato rovinato al server"
            e is CleartextBlockedException -> "serve la VPN accesa per raggiungere il server"
            e is SyncUnreachableException && e.serverDown -> "il server è spento o si sta riavviando"
            e is SyncServerException -> "il server ha risposto con un errore (${e.status})"
            else -> "il server non risponde"
        }
        return "${why.replaceFirstChar { it.uppercase() }}: riprovo fra $seconds s."
    }

    /** Una chiamata con l'account, su [io], che una pausa o un annulla interrompono subito. */
    private suspend fun <T> call(block: (SyncClient, String, String, Abort) -> T): T {
        val me = platform.me() ?: throw Hold("Serve l'accesso all'account.")
        return abortable { abort -> session.call { c, t -> block(c, t, me, abort) } }
    }

    /**
     * Come [call], per un caricamento già creato: un 404 vuol dire che il server non l'ha più (`upload_not_found`; senza
     * codice, un server tornato vecchio: ricominciando si passa alla rotta di prima).
     */
    private suspend fun <T> uploadCall(block: (SyncClient, String, String, Abort) -> T): T = try {
        call(block)
    } catch (e: SyncServerException) {
        if (e.status == 404) throw UploadGone()
        throw e
    }

    /** Come [call], per un file in arrivo: 404 senza codice = server vecchio, 404 con codice = file sparito. */
    private suspend fun <T> downloadCall(block: (SyncClient, String, String, Abort) -> T): T = try {
        call(block)
    } catch (e: SyncServerException) {
        if (FileParts.oldServer(e)) throw OldServer()
        if (e.status == 404 || e.status == 410) throw FileGone()
        throw e
    }

    private suspend fun <T> abortable(block: (Abort) -> T): T {
        val abort = Abort()
        return coroutineScope {
            val finished = AtomicBoolean(false)
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished.get()) abort.abort()
                }
            }
            try {
                withContext(io) { block(abort) }
            } finally {
                finished.set(true)
                watcher.cancel()
            }
        }
    }

    private companion object {
        const val UPLOAD_CLOSED = "upload_closed"
        const val PUBLISH_MS = 400L
        const val SPEED_WINDOW_MS = 6_000L
    }
}

/** Le parole dell'elenco «Trasferimenti» e della notifica. */
object TransferText {
    const val TITLE = "Trasferimenti"
    const val PAUSE = "Pausa"
    const val RESUME = "Riprendi"
    const val CANCEL = "Annulla"

    /** Il pulsante di una ricezione in corso: via il file a metà e rifiuto sul server (come su Windows e Linux). */
    const val REJECT = "Rifiuta"

    fun stopLabel(v: TransferView): String = if (v.outgoing) CANCEL else REJECT
    const val SERVER_CHECK = "Il server controlla il file…"

    fun title(v: TransferView): String = if (v.outgoing) "«${v.name}» a ${v.peer}" else "«${v.name}» da ${v.peer}"

    /** «45% · 3,2 MB/s · mancano 2 min», «In pausa · 45%», «In coda». */
    fun line(v: TransferView): String {
        val pct = FileParts.percentText(v.done, v.size)
        val sizes = if (v.size > 0) FileModel.formatSize(v.done) + " di " + FileModel.formatSize(v.size) else ""
        return when (v.phase) {
            TransferPhase.Paused -> listOfNotNull("In pausa", pct.ifEmpty { null }, v.note).joinToString(" · ")
            TransferPhase.Queued -> listOfNotNull("In coda", pct.takeIf { v.done > 0 }).joinToString(" · ")
            TransferPhase.Checking -> v.note ?: "Controllo il file…"
            TransferPhase.Retrying -> listOfNotNull(pct.ifEmpty { null }, v.note).joinToString(" · ")
            TransferPhase.Running -> listOfNotNull(
                pct.ifEmpty { null },
                sizes.ifEmpty { null },
                FileParts.speedText(v.bytesPerSecond).ifEmpty { null },
                v.secondsLeft?.let { FileParts.leftText(it) },
            ).joinToString(" · ").ifEmpty { "Comincio…" }
        }
    }

    /** Il titolo della notifica: il trasferimento se è uno solo, altrimenti quanti sono. */
    fun notificationTitle(list: List<TransferView>): String {
        val active = list.filter { !it.paused }
        return when {
            list.size == 1 -> (if (list[0].outgoing) "Invio " else "Ricevo ") + title(list[0])
            active.isEmpty() -> "${list.size} trasferimenti in pausa"
            else -> "${list.size} trasferimenti, ${active.size} in corso"
        }
    }
}
