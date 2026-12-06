package io.github.niko9090.marshmellovpn.work

import android.content.Context
import android.net.Uri
import io.github.niko9090.marshmellovpn.core.AccountSession
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.IncomingFile
import io.github.niko9090.marshmellovpn.core.StreamBody
import io.github.niko9090.marshmellovpn.core.SyncServerException
import io.github.niko9090.marshmellovpn.core.SyncUnreachableException
import io.github.niko9090.marshmellovpn.core.VpnTextMessage
import io.github.niko9090.marshmellovpn.data.PendingFile
import io.github.niko9090.marshmellovpn.data.PendingText
import io.github.niko9090.marshmellovpn.data.Store
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.Collections

/** Avanzamento di un trasferimento: quale file (1 di N), byte fatti e totali. */
data class TransferProgress(val title: String, val done: Long, val total: Long) {
    val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * File e testi fra il telefono e i PC, passando dal server: in arrivo (controllati ogni 30 secondi dal [Poller]) e in
 * partenza. I testi arrivano da soli (come su Windows); per i file si chiede «Accetta» o «Rifiuta». Bloccante.
 */
class Transfers(
    private val context: Context,
    private val store: Store,
    private val session: AccountSession,
    private val notifications: Notifications,
) {
    private val _texts = MutableStateFlow(store.pendingTexts())
    val texts: StateFlow<List<PendingText>> = _texts.asStateFlow()

    private val _files = MutableStateFlow(store.pendingFiles())
    val files: StateFlow<List<PendingFile>> = _files.asStateFlow()

    private val busy: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** Il nome del telefono nella VPN (serve al server per sapere chi siamo), se c'è un account. */
    private fun me(): String? = store.profile?.takeIf { !it.manual && store.signedIn }?.deviceName?.takeIf { it.isNotEmpty() }

    val available: Boolean get() = me() != null

    /** Guarda cosa è arrivato: scarica i testi, annuncia i file nuovi, dimentica quelli spariti dal server. */
    fun check() {
        val me = me() ?: return
        val list = session.call { c, t -> c.listIncoming(t, me) }
        val knownTexts = _texts.value.map { it.id }.toSet()
        for (f in list.filter { VpnTextMessage.isTextMessage(it) }) {
            if (f.id in knownTexts || !busy.add(f.id)) continue
            try {
                val text = VpnTextMessage.decode(session.call { c, t -> c.acceptBytes(t, me, f) })
                val pending = PendingText(f.id, f.from, text, System.currentTimeMillis())
                updateTexts { it + pending }
                notifications.incomingText(pending)
            } catch (_: Exception) {
                // Riprovo al prossimo giro.
            } finally {
                busy.remove(f.id)
            }
        }
        val onServer = list.filter { !VpnTextMessage.isTextMessage(it) }.map { PendingFile(it.id, it.from, it.fileName, it.size) }
        val before = _files.value.associateBy { it.id }
        for (f in onServer) if (f.id !in before) notifications.incomingFile(f)
        for (old in before.values) if (onServer.none { it.id == old.id }) notifications.cancelFile(old.id)
        updateFiles { onServer }
    }

    fun findFile(id: String): PendingFile? = _files.value.firstOrNull { it.id == id }

    fun findText(id: String): PendingText? = _texts.value.firstOrNull { it.id == id }

    /** Accetta un file: lo salva in Download/marshmelloVPN. Restituisce il messaggio per l'utente. */
    fun accept(id: String, progress: (TransferProgress) -> Unit): String {
        val me = me() ?: return "Serve l'accesso all'account per ricevere file."
        val f = findFile(id) ?: return "Il file non è più disponibile sul server."
        if (!busy.add(id)) return "Sto già scaricando «${f.fileName}»."
        notifications.cancelFile(id)
        return try {
            var where = ""
            val title = "Ricevo «${f.fileName}»"
            session.call { c, t ->
                c.accept(t, me, IncomingFile(f.id, f.from, f.fileName, f.size, null)) { input ->
                    val (path, written) = Downloads.save(context, f.fileName, input) { progress(TransferProgress(title, it, f.size)) }
                    where = path
                    written
                }
            }
            updateFiles { list -> list.filter { it.id != id } }
            FileModel.savedText(where)
        } catch (e: Exception) {
            if (e is SyncServerException && e.status == 404) updateFiles { list -> list.filter { it.id != id } }
            FileModel.receiveError(e)
        } finally {
            busy.remove(id)
        }
    }

    fun reject(id: String): String {
        val me = me() ?: return "Serve l'accesso all'account."
        val f = findFile(id)
        notifications.cancelFile(id)
        return try {
            session.call { c, t -> c.reject(t, me, IncomingFile(id, f?.from ?: "", f?.fileName ?: "", f?.size ?: 0, null)) }
            updateFiles { list -> list.filter { it.id != id } }
            "File rifiutato."
        } catch (e: Exception) {
            if (e is SyncServerException && e.status == 404) {
                updateFiles { list -> list.filter { it.id != id } }
                "File rifiutato."
            } else FileModel.receiveError(e)
        }
    }

    fun dismissText(id: String) {
        notifications.cancelText(id)
        updateTexts { list -> list.filter { it.id != id } }
    }

    /** Invia i file scelti (o condivisi da un'altra app) al PC [to]. Restituisce il messaggio per l'utente. */
    fun sendFiles(to: String, uris: List<Uri>, progress: (TransferProgress) -> Unit): String {
        val me = me() ?: return "Serve l'accesso all'account per inviare file."
        var sent = 0
        var lastName = ""
        for ((index, uri) in uris.withIndex()) {
            val name = FileModel.safeLocalName(Downloads.displayName(context, uri))
            val title = if (uris.size > 1) "Invio «$name» (${index + 1} di ${uris.size})" else "Invio «$name»"
            var temp: File? = null
            var total = -1L
            try {
                var size = Downloads.size(context, uri)
                var open: () -> java.io.InputStream = {
                    context.contentResolver.openInputStream(uri) ?: throw IOException("Non riesco a leggere «$name».")
                }
                if (size < 0) {
                    // Il fornitore non dice la dimensione: copio il file nella cache e invio la copia.
                    val copy = File.createTempFile("invio", ".bin", context.cacheDir)
                    temp = copy
                    open().use { input -> copy.outputStream().use { copyAtMost(input, it, MAX_CACHE_COPY) } }
                    size = copy.length()
                    open = { copy.inputStream() }
                }
                total = size
                session.call { c, t ->
                    c.sendFile(t, me, to, name, StreamBody(total, open) { progress(TransferProgress(title, it, total)) })
                }
                sent++
                lastName = name
            } catch (e: Exception) {
                val prefix = if (sent > 0) "$sent file inviati, poi: " else ""
                // Oltre il limite il server chiude subito la connessione mentre il telefono sta ancora inviando.
                val why = if (e is SyncUnreachableException && total > BIG_FILE) {
                    "il server ha chiuso la connessione durante l'invio: forse il file è troppo grande per il server " +
                        "(di solito il limite è 100 MB) oppure la connessione è caduta."
                } else {
                    FileModel.sendError(e)
                }
                return "$prefix«$name»: $why"
            } finally {
                temp?.delete()
            }
        }
        return if (sent == 1) FileModel.sentText(to, lastName) else FileModel.sentManyText(to, sent)
    }

    /** Invia un testo al PC [to] (arriva come «Testo da …» con «Copia negli appunti»). */
    fun sendText(to: String, text: String): String {
        val me = me() ?: return "Serve l'accesso all'account per inviare testi."
        val bytes = try {
            VpnTextMessage.encode(text)
        } catch (e: IllegalArgumentException) {
            return e.message ?: "Testo non valido."
        }
        return try {
            session.call { c, t -> c.sendBytes(t, me, to, VpnTextMessage.FILE_NAME, bytes) }
            VpnTextMessage.sentText(to)
        } catch (e: Exception) {
            FileModel.sendError(e)
        }
    }

    /** Dimentica tutto (uscita dall'account). */
    fun clear() {
        _texts.value.forEach { notifications.cancelText(it.id) }
        _files.value.forEach { notifications.cancelFile(it.id) }
        _texts.value = emptyList()
        _files.value = emptyList()
    }

    @Synchronized
    private fun updateTexts(change: (List<PendingText>) -> List<PendingText>) {
        val next = change(_texts.value)
        _texts.value = next
        store.savePendingTexts(next)
    }

    @Synchronized
    private fun updateFiles(change: (List<PendingFile>) -> List<PendingFile>) {
        val next = change(_files.value)
        _files.value = next
        store.savePendingFiles(next)
    }
}

/** Al massimo 1 GB copiato nella cache (quando il fornitore non dice la dimensione): il disco del telefono non si riempie. */
private const val MAX_CACHE_COPY = 1024L * 1024 * 1024
private const val BIG_FILE = 50L * 1024 * 1024

private fun copyAtMost(input: java.io.InputStream, output: java.io.OutputStream, limit: Long) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) return
        total += n
        if (total > limit) throw IOException("il file è più grande di 1 GB: troppo per inviarlo da qui.")
        output.write(buffer, 0, n)
    }
}
