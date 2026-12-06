package io.github.niko9090.marshmellovpn

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import io.github.niko9090.marshmellovpn.core.VpnStop
import io.github.niko9090.marshmellovpn.ui.AppViewModel
import io.github.niko9090.marshmellovpn.ui.HomeScreen
import io.github.niko9090.marshmellovpn.ui.ImportConfirmDialog
import io.github.niko9090.marshmellovpn.ui.MarshmelloTheme
import io.github.niko9090.marshmellovpn.ui.SetupScreen
import io.github.niko9090.marshmellovpn.ui.SharePayload
import io.github.niko9090.marshmellovpn.work.Notifications
import io.github.niko9090.marshmellovpn.work.UpdateUi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** L'unica Activity: primo avvio o plancia, condivisioni da altre app, file di configurazione aperti, notifiche. */
class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) {
                vm.graph.updates.foreground = true
                vm.graph.poller.foreground = true
                vm.graph.tunnel.setForeground(true)
                vm.graph.updates.startPeriodic()
                vm.graph.poller.refreshNow()
                vm.syncExitFromStore()
            }

            override fun onStop(owner: LifecycleOwner) {
                vm.graph.updates.foreground = false
                vm.graph.poller.foreground = false
                vm.graph.tunnel.setForeground(false)
                vm.graph.updates.stopPeriodic()
            }
        })
        vm.graph.updates.onStart()
        if (savedInstanceState == null) handle(intent)

        setContent {
            MarshmelloTheme {
                Surface(Modifier.fillMaxSize()) {
                    val vpnPermission = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                        if (result.resultCode == Activity.RESULT_OK) vm.connect()
                        else vm.connectAbandoned(VpnStop.PERMISSION_REFUSED)
                    }
                    val importFile = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
                        if (uri != null) importFrom(uri, external = false)
                    }
                    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}

                    val connect = {
                        // Prima Tailscale (scambio automatico), poi il permesso VPN: vedi AppViewModel.pauseOtherVpn.
                        vm.pauseOtherVpn()
                        val ask = vm.graph.tunnel.permissionIntent()
                        if (ask == null) {
                            vm.connect()
                        } else {
                            // Su alcuni telefoni, con un'altra VPN sempre attiva, la finestra del permesso non si apre nemmeno.
                            try {
                                vpnPermission.launch(ask)
                            } catch (_: Exception) {
                                vm.connectAbandoned(VpnStop.PERMISSION_REFUSED)
                            }
                        }
                    }
                    val import = {
                        try {
                            importFile.launch(arrayOf("*/*"))
                        } catch (_: android.content.ActivityNotFoundException) {
                            vm.say("Su questo telefono non c'è un'app per scegliere i file.")
                        }
                    }

                    // Aggiornamento pronto con l'app davanti: la conferma di Android si apre da qui, dall'activity visibile.
                    val update by vm.update.collectAsState()
                    LaunchedEffect(update) {
                        val u = update
                        if (u is UpdateUi.NeedsConfirmation && u.launchNow) vm.graph.updates.launchConfirmation(this@MainActivity)
                    }

                    if (vm.setupDone && !vm.changingAccount) {
                        LaunchedEffect(Unit) {
                            if (Build.VERSION.SDK_INT >= 33 &&
                                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                            ) {
                                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                        HomeScreen(vm, onConnect = connect, onImport = import)
                    } else {
                        SetupScreen(vm, onImport = import, onCancel = if (vm.setupDone) ({ vm.changingAccount = false }) else null)
                    }
                    vm.pendingImport?.let { ImportConfirmDialog(vm, it) }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handle(intent)
    }

    /** Condivisioni, file di configurazione aperti da un'altra app, pulsanti delle notifiche. */
    private fun handle(intent: Intent?) {
        intent ?: return
        // Riaperta da «Recenti»: Android ripresenta l'intent di allora, che è già stato gestito.
        if (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                when {
                    uri != null && shareable(uri) -> vm.share = SharePayload(listOf(uri), null)
                    uri != null -> vm.say(NOT_SHAREABLE)
                    !text.isNullOrEmpty() -> vm.share = SharePayload(emptyList(), text)
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val all = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
                val uris = all.filter { shareable(it) }
                if (uris.size < all.size) vm.say(NOT_SHAREABLE)
                if (uris.isNotEmpty()) vm.share = SharePayload(uris, null)
            }
            // Solo «content://»: un «file://» potrebbe indicare i file privati dell'app.
            Intent.ACTION_VIEW -> intent.data?.takeIf { it.scheme == "content" }?.let { importFrom(it, external = true) }
            else -> handleNotification(intent)
        }
    }

    /** I pulsanti delle notifiche: valgono solo con il gettone che conoscono le notifiche dell'app. */
    private fun handleNotification(intent: Intent) {
        val token = intent.getStringExtra(Notifications.EXTRA_TOKEN) ?: return
        if (token != vm.graph.store.notificationToken) return
        when (intent.action) {
            Notifications.ACTION_SHOW_TEXT -> vm.openTextId = intent.getStringExtra(Notifications.EXTRA_ID)
            Notifications.ACTION_ACCEPT_FILE -> intent.getStringExtra(Notifications.EXTRA_ID)?.let { vm.accept(it) }
            Notifications.ACTION_SHOW_FILE -> vm.graph.poller.refreshNow()
            Notifications.ACTION_INSTALL_UPDATE -> vm.graph.updates.launchConfirmation(this)
        }
    }

    /** Si inviano solo file di altre app («content://»), mai «file://» né i file dell'app stessa. */
    private fun shareable(uri: Uri): Boolean = uri.scheme == "content" && uri.authority != "$packageName.files"

    private fun importFrom(uri: Uri, external: Boolean) {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openInputStream(uri)?.use { input ->
                        val bytes = input.readNBytesCompat(MAX_CONFIG_BYTES + 1)
                        if (bytes.size > MAX_CONFIG_BYTES) null else String(bytes, Charsets.UTF_8)
                    }
                }.getOrNull()
            }
            if (text == null) vm.say("Non riesco a leggere il file (o è troppo grande per essere un file di configurazione).")
            else vm.previewImport(text, external)
        }
    }

    private companion object {
        const val MAX_CONFIG_BYTES = 1024 * 1024
        const val NOT_SHAREABLE = "Alcuni elementi condivisi non si possono inviare: scegli i file con «Invia file…»."
    }
}

/** Legge al massimo [limit] byte (InputStream.readNBytes c'è solo da Android 13). */
private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (out.size() < limit) {
        val n = read(buffer, 0, minOf(buffer.size, limit - out.size()))
        if (n < 0) break
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}
