package io.github.niko9090.marshmellovpn.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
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
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.BuildConfig
import io.github.niko9090.marshmellovpn.core.AppInfo
import io.github.niko9090.marshmellovpn.core.DashboardModel
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.DashboardStatus
import io.github.niko9090.marshmellovpn.core.DeviceNames
import io.github.niko9090.marshmellovpn.core.PlanciaModel
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.core.TunnelPhase
import io.github.niko9090.marshmellovpn.work.sensitiveClip

/** Cosa è arrivato da un'altra app con «Condividi». */
data class SharePayload(val uris: List<Uri>, val text: String?)

private sealed interface HomeDialog {
    data class SendText(val row: DashboardRow, val initial: String) : HomeDialog
    data class RenamePc(val row: DashboardRow) : HomeDialog
    data class RemovePc(val row: DashboardRow) : HomeDialog
    data class ShowText(val id: String) : HomeDialog
    data class Notes(val notes: String) : HomeDialog
    data class SignOutFailed(val message: String) : HomeDialog
    data object RenamePhone : HomeDialog
    data object SignOut : HomeDialog
    data object Info : HomeDialog
    data object RdpMissing : HomeDialog
    data object SignInAgain : HomeDialog
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(vm: AppViewModel, onConnect: () -> Unit, onImport: () -> Unit) {
    val context = LocalContext.current
    val snapshot by vm.tunnel.collectAsState()
    val exit by vm.exit.collectAsState()
    val view by vm.dashboard.collectAsState()
    val refreshing by vm.refreshing.collectAsState()
    val texts by vm.texts.collectAsState()
    val files by vm.files.collectAsState()
    val update by vm.update.collectAsState()
    val signInReason by vm.signInNeeded.collectAsState()
    val phoneRemoved by vm.phoneRemoved.collectAsState()
    val transfer by vm.transfer.collectAsState()

    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snackbar.showSnackbar(it) } }

    var dialog by remember { mutableStateOf<HomeDialog?>(null) }
    var selected by remember { mutableStateOf<DashboardRow?>(null) }
    var filesTarget by remember { mutableStateOf<DashboardRow?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    var menu by remember { mutableStateOf(false) }

    val vpnUp = snapshot.phase == TunnelPhase.Up
    val user = vm.username
    @Suppress("UNUSED_VARIABLE") val version = vm.accountVersion // ricompone dopo un cambio di account o di nome
    val rows = PlanciaModel.withThisDevice(view.rows, vm.myAddress, vpnUp)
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

    // Un testo nuovo con l'app aperta: si apre subito la finestra con «Copia negli appunti» (come su Windows).
    var seenTexts by remember { mutableStateOf(texts.map { it.id }.toSet()) }
    LaunchedEffect(texts) {
        val fresh = texts.lastOrNull { it.id !in seenTexts }
        seenTexts = texts.map { it.id }.toSet()
        if (fresh != null && dialog == null) dialog = HomeDialog.ShowText(fresh.id)
    }

    // Da una notifica: apri il testo o accetta il file.
    LaunchedEffect(vm.openTextId) {
        vm.openTextId?.let { dialog = HomeDialog.ShowText(it) }
        vm.openTextId = null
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
                            DropdownMenuItem(text = { Text("Controlla aggiornamenti") }, onClick = { menu = false; vm.checkUpdates() })
                            DropdownMenuItem(text = { Text("Rinomina il telefono…") }, onClick = { menu = false; dialog = HomeDialog.RenamePhone })
                            DropdownMenuItem(text = { Text("Cambia account…") }, onClick = { menu = false; vm.changingAccount = true })
                            DropdownMenuItem(text = { Text("Importa file di configurazione…") }, onClick = { menu = false; onImport() })
                            DropdownMenuItem(text = { Text("Esci e togli il telefono dalla rete") }, onClick = { menu = false; dialog = HomeDialog.SignOut })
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
            item {
                VpnCard(
                    snapshot, exit, vm.exitWanted,
                    onToggle = { if (vpnUp) vm.disconnect() else onConnect() },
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
            transfer?.let { p -> item { TransferCard(p) } }
            items(texts, key = { "t-" + it.id }) { t ->
                TextCard(
                    t,
                    onOpen = { dialog = HomeDialog.ShowText(t.id) },
                    onCopy = { copy(t.from, t.text, sensitive = true); vm.dismissText(t.id); vm.say("Testo copiato negli appunti.") },
                    onClose = { vm.dismissText(t.id) },
                )
            }
            items(files, key = { "f-" + it.id }) { f ->
                FileCard(f, onAccept = { vm.accept(f.id) }, onReject = { vm.reject(f.id) }, enabled = transfer == null)
            }

            item {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Plancia dei PC", style = MaterialTheme.typography.titleLarge)
                        val summary = DashboardModel.summary(rows)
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
                        Text(view.message, color = if (view.status == DashboardStatus.Empty) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                        if (view.status == DashboardStatus.NotSignedIn) {
                            Button(onClick = { vm.changingAccount = true }, modifier = Modifier.padding(top = 8.dp)) { Text("Accedi…") }
                        }
                    }
                }
            }
            items(shown, key = { "pc-" + it.device + it.address }) { row ->
                PcRow(row, PlanciaModel.isMine(row, user), vm.followed.any { it.equals(row.device, ignoreCase = true) }) { selected = row }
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
            ),
            onDismiss = { selected = null },
        )
    }

    vm.share?.let { share ->
        val targets = rows.filter { PlanciaModel.sendBlockReason(it, vm.myAddress, user) == null }
        val what = if (share.uris.isNotEmpty()) (if (share.uris.size == 1) "il file" else "${share.uris.size} file") else "il testo"
        PickPcDialog(
            title = "A quale PC mando $what?",
            rows = targets,
            emptyText = if (vm.hasAccount) "Nessun PC del tuo account nella plancia." else "Per inviare ai PC serve l'accesso all'account.",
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
        is HomeDialog.RemovePc -> ConfirmDialog(
            "Togli dalla rete", "Tolgo «${d.row.name}» dalla rete? Per tornare dovrà registrarsi di nuovo.", "Togli",
            onConfirm = { vm.remove(d.row) }, onDismiss = { dialog = null },
        )
        is HomeDialog.ShowText -> {
            val t = texts.firstOrNull { it.id == d.id }
            LaunchedEffect(t) { if (t == null) dialog = null }
            if (t != null) TextMessageDialog(t.from, t.text, onCopy = { copy(t.from, t.text, sensitive = true); vm.dismissText(t.id); vm.say("Testo copiato negli appunti.") }, onDismiss = { dialog = null })
        }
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
        HomeDialog.SignInAgain -> InputDialog(
            "Accedi di nuovo", "Password di «$user»", "", "Accedi",
            onConfirm = { vm.signInAgain(it) }, onDismiss = { dialog = null }, password = true,
            text = signInReason ?: "Scrivi la password dell'account «$user».",
        )
    }
}

private const val VpnTextMessage64K = 64 * 1024
