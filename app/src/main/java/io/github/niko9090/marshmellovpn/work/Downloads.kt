package io.github.niko9090.marshmellovpn.work

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import io.github.niko9090.marshmellovpn.core.FileModel
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Dove finiscono i file ricevuti e come si leggono quelli da inviare. */
object Downloads {
    const val FOLDER = "marshmelloVPN"

    /**
     * Salva [input] in Download/marshmelloVPN (MediaStore da Android 10; prima nella cartella Download dell'app, che non
     * chiede permessi). Restituisce dove è finito, in parole, e quanti byte ha scritto.
     */
    fun save(context: Context, fileName: String, input: InputStream, progress: (Long) -> Unit): Pair<String, Long> {
        val name = FileModel.safeLocalName(fileName)
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) saveMediaStore(context, name, input, progress)
        else saveAppFolder(context, name, input, progress)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun saveMediaStore(context: Context, name: String, input: InputStream, progress: (Long) -> Unit): Pair<String, Long> {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/" + FOLDER)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Non riesco a creare il file in Download.")
        try {
            val written = resolver.openOutputStream(uri)?.use { copy(input, it, progress) } ?: throw IOException("Non riesco a scrivere in Download.")
            resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
            val shown = displayName(context, uri) ?: name
            return "Download/$FOLDER/$shown" to written
        } catch (e: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            throw e
        }
    }

    private fun saveAppFolder(context: Context, name: String, input: InputStream, progress: (Long) -> Unit): Pair<String, Long> {
        val dir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: File(context.filesDir, "Download"), FOLDER)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Non riesco a creare la cartella dei file ricevuti.")
        var target = File(dir, name)
        var n = 1
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        while (target.exists()) {
            target = File(dir, name.substring(0, dot) + " ($n)" + name.substring(dot))
            n++
        }
        try {
            val written = target.outputStream().use { copy(input, it, progress) }
            return target.absolutePath to written
        } catch (e: Exception) {
            target.delete()
            throw e
        }
    }

    private fun copy(input: InputStream, output: OutputStream, progress: (Long) -> Unit): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            output.write(buffer, 0, n)
            total += n
            progress(total)
        }
        return total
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
