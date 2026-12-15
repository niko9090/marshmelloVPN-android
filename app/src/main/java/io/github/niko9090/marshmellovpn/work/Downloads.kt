package io.github.niko9090.marshmellovpn.work

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import io.github.niko9090.marshmellovpn.core.ChannelSource
import io.github.niko9090.marshmellovpn.core.ChannelTarget
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.OpenedTarget
import io.github.niko9090.marshmellovpn.core.ReceiveFolder
import io.github.niko9090.marshmellovpn.core.StreamSource
import io.github.niko9090.marshmellovpn.core.TransferRecord
import io.github.niko9090.marshmellovpn.core.UploadSource
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile

/** Dove finiscono i file ricevuti e come si leggono quelli da inviare. */
object Downloads {
    // ---------- file in arrivo ----------

    /**
     * Apre il file in arrivo per [record], o ne crea uno nuovo se non c'è ancora (o è sparito). Da Android 10 è un file
     * direttamente in Download ([ReceiveFolder]), «in sospeso»: gli altri non lo vedono finché non è finito, e il nome lo
     * sceglie Android con le sue regole per i doppioni. Prima di Android 10 la cartella Download pubblica vuole il
     * permesso di scrivere nella memoria, che va chiesto con una finestra: il file è «<nome>.part» nella cartella
     * Download dell'app, rinominato alla fine. Un file a metà riprende dove era (anche in Download/marshmelloVPN).
     */
    fun openTarget(context: Context, record: TransferRecord): OpenedTarget =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) openMediaStore(context, record) else openAppFolder(context, record)

    /** Via il file a metà di [record]. */
    fun discardTarget(context: Context, record: TransferRecord) {
        if (record.target.isEmpty()) return
        if (record.target.startsWith("content:")) {
            runCatching { context.contentResolver.delete(Uri.parse(record.target), null, null) }
        } else {
            File(record.target).delete()
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun openMediaStore(context: Context, record: TransferRecord): OpenedTarget {
        val resolver = context.contentResolver
        if (record.target.startsWith("content:")) {
            val old = Uri.parse(record.target)
            val pfd = runCatching { resolver.openFileDescriptor(old, "rw") }.getOrNull()
            if (pfd != null) return OpenedTarget(mediaTarget(context, old, pfd), record.target, fresh = false)
            // Sparito (Android cancella i file in sospeso dopo una settimana): si ricomincia.
            runCatching { resolver.delete(old, null, null) }
        }
        val name = FileModel.safeLocalName(record.name)
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, ReceiveFolder.RELATIVE_PATH)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Non riesco a creare il file in Download.")
        val pfd = try {
            resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Non riesco a scrivere in Download.")
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e as? IOException ?: IOException(e.message, e)
        }
        return OpenedTarget(mediaTarget(context, uri, pfd), uri.toString(), fresh = true)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun mediaTarget(context: Context, uri: Uri, pfd: ParcelFileDescriptor): ChannelTarget {
        val resolver = context.contentResolver
        return ChannelTarget(
            writer = FileOutputStream(pfd.fileDescriptor).channel,
            reader = FileInputStream(pfd.fileDescriptor).channel,
            onFinish = {
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                if (resolver.update(uri, done, null, null) < 1) throw IOException("Non riesco a finire il file in Download.")
                ReceiveFolder.where(displayName(context, uri) ?: "")
            },
            onClose = { runCatching { pfd.close() } },
        )
    }

    private fun appFolder(context: Context): File {
        val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, ReceiveFolder.DOWNLOADS)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Non riesco a creare la cartella dei file ricevuti.")
        return dir
    }

    private fun openAppFolder(context: Context, record: TransferRecord): OpenedTarget {
        val dir = appFolder(context)
        val name = FileModel.safeLocalName(record.name)
        val old = record.target.takeIf { it.isNotEmpty() }?.let { File(it) }
        val part = if (old != null && old.isFile) old else unique(dir, "$name.part")
        val fresh = part != old
        val raf = RandomAccessFile(part, "rw")
        return OpenedTarget(
            ChannelTarget(
                writer = raf.channel,
                reader = raf.channel,
                onFinish = {
                    // Chiuso prima di dargli il nome vero: il file è finito e controllato.
                    runCatching { raf.close() }
                    val target = unique(dir, name)
                    if (!part.renameTo(target)) throw IOException("Non riesco a dare il nome al file ricevuto.")
                    target.absolutePath
                },
                onClose = { runCatching { raf.close() } },
            ),
            part.absolutePath,
            fresh,
        )
    }

    /** «nome.pdf», poi «nome (1).pdf», «nome (2).pdf»… finché non ce n'è uno libero (come prima). */
    private fun unique(dir: File, name: String): File {
        var target = File(dir, name)
        var n = 1
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        while (target.exists()) {
            target = File(dir, name.substring(0, dot) + " ($n)" + name.substring(dot))
            n++
        }
        return target
    }

    // ---------- file da inviare ----------

    /**
     * Il file da inviare. Se il fornitore lo dà come file vero (un descrittore con una grandezza) si legge a posizione e
     * i pezzi vanno in parallelo; se lo dà solo come flusso, i pezzi vanno in ordine, uno alla volta. Se non dice la
     * grandezza, la si conta leggendolo una volta. Bloccante.
     */
    fun openSource(context: Context, uri: Uri): UploadSource {
        val resolver = context.contentResolver
        val modified = modified(context, uri)
        val open: () -> InputStream = { resolver.openInputStream(uri) ?: throw IOException("Non riesco a leggere il file.") }
        val pfd = try {
            resolver.openFileDescriptor(uri, "r")
        } catch (e: java.io.FileNotFoundException) {
            throw e
        } catch (e: SecurityException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (pfd != null) {
            val stat = pfd.statSize
            if (stat >= 0) {
                val input = FileInputStream(pfd.fileDescriptor)
                return ChannelSource(input.channel, stat, modified, open) { runCatching { pfd.close() } }
            }
            runCatching { pfd.close() }
        }
        val declared = size(context, uri)
        val total = if (declared >= 0) declared else open().use { count(it) }
        return StreamSource(total, modified, open)
    }

    private fun count(input: InputStream): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) return total
            total += n
        }
    }

    /** La data di modifica del file (millisecondi), se il fornitore la dice. */
    private fun modified(context: Context, uri: Uri): Long? {
        val resolver = context.contentResolver
        fun column(name: String): Long? = try {
            resolver.query(uri, arrayOf(name), null, null, null)?.use { c ->
                val i = c.getColumnIndex(name)
                if (i >= 0 && c.moveToFirst() && !c.isNull(i)) c.getLong(i).takeIf { it > 0 } else null
            }
        } catch (_: Exception) {
            null
        }
        return column(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            ?: column(MediaStore.MediaColumns.DATE_MODIFIED)?.let { it * 1000 }
    }

    fun displayName(context: Context, uri: Uri): String? = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (_: Exception) {
        null
    } ?: uri.lastPathSegment?.substringAfterLast('/')

    /** La dimensione dichiarata dal fornitore del file, o -1 se non la dice. */
    fun size(context: Context, uri: Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
        } ?: -1L
    } catch (_: Exception) {
        -1L
    }
}
