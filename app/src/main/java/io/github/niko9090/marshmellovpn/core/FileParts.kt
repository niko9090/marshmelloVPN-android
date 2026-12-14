package io.github.niko9090.marshmellovpn.core

import okhttp3.Call
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.MessageDigest
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/** La risposta di `POST /v1/vpn/files/uploads`: l'id del caricamento, quanto è grande un pezzo e quanti sono. */
data class UploadStart(val id: String, val partSize: Long, val parts: Int)

/** `GET /v1/vpn/files/uploads/{id}`: cosa ha già il server di un caricamento non finito. */
data class UploadStatus(val id: String, val to: String, val name: String, val size: Long, val partSize: Long, val received: Set<Int>)

/** Le intestazioni utili di una risposta di `GET /v1/vpn/files/{id}/content`. */
data class ContentInfo(
    /** L'impronta SHA-256 di tutto il file (esadecimale), vuota se il server non la manda. */
    val fileSha256: String,
    /** Da dove parte il corpo nel file (il primo byte di `Content-Range`; 0 senza Range). */
    val start: Long,
)

/**
 * Interrompe la chiamata in corso di un trasferimento (Pausa o Annulla): chiude la connessione invece di aspettare la
 * fine di un pezzo. Una chiamata collegata dopo l'interruzione si ferma subito.
 */
class Abort {
    @Volatile private var call: Call? = null

    @Volatile var aborted = false
        private set

    fun attach(c: Call) {
        call = c
        if (aborted) c.cancel()
    }

    fun abort() {
        aborted = true
        call?.cancel()
    }
}

/** Non si riesce a scrivere il file in arrivo sul telefono (spazio finito, cartella sparita): non è un errore di rete. */
class LocalFileException(cause: IOException) : RuntimeException(cause.message, cause)

/** Il file da inviare è cambiato (più corto, più lungo o con un'altra data) mentre si inviava o era in pausa. */
class FileChangedException(message: String = "Il file è cambiato durante l'invio.") : IOException(message)

/** Le regole dei file a pezzi (rdpm-sync 1.4.0): pezzi, impronte, nuovi tentativi, server vecchio e testi. */
object FileParts {
    /** La grandezza di un pezzo: la dice il server per l'invio, la sceglie l'app per la ricezione. */
    const val PART_SIZE = 8L * 1024 * 1024
    const val DEFAULT_PARALLEL = 4
    const val MIN_PARALLEL = 1
    const val MAX_PARALLEL = 8

    /** L'attesa più lunga fra due tentativi dopo un errore di rete o del server. */
    const val MAX_BACKOFF_MS = 60_000L

    fun count(size: Long, partSize: Long): Int = if (size <= 0 || partSize <= 0) 0 else ((size + partSize - 1) / partSize).toInt()

    /** Dove comincia il pezzo [index] e quanto è lungo (l'ultimo è più corto). */
    fun part(index: Int, size: Long, partSize: Long): Pair<Long, Int> {
        val offset = index * partSize
        return offset to minOf(partSize, size - offset).toInt()
    }

    /** Quanti byte fanno i pezzi [parts] di un file grande [size]. */
    fun bytesOf(parts: Set<Int>, size: Long, partSize: Long): Long = parts.sumOf { part(it, size, partSize).second.toLong() }

    fun parallel(value: Int): Int = value.coerceIn(MIN_PARALLEL, MAX_PARALLEL)

    const val PARALLEL_MENU = "Pezzi insieme per i file"

    fun parallelMenu(value: Int): String = "$PARALLEL_MENU: $value…"

    fun parallelText(value: Int): String =
        if (value == 1) "I file viaggiano un pezzo alla volta." else "I file viaggiano $value pezzi alla volta."

    /** Attese crescenti: 1, 2, 4, 8… secondi, mai più di un minuto. */
    fun backoffMs(attempt: Int): Long = if (attempt >= 7) MAX_BACKOFF_MS else minOf(MAX_BACKOFF_MS, 1000L shl (attempt - 1).coerceAtLeast(0))

    fun sha256(bytes: ByteArray, length: Int = bytes.size): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(bytes, 0, length)
        return hex(md.digest())
    }

    fun hex(digest: ByteArray): String = digest.joinToString("") { "%02x".format(it) }

    /**
     * Il server è più vecchio di rdpm-sync 1.4.0 e la rotta nuova non c'è: 405, o 404 senza il codice d'errore del
     * contratto (un 404 «vero», per esempio `recipient_not_found` o `not_found`, ha sempre il suo codice).
     */
    fun oldServer(e: Throwable): Boolean = e is SyncServerException && (e.status == 405 || (e.status == 404 && e.code == "error"))

    /** Rete assente, server spento o in difficoltà, pezzo arrivato rovinato: si riprova da soli. */
    fun retryable(e: Throwable): Boolean = when (e) {
        is SyncUnreachableException -> true
        is SyncServerException -> e.code == "part_corrupt" || (e.status >= 500 && e.status != 501 && e.status != 507)
        else -> false
    }

    /** I pezzi fatti in poche parole («0-5,7,9-12»): restano corti anche per un file molto grande. */
    fun encode(parts: Set<Int>): String {
        if (parts.isEmpty()) return ""
        val sorted = parts.sorted()
        val out = StringBuilder()
        var start = sorted[0]
        var prev = start
        fun flush() {
            if (out.isNotEmpty()) out.append(',')
            out.append(start)
            if (prev != start) out.append('-').append(prev)
        }
        for (i in 1 until sorted.size) {
            val n = sorted[i]
            if (n == prev + 1) {
                prev = n
                continue
            }
            flush()
            start = n
            prev = n
        }
        flush()
        return out.toString()
    }

    fun decode(text: String): Set<Int> {
        val out = mutableSetOf<Int>()
        for (piece in text.split(',')) {
            val p = piece.trim()
            if (p.isEmpty()) continue
            val dash = p.indexOf('-')
            if (dash < 0) {
                p.toIntOrNull()?.let { out += it }
            } else {
                val a = p.substring(0, dash).toIntOrNull() ?: continue
                val b = p.substring(dash + 1).toIntOrNull() ?: continue
                if (b >= a) for (i in a..b) out += i
            }
        }
        return out
    }

    private val it = Locale.ITALY

    /** «3,2 MB/s» (niente se non si sa ancora). */
    fun speedText(bytesPerSecond: Long): String = if (bytesPerSecond <= 0) "" else FileModel.formatSize(bytesPerSecond) + "/s"

    /** «mancano 2 min», «mancano 40 s», «mancano 1 h 5 min». */
    fun leftText(seconds: Long): String = when {
        seconds < 60 -> "mancano ${seconds.coerceAtLeast(1)} s"
        seconds < 3600 -> "mancano ${(seconds + 30) / 60} min"
        else -> {
            val h = seconds / 3600
            val m = (seconds % 3600) / 60
            if (m == 0L) "mancano $h h" else "mancano $h h $m min"
        }
    }

    /** La percentuale senza decimali, o con uno sotto il 10% di un file grande («0,4%»). */
    fun percentText(done: Long, total: Long): String {
        if (total <= 0) return ""
        val pct = done * 100.0 / total
        return if (pct < 10 && pct > 0) DecimalFormat("0.#", DecimalFormatSymbols(it)).format(pct) + "%" else "${pct.toInt()}%"
    }
}

/** Il file da inviare, letto a pezzi. */
interface UploadSource : Closeable {
    val size: Long

    /** La data di modifica (millisecondi), se il fornitore la dice: serve a capire se il file è cambiato. */
    val modified: Long?

    /** Vero se si può leggere a qualunque posizione: allora i pezzi vanno in parallelo; falso: uno alla volta, in ordine. */
    val parallel: Boolean

    /** Legge [length] byte a partire da [offset]. @throws FileChangedException se il file finisce prima. */
    fun read(offset: Long, length: Int): ByteArray

    /** Il file intero dall'inizio (per il server vecchio, che lo prende in un'unica richiesta). */
    fun openStream(): InputStream
}

/** Un file letto a posizione (FileChannel): pezzi in parallelo. */
class ChannelSource(
    private val channel: FileChannel,
    override val size: Long,
    override val modified: Long?,
    private val stream: () -> InputStream,
    private val onClose: () -> Unit = {},
) : UploadSource {
    override val parallel: Boolean get() = true

    override fun read(offset: Long, length: Int): ByteArray {
        val out = ByteArray(length)
        val buf = ByteBuffer.wrap(out)
        var pos = offset
        while (buf.hasRemaining()) {
            val n = channel.read(buf, pos)
            if (n < 0) throw FileChangedException()
            pos += n
        }
        return out
    }

    override fun openStream(): InputStream = stream()

    override fun close() {
        runCatching { channel.close() }
        onClose()
    }
}

/**
 * Un file che si legge solo dall'inizio alla fine (un flusso): un pezzo alla volta, in ordine. Per arrivare a un
 * pezzo si saltano i byte prima; per tornare indietro si riapre il flusso.
 */
class StreamSource(
    override val size: Long,
    override val modified: Long?,
    private val open: () -> InputStream,
) : UploadSource {
    private var input: InputStream? = null
    private var position = 0L

    override val parallel: Boolean get() = false

    @Synchronized
    override fun read(offset: Long, length: Int): ByteArray {
        var s = input
        if (s == null || offset < position) {
            runCatching { s?.close() }
            s = open()
            input = s
            position = 0
        }
        skipFully(s, offset - position)
        position = offset
        val out = ByteArray(length)
        var done = 0
        while (done < length) {
            val n = s.read(out, done, length - done)
            if (n < 0) throw FileChangedException()
            done += n
        }
        position = offset + length
        return out
    }

    private fun skipFully(s: InputStream, count: Long) {
        var left = count
        val scratch = ByteArray(64 * 1024)
        while (left > 0) {
            val skipped = s.skip(left)
            if (skipped > 0) {
                left -= skipped
                continue
            }
            // skip() può fermarsi senza dire perché: si legge.
            val n = s.read(scratch, 0, minOf(scratch.size.toLong(), left).toInt())
            if (n < 0) throw FileChangedException()
            left -= n
        }
    }

    override fun openStream(): InputStream = open()

    @Synchronized
    override fun close() {
        runCatching { input?.close() }
        input = null
    }
}

/** Il file in arrivo, scritto a pezzi al loro posto. */
interface DownloadTarget : Closeable {
    /** Scrive [length] byte di [bytes] a [position]. Si può chiamare da più pezzi insieme. */
    fun write(position: Long, bytes: ByteArray, length: Int)

    /** L'impronta SHA-256 (esadecimale) dei primi [size] byte. */
    fun sha256(size: Long): String

    /** Il file è giusto: prende il nome vero e diventa visibile. Restituisce dove è finito, in parole. */
    fun finish(): String
}

/** Un file in arrivo scritto con un FileChannel (il file del telefono, o uno temporaneo nelle prove). */
class ChannelTarget(
    private val writer: FileChannel,
    private val reader: FileChannel,
    private val onFinish: () -> String,
    private val onClose: () -> Unit = {},
) : DownloadTarget {
    override fun write(position: Long, bytes: ByteArray, length: Int) {
        val buf = ByteBuffer.wrap(bytes, 0, length)
        var pos = position
        while (buf.hasRemaining()) pos += writer.write(buf, pos)
    }

    override fun sha256(size: Long): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteBuffer.allocate(256 * 1024)
        var pos = 0L
        while (pos < size) {
            buf.clear()
            if (size - pos < buf.capacity()) buf.limit((size - pos).toInt())
            val n = reader.read(buf, pos)
            if (n < 0) throw EOFException("Il file in arrivo è più corto del previsto.")
            md.update(buf.array(), 0, n)
            pos += n
        }
        return FileParts.hex(md.digest())
    }

    override fun finish(): String {
        runCatching { writer.force(true) }
        return onFinish()
    }

    override fun close() {
        runCatching { writer.close() }
        runCatching { reader.close() }
        onClose()
    }
}

/** Il corpo di un pezzo già letto, con l'avanzamento in byte. */
class BytesBody(private val bytes: ByteArray, private val progress: (Long) -> Unit = {}) : RequestBody() {
    override fun contentType(): MediaType = OCTET

    override fun contentLength(): Long = bytes.size.toLong()

    override fun writeTo(sink: BufferedSink) {
        var done = 0
        while (done < bytes.size) {
            val n = minOf(64 * 1024, bytes.size - done)
            sink.write(bytes, done, n)
            done += n
            progress(done.toLong())
        }
    }

    private companion object {
        val OCTET: MediaType = "application/octet-stream".toMediaType()
    }
}
