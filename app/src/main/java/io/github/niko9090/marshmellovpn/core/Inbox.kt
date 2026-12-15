package io.github.niko9090.marshmellovpn.core

import java.util.concurrent.ConcurrentHashMap

/**
 * Gli avvisi della ricezione dei file: solo avvisi, mai una domanda. Il file si salva da solo appena è pronto sul
 * server e alla fine c'è un solo avviso ([saved]).
 */
interface ReceiveUi {
    /**
     * Il file è salvato: «Ricevuto «nome» da PC». [where] è dove sta, in parole; [open] è il file da aprire toccando
     * l'avviso (un URI «content:» o un percorso).
     */
    fun saved(file: IncomingFile, where: String, open: String)

    /** Il file non si salva e riprovare da soli non serve (per esempio arriva sempre rovinato): un avviso e basta. */
    fun stuck(file: IncomingFile, why: String)

    /** Il file non c'è più sul server, o è stato rifiutato: via il suo avviso. */
    fun forget(id: String)

    /** Una frase per l'app, se è aperta. */
    fun say(text: String)

    /** I file fermi (non salvati dopo un errore): restano in elenco, con «Riprova» e «Rifiuta» se l'utente vuole. */
    fun waiting(files: List<IncomingFile>)
}

/**
 * Le domande che la ricezione dei file non fa mai: accettare, scegliere la cartella, confermare. [Inbox] le ha a portata
 * di mano solo perché le prove possano controllarlo: lì una ricezione con una [ReceiveDialogs] che fa fallire la prova
 * a ogni chiamata deve arrivare fino in fondo. Nell'app c'è [NONE].
 */
interface ReceiveDialogs {
    fun askToSave(file: IncomingFile): Boolean

    fun chooseFolder(): String?

    fun confirm(text: String): Boolean

    companion object {
        /** Nell'app: nessuna domanda; se qualcuno la chiamasse, la risposta è quella di chi non chiede. */
        val NONE: ReceiveDialogs = object : ReceiveDialogs {
            override fun askToSave(file: IncomingFile): Boolean = true

            override fun chooseFolder(): String? = null

            override fun confirm(text: String): Boolean = true
        }
    }
}

/**
 * I file in arrivo, senza domande (come su Windows e Linux): ogni file nuovo sul server si riceve da solo nel
 * [TransferEngine], anche con l'app chiusa finché gira il processo (VPN accesa o lavoro in sottofondo). Alla fine un
 * avviso «Ricevuto «nome» da PC». Se non si salva si riprova da solo ([AutoReceive]), senza mai fermarsi ad aspettare
 * l'utente; solo un file che arriva sempre rovinato si ferma. Rifiutare resta possibile ([reject], e «Rifiuta» su una
 * ricezione in corso), mai obbligatorio.
 *
 * @param rejectOnServer rifiuta il file sul server (bloccante; 404 = già tolto, va bene)
 * @param now l'orologio per le attese fra un tentativo e l'altro (di solito `SystemClock.elapsedRealtime`)
 * @param waiting i file fermi salvati l'ultima volta
 */
class Inbox(
    private val engine: TransferEngine,
    private val rejectOnServer: (IncomingFile) -> Unit,
    private val ui: ReceiveUi,
    @Suppress("unused") private val dialogs: ReceiveDialogs,
    private val now: () -> Long,
    waiting: List<IncomingFile> = emptyList(),
) {
    /** I tentativi andati male, per file (vedi [AutoReceive]). */
    private val attempts = ConcurrentHashMap<String, AutoReceive.Attempt>()

    /** Rifiutati dall'utente: non si ricevono più finché il server li elenca (anche in un elenco letto prima del rifiuto). */
    private val rejected: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Rifiuti che il server non ha ancora avuto (non rispondeva): si ripetono a ogni giro. */
    private val unsent: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private var stopped: List<IncomingFile> = waiting

    /** I file in arrivo sul server per questo telefono: né testi né comandi (vedi [files]). */
    @Synchronized
    fun sync(onServer: List<IncomingFile>) {
        val ids = onServer.map { it.id }.toSet()
        for (old in stopped) if (old.id !in ids) ui.forget(old.id)
        attempts.keys.retainAll(ids)
        rejected.retainAll(ids)
        unsent.retainAll(ids)
        for (f in onServer.filter { it.id in unsent }) tryReject(f)
        val time = now()
        for (f in onServer) {
            if (f.id in rejected || engine.receiving(f.id) || !AutoReceive.shouldTry(attempts[f.id], time)) continue
            engine.receive(f)
        }
        setWaiting(onServer.filter { it.id !in rejected && attempts.containsKey(it.id) && !engine.receiving(it.id) })
    }

    /** Com'è finita una ricezione (dal motore). Falso se l'evento non è di una ricezione. */
    fun onEvent(e: TransferEvent): Boolean {
        val r = when (e) {
            is TransferEvent.Received -> e.record
            is TransferEvent.Gone -> e.record
            is TransferEvent.Failed -> e.record
            is TransferEvent.Cancelled -> e.record
            else -> return false
        }
        if (r.outgoing) return false
        val f = IncomingFile(r.serverId, r.peer, r.name, r.size, null)
        when (e) {
            is TransferEvent.Received -> {
                attempts.remove(f.id)
                drop(f.id)
                // Android 10 e dopo: l'URI di Download; prima, il file vero (che a metà si chiamava «.part»).
                ui.saved(f, e.where, if (r.target.startsWith("content:")) r.target else e.where)
                ui.say(FileModel.receivedText(f.from, e.where))
            }
            is TransferEvent.Gone -> {
                attempts.remove(f.id)
                drop(f.id)
                ui.forget(f.id)
            }
            is TransferEvent.Failed -> {
                val attempt = AutoReceive.failed(attempts[f.id], now(), e.final)
                attempts[f.id] = attempt
                add(f)
                if (AutoReceive.tell(attempt)) ui.stuck(f, e.message)
                ui.say(e.message)
            }
            is TransferEvent.Cancelled -> {
                // «Rifiuta» su una ricezione in corso: via il file a metà (l'ha già fatto il motore) e rifiuto sul server.
                rejected += f.id
                attempts.remove(f.id)
                drop(f.id)
                ui.forget(f.id)
                tryReject(f)
                ui.say(FileModel.rejectedText(f.fileName))
            }
            else -> Unit
        }
        return true
    }

    /** «Rifiuta» su un file fermo. Restituisce la frase per l'utente. */
    fun reject(file: IncomingFile): String {
        rejected += file.id
        attempts.remove(file.id)
        drop(file.id)
        ui.forget(file.id)
        return if (tryReject(file)) FileModel.rejectedText(file.fileName) else FileModel.rejectLaterText(file.fileName)
    }

    /** «Riprova» su un file fermo: si riceve subito. Falso se lo si sta già ricevendo. */
    fun retry(file: IncomingFile): Boolean {
        attempts.remove(file.id)
        drop(file.id)
        ui.forget(file.id)
        return engine.receive(file)
    }

    /** Dimentica tutto (uscita dall'account). */
    @Synchronized
    fun clear() {
        stopped.forEach { ui.forget(it.id) }
        attempts.clear()
        rejected.clear()
        unsent.clear()
        setWaiting(emptyList())
    }

    /** Rifiuta sul server; se non risponde, si ripete al prossimo giro (intanto il file non si riceve). */
    private fun tryReject(f: IncomingFile): Boolean {
        val ok = try {
            rejectOnServer(f)
            true
        } catch (e: SyncServerException) {
            // 404: già tolto (scaduto, o rifiutato prima): va bene lo stesso.
            e.status == 404
        } catch (_: Exception) {
            false
        }
        if (ok) unsent -= f.id else unsent += f.id
        return ok
    }

    @Synchronized
    private fun add(f: IncomingFile) {
        if (stopped.none { it.id == f.id }) setWaiting(stopped + f)
    }

    @Synchronized
    private fun drop(id: String) {
        if (stopped.any { it.id == id }) setWaiting(stopped.filter { it.id != id })
    }

    private fun setWaiting(list: List<IncomingFile>) {
        if (list == stopped) return
        stopped = list
        ui.waiting(list)
    }

    companion object {
        /** Dall'elenco del server, i file veri: niente testi della chat né comandi di aggiornamento. */
        fun files(all: List<IncomingFile>): List<IncomingFile> =
            all.filter { !RemoteUpdate.isControl(it) && !VpnTextMessage.isTextMessage(it) }
    }
}
