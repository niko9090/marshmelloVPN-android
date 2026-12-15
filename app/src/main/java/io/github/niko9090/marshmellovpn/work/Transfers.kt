package io.github.niko9090.marshmellovpn.work

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import io.github.niko9090.marshmellovpn.core.AccountSession
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.Inbox
import io.github.niko9090.marshmellovpn.core.IncomingFile
import io.github.niko9090.marshmellovpn.core.OpenedTarget
import io.github.niko9090.marshmellovpn.core.ReceiveDialogs
import io.github.niko9090.marshmellovpn.core.ReceiveUi
import io.github.niko9090.marshmellovpn.core.ReceivedTexts
import io.github.niko9090.marshmellovpn.core.RemoteUpdate
import io.github.niko9090.marshmellovpn.core.RemoteUpdateEntry
import io.github.niko9090.marshmellovpn.core.RemoteUpdateStatus
import io.github.niko9090.marshmellovpn.core.TransferEngine
import io.github.niko9090.marshmellovpn.core.TransferEvent
import io.github.niko9090.marshmellovpn.core.TransferPlatform
import io.github.niko9090.marshmellovpn.core.TransferRecord
import io.github.niko9090.marshmellovpn.core.TransferView
import io.github.niko9090.marshmellovpn.core.UpdatePhase
import io.github.niko9090.marshmellovpn.core.UploadSource
import io.github.niko9090.marshmellovpn.core.VpnTextMessage
import io.github.niko9090.marshmellovpn.data.PendingFile
import io.github.niko9090.marshmellovpn.data.PendingText
import io.github.niko9090.marshmellovpn.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.Collections

/**
 * File e testi fra il telefono e i PC, passando dal server: in arrivo (li controlla il [Poller]: ogni 5 secondi con
 * l'app davanti, ogni 30 dietro) e in partenza. I testi arrivano da soli e restano nella chat «Messaggi ricevuti»
 * (come su Windows); i file si salvano da soli in Download/marshmelloVPN, senza nessuna domanda ([Inbox]), e alla fine
 * c'è solo l'avviso «Ricevuto «nome» da PC», che toccato apre il file. I file viaggiano a pezzi, con pausa e ripresa,
 * nel [TransferEngine]; finché qualcosa viaggia il [TransferService] tiene viva l'app, e con l'app chiusa la sveglia
 * il lavoro in sottofondo ([InboxJob]). Le funzioni che chiamano il server sono bloccanti.
 */
class Transfers(
    private val context: Context,
    private val store: Store,
    private val session: AccountSession,
    private val notifications: Notifications,
    /** Dove girano i trasferimenti (quello dell'app, che vive quanto il processo). */
    private val scope: CoroutineScope,
) {
    private val platform = object : TransferPlatform {
        override fun me(): String? = this@Transfers.me()
        override fun parallel(): Int = store.parallelParts
        override fun load(): List<TransferRecord> = store.transferRecords()
        override fun save(records: List<TransferRecord>) = store.saveTransferRecords(records)
        override fun openSource(record: TransferRecord): UploadSource = Downloads.openSource(context, Uri.parse(record.source))
        override fun openTarget(record: TransferRecord): OpenedTarget = Downloads.openTarget(context, record)
        override fun discardTarget(record: TransferRecord) = Downloads.discardTarget(context, record)
    }

    /** Il motore dei file a pezzi (invio e ricezione). */
    private val engine = TransferEngine(session, platform, scope, onEvent = { onEvent(it) })

    /** L'elenco «Trasferimenti». */
    val views: StateFlow<List<TransferView>> = engine.views

    private val _texts = MutableStateFlow(tidy(store.pendingTexts()))
    val texts: StateFlow<List<PendingText>> = _texts.asStateFlow()

    /** Mai due volte lo stesso testo (la chat usa l'id come chiave) e mai oltre i limiti di [ReceivedTexts]. */
    private fun tidy(list: List<PendingText>): List<PendingText> =
        ReceivedTexts.trim(list.distinctBy { it.id }, System.currentTimeMillis()) { it.receivedEpochMs }

    /** Fino a quando i testi sono già stati visti (la chat è stata aperta): quelli arrivati dopo sono «nuovi». */
    private val _textsSeenUpTo = MutableStateFlow(store.textsSeenUpToMs)
    val textsSeenUpTo: StateFlow<Long> = _textsSeenUpTo.asStateFlow()

    /** I file fermi: non salvati dopo un errore (si riprova da soli; «Riprova» e «Rifiuta» non sono obbligatori). */
    private val _files = MutableStateFlow(store.pendingFiles())
    val files: StateFlow<List<PendingFile>> = _files.asStateFlow()

    /** Frasi da mostrare una volta nell'app, se è aperta («File ricevuto da …»). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val busy: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    /** Gli avvisi della ricezione: la notifica alla fine, l'elenco dei file fermi, le frasi per l'app. Mai domande. */
    private val receiveUi = object : ReceiveUi {
        override fun saved(file: IncomingFile, where: String, open: String) = notifications.fileReceived(file.pending(), where, open)

        override fun stuck(file: IncomingFile, why: String) = notifications.fileWaiting(file.pending(), why)

        override fun forget(id: String) = notifications.cancelFile(id)

        override fun say(text: String) {
            _notices.tryEmit(text)
        }

        override fun waiting(files: List<IncomingFile>) = updateFiles { files.map { it.pending() } }
    }

    /** I file in arrivo: si ricevono da soli, senza domande. */
    private val inbox = Inbox(
        engine,
        rejectOnServer = { f ->
            val me = me() ?: throw IllegalStateException("Serve l'accesso all'account.")
            session.call { c, t -> c.reject(t, me, f) }
        },
        ui = receiveUi,
        dialogs = ReceiveDialogs.NONE,
        now = SystemClock::elapsedRealtime,
        waiting = store.pendingFiles().map { it.incoming() },
    )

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
        // I file: ognuno si riceve da solo, senza domande.
        inbox.sync(Inbox.files(all))
    }

    /** Qualcosa sta arrivando adesso (non in pausa): il lavoro in sottofondo aspetta che finisca. */
    fun receivingNow(): Boolean = engine.views.value.any { !it.outgoing && !it.paused }

    /** All'avvio dell'app: riprendono i trasferimenti lasciati a metà e si segue la notifica. */
    fun start() {
        engine.restore()
        scope.launch { followNotification() }
    }

    /**
     * La notifica e il servizio in primo piano seguono l'elenco: acceso finché qualcosa viaggia, poi una notifica
     * normale con «Riprendi» se resta qualcosa in pausa, o niente. Al massimo un aggiornamento al secondo.
     */
    private suspend fun followNotification() {
        var lastStartFail = 0L
        engine.views.collect { list ->
            val active = list.any { !it.paused }
            when {
                active -> {
                    val now = SystemClock.elapsedRealtime()
                    if (!TransferService.running && (lastStartFail == 0L || now - lastStartFail > 30_000)) {
                        lastStartFail = if (TransferService.start(context)) 0L else now
                    }
                    notifications.postTransfers(list, ongoing = true)
                }
                list.isNotEmpty() -> {
                    if (TransferService.running) {
                        TransferService.stop(context)
                        delay(300)
                    }
                    notifications.postTransfers(list, ongoing = false)
                }
                else -> {
                    if (TransferService.running) {
                        TransferService.stop(context)
                        delay(300)
                    }
                    notifications.cancelTransfers()
                }
            }
            delay(1000)
        }
    }

    /** Com'è finito un trasferimento: le ricezioni le segue [Inbox], qui restano gli invii e le frasi. */
    private fun onEvent(e: TransferEvent) {
        if (inbox.onEvent(e)) return
        when (e) {
            is TransferEvent.Sent -> {
                release(e.record)
                _notices.tryEmit(FileModel.sentText(e.record.peer, e.record.name))
            }
            is TransferEvent.Received, is TransferEvent.Gone -> Unit
            is TransferEvent.Failed -> {
                release(e.record)
                _notices.tryEmit(e.message)
            }
            is TransferEvent.Cancelled -> {
                release(e.record)
                _notices.tryEmit("Invio di «${e.record.name}» annullato.")
            }
            is TransferEvent.Note -> _notices.tryEmit(e.message)
        }
    }

    private fun IncomingFile.pending() = PendingFile(id, from, fileName, size)

    private fun PendingFile.incoming() = IncomingFile(id, from, fileName, size, null)

    /** Il permesso di leggere il file inviato non serve più. */
    private fun release(r: TransferRecord) {
        if (r.source.isEmpty()) return
        runCatching { context.contentResolver.releasePersistableUriPermission(Uri.parse(r.source), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    fun pause(key: String) = engine.pause(key)

    fun resume(key: String) = engine.resume(key)

    fun cancel(key: String) = engine.cancel(key)

    fun pauseAll() = engine.pauseAll()

    fun resumeAll() = engine.resumeAll()

    /** Android chiude il lavoro di fondo: tutto si ferma e riparte alla prossima apertura dell'app. */
    fun holdAll(why: String) = engine.holdAll(why)

    fun findFile(id: String): PendingFile? = _files.value.firstOrNull { it.id == id }

    fun findText(id: String): PendingText? = _texts.value.firstOrNull { it.id == id }

    /**
     * «Riprova» su un file fermo (non obbligatorio: si riprova anche da solo): parte subito la ricezione a pezzi, che
     * finisce in Download/marshmelloVPN e si vede in «Trasferimenti». Restituisce il messaggio per l'utente.
     */
    fun accept(id: String): String {
        me() ?: return "Serve l'accesso all'account per ricevere file."
        val f = findFile(id) ?: return "Il file non è più disponibile sul server."
        if (!inbox.retry(f.incoming())) return "Sto già ricevendo «${f.fileName}»."
        return "Ricevo «${f.fileName}»: lo vedi in «Trasferimenti»."
    }

    /**
     * «Rifiuta» (non obbligatorio): un file fermo si rifiuta sul server; una ricezione in corso si ferma, via il file a
     * metà, e poi si rifiuta ([Inbox]). Restituisce il messaggio per l'utente.
     */
    fun reject(id: String): String {
        me() ?: return "Serve l'accesso all'account."
        val running = engine.views.value.firstOrNull { !it.outgoing && it.serverId == id }
        if (running != null) {
            engine.cancel(running.key)
            return "Rifiuto «${running.name}»."
        }
        val f = findFile(id)
        return inbox.reject(f?.incoming() ?: IncomingFile(id, "", "", 0, null))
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

    /**
     * Invia i file scelti (o condivisi da un'altra app) al PC [to]: ognuno diventa un trasferimento a pezzi, senza
     * limite di grandezza, visibile in «Trasferimenti». Restituisce il messaggio per l'utente. Bloccante (legge nomi e
     * grandezze dal fornitore dei file).
     */
    fun sendFiles(to: String, uris: List<Uri>): String {
        me() ?: return "Serve l'accesso all'account per inviare file."
        val names = uris.map { uri ->
            // Con il permesso tenuto, l'invio riprende anche dopo un riavvio (se il fornitore lo concede).
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val name = FileModel.safeLocalName(Downloads.displayName(context, uri))
            engine.send(to, name, uri.toString(), Downloads.size(context, uri))
            name
        }
        return if (names.size == 1) "Invio «${names[0]}» a $to: lo vedi in «Trasferimenti»." else "Invio ${names.size} file a $to: li vedi in «Trasferimenti»."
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
        inbox.clear()
        engine.clear()
        // Anche sul disco: i messaggi di un account non devono ricomparire dopo un cambio di account.
        updateTexts { emptyList() }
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
