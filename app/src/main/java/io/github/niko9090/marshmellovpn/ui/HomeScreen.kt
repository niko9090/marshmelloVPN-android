package io.github.niko9090.marshmellovpn.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.provider.Settings
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.niko9090.marshmellovpn.BuildConfig
import io.github.niko9090.marshmellovpn.core.AppInfo
import io.github.niko9090.marshmellovpn.core.DashboardModel
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.DashboardStatus
import io.github.niko9090.marshmellovpn.core.DeviceNames
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.FileParts
import io.github.niko9090.marshmellovpn.core.PlanciaModel
import io.github.niko9090.marshmellovpn.core.PcList
import io.github.niko9090.marshmellovpn.core.PhoneTips
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.core.ReceivedTexts
import io.github.niko9090.marshmellovpn.core.RemoteUpdate
import io.github.niko9090.marshmellovpn.core.TransferText
import io.github.niko9090.marshmellovpn.core.TunnelPhase
import io.github.niko9090.marshmellovpn.core.VpnState
import java.time.Instant
import kotlinx.coroutines.delay
import io.github.niko9090.marshmellovpn.vpn.LogShare
import io.github.niko9090.marshmellovpn.work.sensitiveClip

/** Cosa è arrivato da un'altra app con «Condividi». */
data class SharePayload(val uris: List<Uri>, val text: String?)

private sealed interface HomeDialog {
    data class SendText(val row: DashboardRow, val initial: String) : HomeDialog
    data class RenamePc(val row: DashboardRow) : HomeDialog
    data class RemovePc(val row: DashboardRow) : HomeDialog
    data class UpdateAll(val rows: List<DashboardRow>) : HomeDialog
    data class Notes(val notes: String) : HomeDialog
    data class SignOutFailed(val message: String) : HomeDialog
    data object RenamePhone : HomeDialog
    data object ClearTexts : HomeDialog
    data object SignOut : HomeDialog
    data object Info : HomeDialog
    data object RdpMissing : HomeDialog
    data object SignInAgain : HomeDialog
    data object ParallelParts : HomeDialog
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(vm: AppViewModel, onConnect: () -> Unit, onImport: () -> Unit) {
    val context = LocalContext.current
    val snapshot by vm.tunnel.collectAsState()
    val exit by vm.exit.collectAsState()
    val view by vm.dashboard.collectAsState()
    val refreshing by vm.refreshing.collectAsState()
    val texts by vm.texts.collectAsState()
    val textsSeenUpTo by vm.textsSeenUpTo.collectAsState()
    val files by vm.files.collectAsState()
    val transfers by vm.transfers.collectAsState()
    val update by vm.update.collectAsState()
    val signInReason by vm.signInNeeded.collectAsState()
    val phoneRemoved by vm.phoneRemoved.collectAsState()

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }
    // Di ritorno dalla finestra «Consenti» della batteria (l'app era solo in pausa): il riquadro sparisce se ora c'è.
    LifecycleResumeEffect(Unit) {
        vm.refreshBatteryExempt()
        onPauseOrDispose { }
    }

    var dialog by remember { mutableStateOf<HomeDialog?>(null) }
    var selected by remember { mutableStateOf<DashboardRow?>(null) }
    var filesTarget by remember { mutableStateOf<DashboardRow?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }
    var showMessages by rememberSaveable { mutableStateOf(false) }
    val typing by rememberUpdatedState(WindowInsets.isImeVisible)
    val newTexts = texts.filter { it.receivedEpochMs > textsSeenUpTo }

    // Lo stato vero della VPN (come la parte alta), non solo «tunnel acceso»: decide se da qui i PC si raggiungono.
    var clock by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(5_000)
            clock = Instant.now()
        }
    }
    val vpnState = PlanciaText.state(snapshot, clock)
    val vpnUp = snapshot.phase == TunnelPhase.Up && vpnState == VpnState.Collegata
    val user = vm.username
    val remoteUpdates by vm.remoteUpdates.collectAsState()
    @Suppress("UNUSED_VARIABLE") val version = vm.accountVersion // ricompone dopo un cambio di account o di nome
    val rows = PlanciaModel.asSeenFromHere(view.rows, vm.myAddress, vpnState)
    val shown = rows.filter { DashboardModel.matches(it, query) }

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val to = filesTarget
        filesTarget = null
        if (to != null && uris.isNotEmpty()) vm.sendFiles(to, uris)
    }

    fun clipboardText(): String {
        val cm = context.getSystemService(ClipboardManager::class.java)
        return runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString() }.getOrNull().orEmpty().take(VpnTextMessage64K)
    }

    /** Copia negli appunti. [sensitive]: può essere una password, Android non ne mostra l'anteprima. */
    fun copy(label: String, text: String, sensitive: Boolean = false) {
        val clip = if (sensitive) sensitiveClip(label, text) else ClipData.newPlainText(label, text)
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    }

    /** Apre un'altra schermata senza chiudere l'app se sul telefono manca chi la gestisce. */
    fun safely(what: String, block: () -> Unit) {
        try {
            block()
        } catch (_: ActivityNotFoundException) {
            vm.say("Su questo telefono non c'è un'app per $what.")
        }
    }

    // Password cambiata (anche dal web) o rifiutata: si apre subito la finestra per accedere di nuovo.
    LaunchedEffect(signInReason) {
        if (signInReason != null && dialog == null) dialog = HomeDialog.SignInAgain
    }

    // Un testo nuovo con l'app aperta: si apre subito la chat «Messaggi ricevuti» (come su Windows). Non se si sta
    // scrivendo (tastiera aperta o una finestra davanti): allora lo dice una riga in basso e il testo aspetta nella chat.
    var knownTexts by remember { mutableStateOf(texts.map { it.id }.toSet()) }
    LaunchedEffect(texts) {
        val fresh = texts.lastOrNull { it.id !in knownTexts }
        knownTexts = texts.map { it.id }.toSet()
        if (fresh != null && !showMessages) {
            if (dialog == null && !typing) showMessages = true else vm.say(ReceivedTexts.arrivedText(fresh.from))
        }
    }

    // Dalla notifica di un testo: si apre la chat.
    LaunchedEffect(vm.openMessages) {
        if (vm.openMessages) showMessages = true
        vm.openMessages = false
    }

    // Con la chat aperta i testi sono visti: via le notifiche e la scheda dei messaggi nuovi.
    LaunchedEffect(showMessages, texts) {
        if (showMessages) vm.textsSeen()
    }

    Scaffold(
        topBar = {
            Column {
                TopAppBar(
                    title = { Text(PlanciaText.windowTitle(BuildConfig.VERSION_NAME)) },
                    actions = {
                        IconButton(onClick = { vm.refresh() }) { Icon(Icons.Filled.Refresh, contentDescription = "Aggiorna") }
                        IconButton(onClick = { menu = true }) { Icon(Icons.Filled.MoreVert, contentDescription = "Altro") }
                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                            DropdownMenuItem(text = { Text(ReceivedTexts.MENU) }, onClick = { menu = false; showMessages = true })
                            DropdownMenuItem(
                                text = { Text(FileParts.parallelMenu(vm.parallelParts)) },
                                onClick = { menu = false; dialog = HomeDialog.ParallelParts },
                            )
                            DropdownMenuItem(text = { Text("Controlla aggiornamenti") }, onClick = { menu = false; vm.checkUpdates() })
                            val others = rows.filter { PlanciaModel.isMine(it, user) && !it.isThisDevice }
                            if (others.isNotEmpty()) {
                                DropdownMenuItem(text = { Text(RemoteUpdate.MENU_ALL) }, onClick = { menu = false; dialog = HomeDialog.UpdateAll(others) })
                            }
                            DropdownMenuItem(text = { Text("Rinomina il telefono…") }, onClick = { menu = false; dialog = HomeDialog.RenamePhone })
                            DropdownMenuItem(text = { Text("Cambia account…") }, onClick = { menu = false; vm.changingAccount = true })
                            DropdownMenuItem(text = { Text("Importa file di configurazione…") }, onClick = { menu = false; onImport() })
                            DropdownMenuItem(text = { Text("Esci e togli il telefono dalla rete") }, onClick = { menu = false; dialog = HomeDialog.SignOut })
                            DropdownMenuItem(text = { Text(LogShare.MENU) }, onClick = { menu = false; vm.shareLog { context.startActivity(it) } })
                            DropdownMenuItem(text = { Text("Informazioni") }, onClick = { menu = false; dialog = HomeDialog.Info })
                        }
                    },
                )
                UpdateStrip(
                    update,
                    onDismiss = { vm.graph.updates.dismiss() },
                    onRetry = { vm.graph.updates.retry() },
                    onAllow = { safely("le impostazioni delle app") { context.startActivity(vm.graph.updates.permissionIntent()) } },
                    onNotes = { dialog = HomeDialog.Notes(it) },
                    onInstall = { (context as? android.app.Activity)?.let { vm.graph.updates.launchConfirmation(it) } },
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(
            Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            signInReason?.let { reason ->
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Column(Modifier.padding(14.dp)) {
                            Text(reason)
                            Button(onClick = { dialog = HomeDialog.SignInAgain }, modifier = Modifier.padding(top = 8.dp)) { Text("Accedi di nuovo…") }
                        }
                    }
                }
            }
            if (phoneRemoved && signInReason == null) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                        Column(Modifier.padding(14.dp)) {
                            Text("Il telefono è stato tolto dalla rete (da un PC): file, testi e VPN non funzionano finché non lo registri di nuovo.")
                            Button(onClick = { vm.registerAgain() }, enabled = vm.busy == null, modifier = Modifier.padding(top = 8.dp)) {
                                Text("Registra di nuovo")
                            }
                        }
                    }
                }
            }
            // Per tenere la VPN sempre accesa sui telefoni che chiudono le app (Samsung in testa): uno alla volta,
            // «Non ora» li chiude per sempre.
            val setupDone = vm.graph.store.setupComplete
            val batteryTip = PhoneTips.showBattery(setupDone, vm.batteryExempt, vm.batteryTipDone)
            if (batteryTip) {
                item {
                    TipCard(
                        PhoneTips.BATTERY_TITLE, PhoneTips.BATTERY_TEXT, PhoneTips.BATTERY_BUTTON,
                        onAction = {
                            safely("le impostazioni della batteria") {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}")),
                                    )
                                } catch (_: ActivityNotFoundException) {
                                    context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                                }
                            }
                        },
                        onNotNow = { vm.dismissBatteryTip() },
                    )
                }
            } else if (PhoneTips.showAlwaysOn(setupDone, batteryTip, vm.alwaysOnTipDone)) {
                item {
                    TipCard(
                        PhoneTips.ALWAYS_ON_TITLE, PhoneTips.ALWAYS_ON_TEXT, PhoneTips.ALWAYS_ON_BUTTON,
                        onAction = {
                            safely("le impostazioni VPN") { context.startActivity(Intent(Settings.ACTION_VPN_SETTINGS)) }
                            vm.dismissAlwaysOnTip()
                        },
                        onNotNow = { vm.dismissAlwaysOnTip() },
                    )
                }
            }
            item {
                VpnCard(
                    snapshot, exit, vm.exitWanted,
                    onToggle = { if (PlanciaText.toggleStops(snapshot)) vm.disconnect() else onConnect() },
                    onExit = { vm.setExit(it) },
                    tailscaleInstalled = vm.tailscaleInstalled,
                    tailscaleSwap = vm.tailscaleSwap,
                    onTailscaleSwap = { vm.changeTailscaleSwap(it) },
                    relayAlways = vm.relayAlways,
                    onRelayAlways = { vm.changeRelayAlways(it) },
                )
            }
            vm.busy?.let { label ->
                item {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Text(label, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
            if (transfers.isNotEmpty()) {
                item(key = "trasferimenti") {
                    Text(TransferText.TITLE, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 4.dp))
                }
                items(transfers, key = { "t-" + it.key }) { t ->
                    TransferRow(
                        t,
                        onPause = { vm.pauseTransfer(t.key) },
                        onResume = { vm.resumeTransfer(t.key) },
                        onCancel = { vm.cancelTransfer(t.key) },
                    )
                }
            }
            newTexts.lastOrNull()?.let { last ->
                item(key = "messaggi-nuovi") {
                    NewMessagesCard(
                        last, newTexts.size,
                        onOpen = { showMessages = true },
                        onCopy = { copy(last.from, last.text, sensitive = true); vm.say(ReceivedTexts.COPIED_TEXT) },
                    )
                }
            }
            // Un file che si sta già ricevendo si vede solo fra i trasferimenti.
            val waiting = files.filter { f -> transfers.none { !it.outgoing && it.serverId == f.id } }
            items(waiting, key = { "f-" + it.id }) { f ->
                FileCard(f, onRetry = { vm.accept(f.id) }, onReject = { vm.reject(f.id) }, enabled = true)
            }

            item {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Plancia dei PC", style = MaterialTheme.typography.titleLarge)
                        val summary = DashboardModel.summary(rows, connectedHere = vpnUp)
                        if (summary.isNotEmpty()) Text(summary, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    if (refreshing) CircularProgressIndicator(Modifier.size(20.dp))
                }
            }
            if (rows.isNotEmpty() || query.isNotEmpty()) {
                item {
                    OutlinedTextField(
                        value = query, onValueChange = { query = it }, singleLine = true,
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                        placeholder = { Text("Cerca per nome, indirizzo o account") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            if (view.message.isNotEmpty()) {
                item {
                    Column {
                        // «Si vede solo con la VPN accesa» non è un errore: il pulsante per collegarsi è già lì sopra.
                        val quiet = view.status == DashboardStatus.Empty || view.status == DashboardStatus.VpnOnly
                        Text(view.message, color = if (quiet) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        if (view.status == DashboardStatus.NotSignedIn) {
                            Button(onClick = { vm.changingAccount = true }, modifier = Modifier.padding(top = 8.dp)) { Text("Accedi…") }
                        }
                    }
                }
            }
            items(shown, key = { "pc-" + it.device + it.address }) { row ->
                val canUpdate = PlanciaModel.isMine(row, user) && !row.isThisDevice
                PcRow(
                    row, PlanciaModel.isMine(row, user), vm.followed.any { it.equals(row.device, ignoreCase = true) },
                    update = remoteUpdates[row.device.lowercase()],
                    onUpdate = if (canUpdate) ({ vm.remoteUpdate(listOf(row)) }) else null,
                ) { selected = row }
            }
            if (shown.isEmpty() && rows.isNotEmpty()) {
                item { Text("Nessun PC corrisponde a «$query».", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }

    selected?.let { row ->
        PcSheet(
            row = row,
            mine = PlanciaModel.isMine(row, user),
            canRemove = PlanciaModel.canRemove(row, vm.myAddress, user),
            sendBlock = PlanciaModel.sendBlockReason(row, vm.myAddress, user),
            canWake = vm.canWake(row),
            followed = vm.followed.any { it.equals(row.device, ignoreCase = true) },
            vpnUp = vpnUp,
            actions = PcSheetActions(
                remoteDesktop = { if (!RemoteDesktop.open(context, row.name, row.address)) dialog = HomeDialog.RdpMissing },
                sendFiles = { filesTarget = row; safely("scegliere i file") { pickFiles.launch(arrayOf("*/*")) } },
                sendText = { dialog = HomeDialog.SendText(row, clipboardText()) },
                wake = { vm.wake(row) },
                copyAddress = { copy(row.name, row.address); vm.say("Indirizzo ${row.address} copiato.") },
                rename = { dialog = HomeDialog.RenamePc(row) },
                remove = { dialog = HomeDialog.RemovePc(row) },
                follow = { vm.toggleFollow(row) },
                update = { vm.remoteUpdate(listOf(row)) },
            ),
            canUpdate = !row.isThisDevice,
            onDismiss = { selected = null },
        )
    }

    if (showMessages) {
        MessagesSheet(
            texts,
            onCopy = { t -> copy(t.from, t.text, sensitive = true); vm.say(ReceivedTexts.COPIED_TEXT) },
            onRemove = { t -> vm.removeText(t.id) },
            onClear = { dialog = HomeDialog.ClearTexts },
            onDismiss = { showMessages = false },
        )
    }

    vm.share?.let { share ->
        val targets = rows.filter { PlanciaModel.sendBlockReason(it, vm.myAddress, user) == null }
        val what = if (share.uris.isNotEmpty()) (if (share.uris.size == 1) "il file" else "${share.uris.size} file") else "il testo"
        PickPcDialog(
            title = "A quale PC mando $what?",
            rows = targets,
            emptyText = when {
                !vm.hasAccount -> "Per inviare ai PC serve l'accesso all'account."
                view.status == DashboardStatus.VpnOnly -> PcList.VPN_ONLY_TEXT
                else -> "Nessun PC del tuo account nella plancia."
            },
            onPick = { row ->
                if (share.uris.isNotEmpty()) vm.sendFiles(row, share.uris)
                else share.text?.let { text -> dialog = HomeDialog.SendText(row, text) }
            },
            onDismiss = { vm.share = null },
        )
    }

    when (val d = dialog) {
        null -> {}
        is HomeDialog.SendText -> SendTextDialog(d.row.name, d.initial, onSend = { vm.sendText(d.row, it) }, onDismiss = { dialog = null })
        is HomeDialog.RenamePc -> InputDialog(
            "Rinomina ${d.row.name}", "Nuovo nome", d.row.name, "Rinomina",
            onConfirm = { vm.rename(d.row, it) }, onDismiss = { dialog = null },
            validate = { if (DeviceNames.isValid(it.trim())) null else "Lettere senza accenti, numeri, spazi, - _ . (al massimo 64)." },
        )
        is HomeDialog.UpdateAll -> ConfirmDialog(
            RemoteUpdate.MENU, RemoteUpdate.askAllText(d.rows.size), "Aggiorna",
            onConfirm = { vm.remoteUpdate(d.rows) }, onDismiss = { dialog = null },
        )
        is HomeDialog.RemovePc -> ConfirmDialog(
            "Togli dalla rete", "Tolgo «${d.row.name}» dalla rete? Per tornare dovrà registrarsi di nuovo.", "Togli",
            onConfirm = { vm.remove(d.row) }, onDismiss = { dialog = null },
        )
        HomeDialog.ClearTexts -> ConfirmDialog(
            ReceivedTexts.CLEAR_TITLE, ReceivedTexts.CLEAR_TEXT, "Svuota",
            onConfirm = { vm.clearTexts() }, onDismiss = { dialog = null },
        )
        is HomeDialog.Notes -> MessageDialog("Cosa c'è di nuovo", d.notes, onDismiss = { dialog = null })
        is HomeDialog.SignOutFailed -> ConfirmDialog(
            "Esci lo stesso?", d.message + "\n\nSe esci lo stesso, il telefono resta registrato sul server: toglilo poi da un PC.", "Esci lo stesso",
            onConfirm = { vm.signOut(force = true) {} }, onDismiss = { dialog = null },
        )
        HomeDialog.RenamePhone -> InputDialog(
            "Rinomina il telefono", "Nome del telefono", vm.phoneName, "Rinomina",
            onConfirm = { vm.renamePhone(it) }, onDismiss = { dialog = null },
            validate = { if (DeviceNames.isValid(it.trim())) null else "Lettere senza accenti, numeri, spazi, - _ . (al massimo 64)." },
        )
        HomeDialog.SignOut -> ConfirmDialog(
            "Esci e togli il telefono dalla rete",
            "Spengo la VPN, tolgo «${vm.phoneName}» dalla rete sul server e cancello da questo telefono account, chiavi e impostazioni.",
            "Esci",
            onConfirm = { vm.signOut(force = false) { message -> dialog = HomeDialog.SignOutFailed(message) } },
            onDismiss = { dialog = null },
        )
        HomeDialog.Info -> MessageDialog(
            "Informazioni",
            buildString {
                append(PlanciaText.windowTitle(BuildConfig.VERSION_NAME)).append("\n\n")
                append("Telefono: ").append(vm.phoneName)
                vm.profile?.shortAddress?.takeIf { it.isNotEmpty() }?.let { append(" (").append(it).append(")") }
                append("\n")
                if (vm.hasAccount) append("Account: ").append(user).append("\nServer: ").append(vm.serverUrl).append("\n")
                else append("Senza account: solo VPN da profilo importato.\n")
                append("\nVersioni e novità: ").append(AppInfo.RELEASES_URL)
            },
            onDismiss = { dialog = null },
        )
        HomeDialog.RdpMissing -> MessageDialog(
            "Serve un'app per il desktop remoto", RemoteDesktop.MISSING_TEXT, onDismiss = { dialog = null },
            action = "Apri il Play Store", onAction = { RemoteDesktop.openStore(context) },
        )
        HomeDialog.ParallelParts -> ParallelPartsDialog(vm.parallelParts, onPick = { vm.changeParallelParts(it) }, onDismiss = { dialog = null })
        HomeDialog.SignInAgain -> InputDialog(
            "Accedi di nuovo", "Password di «$user»", "", "Accedi",
            onConfirm = { vm.signInAgain(it) }, onDismiss = { dialog = null }, password = true,
            text = signInReason ?: "Scrivi la password dell'account «$user».",
        )
    }
}

private const val VpnTextMessage64K = 64 * 1024

/** Un consiglio nella plancia con un pulsante per farlo e «Non ora» per chiuderlo ([PhoneTips]). */
@Composable
private fun TipCard(title: String, text: String, action: String, onAction: () -> Unit, onNotNow: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(text, modifier = Modifier.padding(top = 4.dp))
            Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAction) { Text(action) }
                TextButton(onClick = onNotNow) { Text(PhoneTips.NOT_NOW) }
            }
        }
    }
}
