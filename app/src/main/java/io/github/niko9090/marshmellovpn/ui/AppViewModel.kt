package io.github.niko9090.marshmellovpn.ui

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.niko9090.marshmellovpn.MarshmelloApp
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.ExitState
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.FileParts
import io.github.niko9090.marshmellovpn.core.RemoteUpdate
import io.github.niko9090.marshmellovpn.core.ImportSummary
import io.github.niko9090.marshmellovpn.core.PlanciaModel
import io.github.niko9090.marshmellovpn.core.SyncErrorText
import io.github.niko9090.marshmellovpn.core.SyncServerException
import io.github.niko9090.marshmellovpn.core.SyncUnreachableException
import io.github.niko9090.marshmellovpn.data.ImportResult
import io.github.niko9090.marshmellovpn.data.NameTakenException
import io.github.niko9090.marshmellovpn.data.SignInRequest
import io.github.niko9090.marshmellovpn.vpn.LogShare
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Valori per riempire il modulo del primo avvio (da un file di configurazione). */
data class SetupPrefill(val serverUrl: String = "", val registrationCode: String = "", val username: String = "", val message: String = "")

/** Il messaggio nella conferma quando, con la finestra aperta, arriva un altro file. */
private const val SECOND_FILE = "È arrivato un altro file di configurazione e l'ho ignorato: prima conferma o annulla questo."

/**
 * Un file di configurazione letto ma non ancora applicato: si applica solo dopo il tocco su «Sostituisci»/«Applica»
 * (C1 della revisione). [external]: arrivato da un'altra app; [message]: esito dell'ultimo tentativo.
 */
data class PendingImport(
    val text: String,
    val summary: ImportSummary,
    val external: Boolean,
    val phoneName: String,
    val currentAccount: String?,
    val currentAddress: String?,
    val vpnOn: Boolean,
    val message: String? = null,
)

/** Lo stato dello schermo e le azioni dell'utente. La logica vera sta nei pezzi di [io.github.niko9090.marshmellovpn.AppGraph]. */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    val graph = (app as MarshmelloApp).graph
    private val store = graph.store

    val tunnel = graph.tunnel.state
    val exit = graph.tunnel.exit
    val dashboard = graph.poller.view
    val refreshing = graph.poller.refreshing
    val texts = graph.transfers.texts
    val textsSeenUpTo = graph.transfers.textsSeenUpTo
    val files = graph.transfers.files
    /** L'elenco «Trasferimenti»: i file in viaggio, in coda o in pausa. */
    val transfers = graph.transfers.views
    val update = graph.updates.ui
    val signInNeeded = graph.signInNeeded
    val phoneRemoved = graph.poller.phoneRemoved

    private val _messages = Channel<String>(Channel.BUFFERED)
    val messages = _messages.receiveAsFlow()

    var setupDone by mutableStateOf(store.setupComplete)
        private set
    var changingAccount by mutableStateOf(false)
    var prefill by mutableStateOf(SetupPrefill(store.setupServerHint, store.setupCodeHint ?: ""))
        private set
    var busy by mutableStateOf<String?>(null)
        private set
    var setupError by mutableStateOf<String?>(null)
    var exitWanted by mutableStateOf(store.exitWanted)
        private set

    /** «Scambio automatico con Tailscale»: la voce si vede solo con Tailscale installato. */
    var tailscaleInstalled by mutableStateOf(false)
        private set
    var tailscaleSwap by mutableStateOf(store.tailscaleSwap)
        private set

    /** «Collegamento: sempre via HTTPS» (spento: «automatico»). */
    var relayAlways by mutableStateOf(store.relayAlways)
        private set

    /** Android lascia lavorare l'app anche per risparmiare batteria (esenzione): si ricontrolla a ogni ritorno nell'app. */
    var batteryExempt by mutableStateOf(batteryExemptNow())
        private set
    var batteryTipDone by mutableStateOf(store.batteryTipDone)
        private set
    var alwaysOnTipDone by mutableStateOf(store.alwaysOnTipDone)
        private set
    var followed by mutableStateOf(store.followList().names)
        private set
    var accountVersion by mutableStateOf(0)
        private set

    /** File di configurazione in attesa della conferma dell'utente. */
    var pendingImport by mutableStateOf<PendingImport?>(null)
        private set

    /** Nome libero proposto per il telefono dopo «nome già usato» (il modulo lo prende e lo azzera). */
    var phoneSuggestion by mutableStateOf<String?>(null)

    /** Contenuto condiviso da un'altra app, in attesa che l'utente scelga il PC. */
    var share by mutableStateOf<SharePayload?>(null)

    /** Va aperta la chat «Messaggi ricevuti» (dalla notifica «Testo da …»). */
    var openMessages by mutableStateOf(false)

    val username: String get() = store.username
    val serverUrl: String get() = store.serverUrl
    val profile get() = store.profile
    val hasAccount: Boolean get() = store.signedIn && store.profile?.manual == false
    val myAddress: String get() = store.profile?.address ?: ""
    val phoneName: String get() = store.profile?.deviceName ?: graph.defaultPhoneName()

    init {
        viewModelScope.launch { graph.tunnel.notices.collect { say(it) } }
        // «File ricevuto da …»: i file in arrivo si salvano da soli.
        viewModelScope.launch { graph.transfers.notices.collect { say(it) } }
        viewModelScope.launch {
            graph.poller.notices.collect {
                accountVersion++
                say(it)
            }
        }
        // L'uscita da casa si spegne da sola se Internet non risponde passando dal server.
        viewModelScope.launch { graph.tunnel.exit.collect { if (it == ExitState.NonDisponibile) exitWanted = store.exitWanted } }
    }

    fun say(text: String) {
        _messages.trySend(text)
    }

    private fun work(label: String?, block: suspend () -> Unit) {
        viewModelScope.launch {
            busy = label
            try {
                block()
            } finally {
                busy = null
            }
        }
    }

    private suspend fun <T> io(block: () -> T): T = withContext(Dispatchers.IO) { block() }

    private fun explain(prefix: String, e: Throwable): String = when (e) {
        is SyncServerException, is SyncUnreachableException -> "$prefix: ${SyncErrorText.explain(e)}"
        is IllegalArgumentException, is IllegalStateException -> e.message ?: prefix
        else -> "$prefix: ${e.message ?: e.javaClass.simpleName}"
    }

    // ---------- primo avvio e account ----------

    fun signIn(req: SignInRequest) = work(if (req.register) "Mi registro e preparo la VPN…" else "Accedo e preparo la VPN…") {
        setupError = null
        val wasChanging = changingAccount
        val wasUp = graph.tunnel.isUp
        try {
            val warning = io {
                if (wasChanging) graph.accounts.changeAccount(req) else {
                    graph.accounts.signIn(req)
                    null
                }
            }
            afterAccountChange(wasUp)
            say(warning ?: if (wasChanging) "Fatto: ora sei nell'account «${req.username.trim()}»." else "Fatto! Premi «Collega» per accendere la VPN.")
        } catch (e: NameTakenException) {
            phoneSuggestion = e.suggestion
            setupError = e.message
        } catch (e: Exception) {
            setupError = explain(if (req.register) "Registrazione non riuscita" else "Accesso non riuscito", e)
        }
    }

    /** Legge un file di configurazione e chiede conferma: niente si applica in silenzio. */
    fun previewImport(text: String, external: Boolean) = work("Leggo il file di configurazione…") {
        // Con una conferma già aperta il file nuovo si ignora (N4): quello sotto il dito dell'utente non cambia mai.
        if (secondFileIgnored()) return@work
        try {
            val summary = io { graph.accounts.preview(text) }
            if (secondFileIgnored()) return@work
            val account = if (hasAccount) "«${store.username}» su ${store.serverUrl}" else null
            val address = store.profile?.takeIf { setupDone }?.shortAddress?.ifEmpty { null }
            pendingImport = PendingImport(text, summary, external, phoneName, account, address, graph.tunnel.isUp)
        } catch (e: Exception) {
            val message = explain("File di configurazione non valido", e)
            if (setupDone && !changingAccount) say(message) else setupError = message
        }
    }

    /** Se c'è già una conferma aperta lo dice nella sua finestra e restituisce vero (il file nuovo non si guarda). */
    private fun secondFileIgnored(): Boolean {
        val open = pendingImport ?: return false
        pendingImport = open.copy(message = SECOND_FILE)
        return true
    }

    fun cancelImport() {
        pendingImport = null
    }

    /** L'utente ha confermato: applica il file. Con la VPN accesa si ricollega con il profilo nuovo (gliel'abbiamo detto). */
    fun confirmImport(phoneName: String, leaveAccount: Boolean) {
        val p = pendingImport ?: return
        work("Applico il file di configurazione…") {
            setupError = null
            val wasUp = graph.tunnel.isUp
            try {
                when (val r = io { graph.accounts.import(p.text, phoneName.trim(), leaveAccount) }) {
                    is ImportResult.Ready -> {
                        pendingImport = null
                        afterAccountChange(wasUp)
                        say(r.message + if (wasUp) " La VPN si è ricollegata con il profilo nuovo." else " Premi «Collega».")
                    }
                    is ImportResult.Prefill -> {
                        pendingImport = null
                        prefill = SetupPrefill(r.serverUrl, r.registrationCode, r.username, r.message)
                        if (setupDone) changingAccount = true
                    }
                }
            } catch (e: NameTakenException) {
                pendingImport = p.copy(phoneName = e.suggestion, message = e.message)
            } catch (e: Exception) {
                pendingImport = p.copy(phoneName = phoneName, message = explain("Non ho applicato il file", e))
            }
        }
    }

    private suspend fun afterAccountChange(wasUp: Boolean) {
        graph.signInFixed()
        graph.poller.phoneRegistered()
        graph.transfers.clear()
        graph.waker.reset()
        changingAccount = false
        setupDone = store.setupComplete
        prefill = SetupPrefill()
        accountVersion++
        if (wasUp) {
            graph.tunnel.disconnect(byUser = false)
            graph.tunnel.connect()?.let { say(it) }
        }
        graph.poller.refreshNow()
    }

    fun signInAgain(password: String) = work("Accedo di nuovo…") {
        try {
            io { graph.accounts.signInAgain(password) }
            graph.signInFixed()
            say("Fatto: accesso rinnovato.")
        } catch (e: Exception) {
            say(explain("Accesso non riuscito", e))
        }
    }

    /** «Registra di nuovo»: il telefono era stato tolto dalla rete da un PC. */
    fun registerAgain() = work("Registro di nuovo il telefono…") {
        val wasUp = graph.tunnel.isUp
        try {
            val name = io { graph.accounts.registerAgain() }
            accountVersion++
            graph.poller.phoneRegistered()
            if (wasUp) {
                graph.tunnel.disconnect(byUser = false)
                graph.tunnel.connect()?.let { say(it) }
            }
            say("Fatto: il telefono è di nuovo nella rete come «$name».")
        } catch (e: Exception) {
            say(explain("Non sono riuscito a registrarlo", e))
        }
    }

    fun renamePhone(name: String) = work("Rinomino il telefono…") {
        try {
            val final = io { graph.accounts.renamePhone(name) }
            accountVersion++
            say("Ora il telefono si chiama «$final».")
            graph.poller.refreshNow()
        } catch (e: Exception) {
            say(explain("Il nome non è cambiato", e))
        }
    }

    /** «Esci e togli il telefono dalla rete». Con [force] esce anche se il server non risponde. */
    fun signOut(force: Boolean, onFailed: (String) -> Unit) = work("Tolgo il telefono dalla rete…") {
        try {
            io { graph.accounts.removeFromServer() }
        } catch (e: Exception) {
            if (!force) {
                onFailed(explain("Non sono riuscito a togliere il telefono dal server", e))
                return@work
            }
        }
        graph.tunnel.disconnect()
        graph.transfers.clear()
        io { graph.accounts.forgetEverything() }
        graph.waker.reset()
        graph.poller.clear()
        graph.signInFixed()
        exitWanted = false
        followed = emptySet()
        prefill = SetupPrefill()
        setupDone = false
        accountVersion++
        say("Sei uscito: il telefono non è più nella rete.")
    }

    // ---------- VPN ----------

    /**
     * «Collega» dell'utente, prima di chiedere il permesso VPN: con lo scambio automatico Tailscale si spegne (R4). Va
     * prima di `VpnService.prepare`, che con il permesso già dato toglie subito il posto all'altra VPN.
     */
    fun pauseOtherVpn() = graph.tailscale.beforeUserConnect()

    fun connect() = work(if (graph.tailscale.remainingWait() > 0) "Spengo Tailscale…" else null) {
        delay(graph.tailscale.remainingWait())
        val error = graph.tunnel.connect()
        if (error != null) {
            say(error)
            // Non collegata per un motivo che non passa (permesso, profilo): Tailscale, se l'avevamo spento, si riaccende.
            // Se invece si riprova da soli, il posto torna a lui solo dopo 10 minuti di tentativi.
            if (!graph.tunnel.retrying) graph.tailscale.afterStop(permissionLost = false)
        }
        graph.poller.refreshNow()
    }

    /** Il permesso VPN è stato rifiutato (o la finestra non si è aperta): lo si dice e Tailscale torna com'era. */
    fun connectAbandoned(text: String) {
        say(text)
        graph.tailscale.afterStop(permissionLost = false)
    }

    fun changeTailscaleSwap(on: Boolean) {
        store.tailscaleSwap = on
        tailscaleSwap = on
    }

    /** «Collegamento: automatico / sempre via HTTPS»; con la VPN accesa il collegamento si sceglie di nuovo. */
    /** In caso di dubbio «sì»: meglio non mostrare il riquadro della batteria che mostrarlo per sbaglio. */
    private fun batteryExemptNow(): Boolean = runCatching {
        val app = getApplication<Application>()
        app.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(app.packageName)
    }.getOrDefault(true)

    /** Il riquadro della batteria chiuso con «Non ora»: non torna più. */
    fun dismissBatteryTip() {
        store.batteryTipDone = true
        batteryTipDone = true
    }

    /** Il riquadro di «VPN sempre attiva» chiuso («Non ora» o impostazioni aperte): non torna più. */
    fun dismissAlwaysOnTip() {
        store.alwaysOnTipDone = true
        alwaysOnTipDone = true
    }

    fun changeRelayAlways(on: Boolean) {
        relayAlways = on
        viewModelScope.launch {
            graph.tunnel.setRelayAlways(on)
            relayAlways = store.relayAlways
        }
    }

    fun disconnect() = work(null) { graph.tunnel.disconnect() }

    /**
     * «Condividi registro»: il testo si prepara fuori dal thread principale (legge il registro di Android), poi [open]
     * apre la scelta di Android (posta, chat, «Copia»).
     */
    fun shareLog(open: (Intent) -> Unit) {
        viewModelScope.launch {
            val text = io { LogShare.report(graph.logBook, graph.tunnel) }
            try {
                open(LogShare.intent(text))
            } catch (_: ActivityNotFoundException) {
                say("Su questo telefono non c'è un'app per condividere il registro.")
            }
        }
    }

    fun setExit(on: Boolean) {
        exitWanted = on
        viewModelScope.launch {
            graph.tunnel.setExit(on)
            exitWanted = store.exitWanted
        }
    }

    /** Si ricontrolla l'esenzione dalla batteria: la finestra di Android che la chiede mette l'app solo in pausa. */
    fun refreshBatteryExempt() {
        batteryExempt = batteryExemptNow()
    }

    fun syncExitFromStore() {
        batteryExempt = batteryExemptNow()
        exitWanted = store.exitWanted
        tailscaleSwap = store.tailscaleSwap
        relayAlways = store.relayAlways
        tailscaleInstalled = graph.tailscale.installed()
    }

    fun refresh() = graph.poller.refreshNow()

    // ---------- plancia ----------

    fun rows(): List<DashboardRow> = PlanciaModel.withThisDevice(dashboard.value.rows, myAddress, graph.tunnel.isUp)

    fun canWake(row: DashboardRow): Boolean = !row.connected && !row.isThisDevice && graph.waker.knows(row.device)

    fun wake(row: DashboardRow) = work("Provo ad accendere ${row.name}…") {
        val rows = rows()
        say(io { graph.waker.wake(row, rows) })
    }

    fun rename(row: DashboardRow, newName: String) = work("Rinomino ${row.name}…") {
        val name = newName.trim()
        try {
            val final = io { graph.session.call { c, t -> c.renameDevice(t, row.device, name) } }
            graph.waker.rename(row.device, final)
            val list = store.followList()
            if (list.rename(row.device, final)) store.saveFollowList(list)
            followed = list.names
            say("Ora si chiama «$final».")
            graph.poller.refreshNow()
        } catch (e: SyncServerException) {
            say(PlanciaModel.renameError(e.code, e.message ?: "", name))
        } catch (e: Exception) {
            say(explain("Il nome non è cambiato", e))
        }
    }

    fun remove(row: DashboardRow) = work("Tolgo ${row.name} dalla rete…") {
        try {
            io { graph.session.call { c, t -> c.deleteDevice(t, row.device) } }
            graph.waker.forget(row.device)
            say("${row.name} non è più nella rete.")
            graph.poller.refreshNow()
        } catch (e: Exception) {
            say(explain("Non l'ho tolto", e))
        }
    }

    fun toggleFollow(row: DashboardRow) {
        val list = store.followList()
        val now = !list.contains(row.device)
        list.set(row.device, now)
        store.saveFollowList(list)
        followed = list.names
        say(if (now) "Ti avviso quando ${row.name} si accende o si spegne." else "Non ti avviso più per ${row.name}.")
    }

    // ---------- file e testi ----------

    /** Ogni file diventa un trasferimento a pezzi; l'avanzamento si vede in «Trasferimenti». */
    fun sendFiles(to: DashboardRow, uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch { say(io { graph.transfers.sendFiles(to.device, uris) }) }
    }

    fun pauseTransfer(key: String) = graph.transfers.pause(key)

    fun resumeTransfer(key: String) = graph.transfers.resume(key)

    fun cancelTransfer(key: String) = graph.transfers.cancel(key)

    /** Quanti pezzi di un file viaggiano insieme (da 1 a 8). */
    var parallelParts by mutableStateOf(store.parallelParts)
        private set

    fun changeParallelParts(value: Int) {
        store.parallelParts = value
        parallelParts = store.parallelParts
        say(FileParts.parallelText(parallelParts))
    }

    fun sendText(to: DashboardRow, text: String) = work("Invio il testo a ${to.name}…") {
        say(io { graph.transfers.sendText(to.device, text) })
    }

    /** A che punto sono gli aggiornamenti chiesti da qui (barra sotto la riga del dispositivo). */
    val remoteUpdates = graph.transfers.remoteUpdates

    /** «Aggiorna marshmelloVPN» a uno o più dispositivi dell'account: ognuno manda l'avanzamento e alla fine la versione. */
    fun remoteUpdate(targets: List<DashboardRow>) = work(if (targets.size == 1) "Chiedo a ${targets[0].name} di aggiornarsi…" else "Chiedo a ${targets.size} dispositivi di aggiornarsi…") {
        val errors = io {
            targets.mapNotNull { r ->
                val err = graph.transfers.sendUpdateCommand(r.device)
                if (err == null) graph.transfers.requested(r.device, r.name)
                err?.let { "${r.name}: $it" }
            }
        }
        val sent = targets.size - errors.size
        val done = if (targets.size == 1 && sent == 1) RemoteUpdate.sentText(targets[0].name) else RemoteUpdate.sentAllText(sent)
        say(
            when {
                errors.isEmpty() -> done
                sent > 0 -> "$done Non inviata a ${errors.joinToString("; ")}"
                else -> "Richiesta non inviata. ${errors.joinToString("; ")}"
            },
        )
    }

    fun accept(id: String) {
        viewModelScope.launch { say(io { graph.transfers.accept(id) }) }
    }

    fun reject(id: String) = work(null) { say(io { graph.transfers.reject(id) }) }

    /** La chat dei messaggi è aperta: niente più notifiche né «nuovi». */
    fun textsSeen() = graph.transfers.seenAllTexts()

    fun removeText(id: String) = graph.transfers.removeText(id)

    fun clearTexts() = graph.transfers.clearTexts()

    // ---------- aggiornamenti ----------

    fun checkUpdates() = graph.updates.check(manual = true)
}
