package io.github.niko9090.marshmellovpn.work

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import io.github.niko9090.marshmellovpn.core.AccountSession
import io.github.niko9090.marshmellovpn.core.AutoReceive
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.IncomingFile
import io.github.niko9090.marshmellovpn.core.ReceivedTexts
import io.github.niko9090.marshmellovpn.core.RemoteUpdate
import io.github.niko9090.marshmellovpn.core.RemoteUpdateEntry
import io.github.niko9090.marshmellovpn.core.RemoteUpdateStatus
import io.github.niko9090.marshmellovpn.core.UpdatePhase
import io.github.niko9090.marshmellovpn.core.StreamBody
import io.github.niko9090.marshmellovpn.core.SyncServerException
import io.github.niko9090.marshmellovpn.core.SyncUnreachableException
import io.github.niko9090.marshmellovpn.core.VpnTextMessage
import io.github.niko9090.marshmellovpn.data.PendingFile
import io.github.niko9090.marshmellovpn.data.PendingText
import io.github.niko9090.marshmellovpn.data.Store
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Avanzamento di un trasferimento: quale file (1 di N), byte fatti e totali. */
data class TransferProgress(val title: String, val done: Long, val total: Long) {
    val fraction: Float get() = if (total > 0) (done.toFloat() / total).coerceIn(0f, 1f) else 0f
}

/**
 * File e testi fra il telefono e i PC, passando dal server: in arrivo (li controlla il [Poller]: ogni 5 secondi con
 * l'app davanti, ogni 30 dietro) e in partenza. I testi arrivano da soli e restano nella chat «Messaggi ricevuti»
 * (come su Windows); anche i file si salvano da soli in Download/marshmelloVPN, senza «Accetta», a meno che l'utente
 * non abbia scelto «Chiedi prima di salvare i file in arrivo». Bloccante.
 */
class Transfers(
    private val context: Context,
    private val store: Store,
    private val session: AccountSession,
    private val notifications: Notifications,
    /** Dove girano i salvataggi automatici: fuori dal giro del [Poller], che non deve aspettare un file grande. */
    private val background: (() -> Unit) -> Unit = { it() },
) {
    private val _texts = MutableStateFlow(tidy(store.pendingTexts()))
    val texts: StateFlow<List<PendingText>> = _texts.asStateFlow()

    /** Mai due volte lo stesso testo (la chat usa l'id come chiave) e mai oltre i limiti di [ReceivedTexts]. */
    private fun tidy(list: List<PendingText>): List<PendingText> =
        ReceivedTexts.trim(list.distinctBy { it.id }, System.currentTimeMillis()) { it.receivedEpochMs }

    /** Fino a quando i testi sono già stati visti (la chat è stata aperta): quelli arrivati dopo sono «nuovi». */
    private val _textsSeenUpTo = MutableStateFlow(store.textsSeenUpToMs)
    val textsSeenUpTo: StateFlow<Long> = _textsSeenUpTo.asStateFlow()

    /** I file che aspettano una risposta: tutti con «Chiedi prima», altrimenti solo quelli non ancora salvati. */
    private val _files = MutableStateFlow(store.pendingFiles())
    val files: StateFlow<List<PendingFile>> = _files.asStateFlow()

    /** Il file che si sta salvando da solo (null: nessuno). */
    private val _receiving = MutableStateFlow<TransferProgress?>(null)
    val receiving: StateFlow<TransferProgress?> = _receiving.asStateFlow()

    /** Frasi da mostrare una volta nell'app, se è aperta («File ricevuto da …»). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val busy: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** I salvataggi automatici andati male, per file: quante volte e quando (vedi [AutoReceive]). */
    private val attempts = ConcurrentHashMap<String, AutoReceive.Attempt>()
    private val savingAlone = AtomicBoolean(false)

    private val _remoteUpdates = MutableStateFlow<Map<String, RemoteUpdateEntry>>(emptyMap())

    /** A che punto sono gli aggiornamenti chiesti da qui agli altri dispositivi (chiave: nome del dispositivo, minuscolo). */
    val remoteUpdates: StateFlow<Map<String, RemoteUpdateEntry>> = _remoteUpdates.asStateFlow()

    fun requested(device: String, name: String) {
        _remoteUpdates.value = _remoteUpdates.value + (device.lowercase() to RemoteUpdateEntry(name, 0, RemoteUpdate.REQUESTED_LINE, final = false, failed = false))
    }

    fun forgetUpdate(device: String) {
        _remoteUpdates.value = _remoteUpdates.value - device.lowercase()
    }

    private fun report(from: String, s: RemoteUpdateStatus) {
        val name = _remoteUpdates.value[from.lowercase()]?.name ?: from
        _remoteUpdates.value = _remoteUpdates.value + (from.lowercase() to RemoteUpdateEntry(
            name, RemoteUpdate.overall(s), RemoteUpdate.statusLine(s), RemoteUpdate.isFinal(s.phase), s.phase == UpdatePhase.ERRORE,
        ))
    }

    /** Un passo dell'aggiornamento a chi l'ha chiesto; vero se è partito. */
    fun sendStatus(to: String, body: ByteArray): Boolean {
        val me = me() ?: return false
        return try {
            session.call { c, t -> c.sendBytes(t, me, to, RemoteUpdate.STATUS_FILE_NAME, body) }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Un altro dispositivo ha chiesto «Aggiorna marshmelloVPN» (lo collega [AppGraph] all'aggiornamento). */
    @Volatile var onUpdateCommand: (from: String) -> Unit = {}

    /** Il nome di questo telefono nell'account. */
    fun myName(): String = me() ?: ""

    /** «Aggiorna marshmelloVPN» a un altro dispositivo dell'account. Restituisce il messaggio di errore, o null se è partito. */
    fun sendUpdateCommand(to: String): String? {
        val me = me() ?: return "Serve l'accesso all'account."
        return try {
            session.call { c, t -> c.sendBytes(t, me, to, RemoteUpdate.FILE_NAME, RemoteUpdate.body(me)) }
            null
        } catch (e: Exception) {
            FileModel.sendError(e)
        }
    }

    /** Un testo a un dispositivo dell'account senza messaggi per l'utente (l'esito di un aggiornamento); vero se è partito. */
    fun sendQuietText(to: String, text: String): Boolean {
        val me = me() ?: return false
        return try {
            session.call { c, t -> c.sendBytes(t, me, to, VpnTextMessage.FILE_NAME, VpnTextMessage.encode(text)) }
            true
        } catch (_: Exception) {
            false
        }
    }

    /** Il nome del telefono nella VPN (serve al server per sapere chi siamo), se c'è un account. */
    private fun me(): String? = store.profile?.takeIf { !it.manual && store.signedIn }?.deviceName?.takeIf { it.isNotEmpty() }

    val available: Boolean get() = me() != null

    /** Guarda cosa è arrivato: scarica i testi, salva (o annuncia) i file nuovi, dimentica quelli spariti dal server. */
    fun check() {
        val me = me() ?: return
        val all = session.call { c, t -> c.listIncoming(t, me) }
        // «Aggiorna marshmelloVPN» da un altro dispositivo: si ritira dal server (così non torna) e si passa all'aggiornamento
        for (f in all.filter { RemoteUpdate.isControl(it) }) {
            if (!busy.add(f.id)) continue
            try {
                val body = session.call { c, t -> c.acceptBytes(t, me, f) }
                if (RemoteUpdate.isStatus(f)) {
                    RemoteUpdate.parseStatus(body.toString(Charsets.UTF_8))?.let { report(f.from, it) }
                } else {
                    onUpdateCommand(f.from)
                }
            } catch (_: Exception) {
                // Riprovo al prossimo giro.
            } finally {
                busy.remove(f.id)
            }
        }
        val list = all.filter { !RemoteUpdate.isControl(it) }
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
        val ids = onServer.map { it.id }.toSet()
        val before = _files.value.associateBy { it.id }
        for (old in before.values) if (old.id !in ids) notifications.cancelFile(old.id)
        attempts.keys.retainAll(ids)
        if (store.askBeforeSaving) {
            for (f in onServer) if (f.id !in before) notifications.incomingFile(f)
            updateFiles { onServer }
            return
        }
        // Senza «Accetta»: in elenco restano solo i file che non sono riuscito a salvare da solo.
        updateFiles { onServer.filter { attempts.containsKey(it.id) } }
        val now = SystemClock.elapsedRealtime()
        val todo = onServer.filter { it.id !in busy && AutoReceive.shouldTry(attempts[it.id], now) }
        if (todo.isEmpty() || !savingAlone.compareAndSet(false, true)) return
        background {
            try {
                for (f in todo) saveAlone(me, f)
            } finally {
                savingAlone.set(false)
            }
        }
    }

    /** Salva un file in arrivo senza chiedere. Se non riesce resta sul server: si riprova, poi lo si lascia all'utente. */
    private fun saveAlone(me: String, f: PendingFile) {
        if (!busy.add(f.id)) return
        val title = "Ricevo «${f.fileName}» da ${f.from}"
        try {
            _receiving.value = TransferProgress(title, 0, f.size)
            val where = download(me, f) { done ->
                val next = TransferProgress(title, done, f.size)
                val old = _receiving.value
                if (old == null || (next.fraction * 100).toInt() != (old.fraction * 100).toInt()) _receiving.value = next
            }
            attempts.remove(f.id)
            updateFiles { list -> list.filter { it.id != f.id } }
            notifications.fileReceived(f, where)
            _notices.tryEmit(FileModel.receivedText(f.from, where))
        } catch (e: Exception) {
            if (e is SyncServerException && e.status == 404) {
                // Non c'è più sul server (scaduto, o già ritirato): niente da salvare.
                attempts.remove(f.id)
                updateFiles { list -> list.filter { it.id != f.id } }
                notifications.cancelFile(f.id)
            } else {
                val attempt = AutoReceive.failed(attempts[f.id], SystemClock.elapsedRealtime())
                attempts[f.id] = attempt
                updateFiles { list -> if (list.any { it.id == f.id }) list else list + f }
                if (AutoReceive.gaveUp(attempt)) notifications.fileWaiting(f, FileModel.receiveError(e))
            }
        } finally {
            busy.remove(f.id)
            _receiving.value = null
        }
    }

    /** Scarica [f] in Download/marshmelloVPN e dice dove è finito. */
    private fun download(me: String, f: PendingFile, progress: (Long) -> Unit): String {
        var where = ""
        session.call { c, t ->
            c.accept(t, me, IncomingFile(f.id, f.from, f.fileName, f.size, null)) { input ->
                val (path, written) = Downloads.save(context, f.fileName, input, progress)
                where = path
                written
            }
        }
        return where
    }

    fun findFile(id: String): PendingFile? = _files.value.firstOrNull { it.id == id }

    fun findText(id: String): PendingText? = _texts.value.firstOrNull { it.id == id }

    /** Accetta un file (o riprova a salvarlo): finisce in Download/marshmelloVPN. Restituisce il messaggio per l'utente. */
    fun accept(id: String, progress: (TransferProgress) -> Unit): String {
        val me = me() ?: return "Serve l'accesso all'account per ricevere file."
        val f = findFile(id) ?: return "Il file non è più disponibile sul server."
        if (!busy.add(id)) return "Sto già scaricando «${f.fileName}»."
        notifications.cancelFile(id)
        return try {
            val title = "Ricevo «${f.fileName}»"
            val where = download(me, f) { progress(TransferProgress(title, it, f.size)) }
            attempts.remove(id)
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
            attempts.remove(id)
            updateFiles { list -> list.filter { it.id != id } }
            "File rifiutato."
        } catch (e: Exception) {
            if (e is SyncServerException && e.status == 404) {
                attempts.remove(id)
                updateFiles { list -> list.filter { it.id != id } }
                "File rifiutato."
            } else FileModel.receiveError(e)
        }
    }

    /** Il testo è stato copiato dalla notifica: la notifica se ne va, il testo resta nella chat. */
    fun seenText(id: String) = notifications.cancelText(id)

    /** La chat è stata aperta: le notifiche dei testi se ne vanno e non c'è più niente di «nuovo». */
    fun seenAllTexts() {
        val list = _texts.value
        list.forEach { notifications.cancelText(it.id) }
        val upTo = maxOf(System.currentTimeMillis(), list.maxOfOrNull { it.receivedEpochMs } ?: 0L)
        if (upTo != _textsSeenUpTo.value) {
            store.textsSeenUpToMs = upTo
            _textsSeenUpTo.value = upTo
        }
    }

    /** Toglie un testo dalla chat. */
    fun removeText(id: String) {
        notifications.cancelText(id)
        updateTexts { list -> list.filter { it.id != id } }
    }

    /** «Svuota»: toglie tutti i testi ricevuti da questo telefono. */
    fun clearTexts() {
        _texts.value.forEach { notifications.cancelText(it.id) }
        updateTexts { emptyList() }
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
        attempts.clear()
        // Anche sul disco: i messaggi di un account non devono ricomparire dopo un cambio di account.
        updateTexts { emptyList() }
        updateFiles { emptyList() }
    }

    @Synchronized
    private fun updateTexts(change: (List<PendingText>) -> List<PendingText>) {
        val next = tidy(change(_texts.value))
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
