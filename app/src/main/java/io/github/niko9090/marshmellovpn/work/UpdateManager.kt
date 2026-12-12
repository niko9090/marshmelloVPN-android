package io.github.niko9090.marshmellovpn.work

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import io.github.niko9090.marshmellovpn.BuildConfig
import io.github.niko9090.marshmellovpn.core.AppInfo
import io.github.niko9090.marshmellovpn.core.AppVersion
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.core.ReleaseInfo
import io.github.niko9090.marshmellovpn.core.RemoteUpdate
import io.github.niko9090.marshmellovpn.core.RemoteUpdateStatus
import io.github.niko9090.marshmellovpn.core.UpdatePhase
import io.github.niko9090.marshmellovpn.core.Sha256Sums
import io.github.niko9090.marshmellovpn.core.UpdateCheckStatus
import io.github.niko9090.marshmellovpn.core.UpdateChecker
import io.github.niko9090.marshmellovpn.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Cosa mostra la striscia degli aggiornamenti in alto. */
sealed interface UpdateUi {
    data object Idle : UpdateUi
    data class Downloading(val version: AppVersion, val fraction: Double) : UpdateUi
    data class Working(val text: String) : UpdateUi
    data class NeedsPermission(val version: AppVersion) : UpdateUi

    /**
     * Pronto da installare: serve la conferma di Android, che si apre solo dall'app in primo piano. [launchNow]: l'app
     * è davanti, la finestra si apre subito; altrimenti resta il pulsante «Installa» (e c'è la notifica).
     */
    data class NeedsConfirmation(val version: AppVersion, val launchNow: Boolean) : UpdateUi
    data class Failed(val text: String, val release: ReleaseInfo?) : UpdateUi
    data class JustUpdated(val version: String, val notes: String) : UpdateUi
    data class UpToDate(val text: String) : UpdateUi
}

/**
 * Aggiornamenti dentro l'app, come il client Windows: all'avvio e ogni 6 ore con l'app aperta guarda l'ultima release su
 * GitHub; se è più nuova la scarica (striscia «Scarico marshmelloVPN 1.0.1… 45%»), controlla l'impronta in
 * SHA256SUMS.txt e la installa con PackageInstaller. Alla riapertura dice «Fatto!».
 */
class UpdateManager(private val context: Context, private val store: Store, private val notifications: Notifications) {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        // GitHub reindirizza i download su https: un reindirizzamento verso http non si segue.
        .followSslRedirects(false)
        .build()

    private val _ui = MutableStateFlow<UpdateUi>(UpdateUi.Idle)
    val ui: StateFlow<UpdateUi> = _ui.asStateFlow()

    private val current: AppVersion = AppVersion.parse(BuildConfig.VERSION_NAME) ?: AppVersion(0, 0, 0)
    private var loop: Job? = null
    private var job: Job? = null
    private var pending: ReleaseInfo? = null
    private var sessionId = -1

    /** L'intent della finestra di conferma di Android (da lanciare dall'activity in primo piano). */
    @Volatile private var confirmIntent: Intent? = null

    /** L'app è davanti (tra onStart e onStop della sua activity). */
    @Volatile var foreground = false

    /** Manda un testo a un dispositivo dell'account (l'esito di un aggiornamento chiesto da lì); vero se è partito. */
    var sendReply: (to: String, text: String) -> Boolean = { _, _ -> false }

    /** Il nome di questo telefono nell'account. */
    var myName: () -> String = { "" }

    /** Manda un passo dell'aggiornamento (barra) a chi l'ha chiesto; vero se è partito. */
    var sendStatus: (to: String, body: ByteArray) -> Boolean = { _, _ -> false }

    private var relay: Job? = null

    /** Finché dura l'aggiornamento chiesto da [to], gli manda a che punto è (lo scaricamento ogni 10%). */
    private fun startRelay(to: String, target: String) {
        relay?.cancel()
        relay = scope.launch {
            var last: RemoteUpdateStatus? = null
            ui.collect { u ->
                val s = when (u) {
                    is UpdateUi.Downloading -> RemoteUpdateStatus(UpdatePhase.SCARICO, (u.fraction * 100).toInt(), target)
                    is UpdateUi.Working -> if (u.text == PlanciaText.VERIFYING_TEXT) RemoteUpdateStatus(UpdatePhase.VERIFICA, 100, target)
                        else if (u.text == PlanciaText.CHECKING_TEXT) null else RemoteUpdateStatus(UpdatePhase.INSTALLO, 100, target)
                    is UpdateUi.NeedsConfirmation -> RemoteUpdateStatus(UpdatePhase.CONFERMA, 100, target)
                    is UpdateUi.NeedsPermission -> RemoteUpdateStatus(UpdatePhase.ERRORE, 100, BuildConfig.VERSION_NAME, RemoteUpdate.PERMISSION_WHY)
                    is UpdateUi.Failed -> RemoteUpdateStatus(UpdatePhase.ERRORE, 100, BuildConfig.VERSION_NAME, u.text)
                    else -> null
                }
                if (s != null && RemoteUpdate.worthSending(last, s) && sendStatus(to, RemoteUpdate.statusBody(s.phase, s.percent, s.version, s.text))) last = s
                if (s != null && RemoteUpdate.isFinal(s.phase)) relay?.cancel()
            }
        }
    }

    /**
     * «Aggiorna marshmelloVPN» chiesto da un altro dispositivo: guarda GitHub; se c'è una versione nuova la scarica e la
     * installa come l'aggiornamento normale (senza conferma, se Android lo permette) e si ricorda a chi mandare l'esito;
     * altrimenti risponde subito.
     */
    fun remoteUpdate(requester: String) {
        scope.launch {
            job?.join()
            val me = BuildConfig.VERSION_NAME
            sendStatus(requester, RemoteUpdate.statusBody(UpdatePhase.CONTROLLO, 0, me))
            val release = try {
                fetchLatest()
            } catch (_: Exception) {
                sendStatus(requester, RemoteUpdate.statusBody(UpdatePhase.ERRORE, 100, me, RemoteUpdate.CHECK_WHY))
                sendReply(requester, RemoteUpdate.failedReply(myName(), RemoteUpdate.CHECK_WHY))
                return@launch
            }
            store.lastUpdateCheckEpochMs = System.currentTimeMillis()
            val result = UpdateChecker.evaluate(release, current)
            when (result.status) {
                UpdateCheckStatus.UpToDate -> {
                    sendStatus(requester, RemoteUpdate.statusBody(UpdatePhase.GIA, 100, me))
                    sendReply(requester, RemoteUpdate.upToDateReply(myName(), me))
                }
                UpdateCheckStatus.Unavailable -> {
                    sendStatus(requester, RemoteUpdate.statusBody(UpdatePhase.ERRORE, 100, me, "Non c'è una versione pubblicata."))
                    sendReply(requester, RemoteUpdate.failedReply(myName(), "Non c'è una versione pubblicata da installare."))
                }
                UpdateCheckStatus.NewerAvailable -> {
                    val newest = result.release!!
                    store.remoteUpdateBy = requester
                    store.remoteUpdateTarget = newest.version.toString()
                    store.remoteUpdateAtMs = System.currentTimeMillis()
                    startRelay(requester, newest.version.toString())
                    job = scope.launch { download(newest) }
                }
            }
        }
    }

    /** Dopo il riavvio dell'app aggiornata: «aggiornata alla …» a chi l'aveva chiesto (una volta sola). Vero se non resta niente da mandare. */
    fun replyAfterRemoteUpdate(): Boolean {
        val to = store.remoteUpdateBy
        if (to.isEmpty()) return true
        val target = AppVersion.parse(store.remoteUpdateTarget)
        val age = System.currentTimeMillis() - store.remoteUpdateAtMs
        if (target == null || age !in 0..RemoteUpdate.REPLY_MAX_AGE_MS) {
            clearRemote()
            return true
        }
        if (current < target) return true // non ancora installata: se va male lo dice [fail]
        // è l'app nuova che parla: la versione è quella che gira davvero
        if (!sendStatus(to, RemoteUpdate.statusBody(UpdatePhase.FATTO, 100, BuildConfig.VERSION_NAME))) return false
        if (!sendReply(to, RemoteUpdate.updatedReply(myName(), BuildConfig.VERSION_NAME))) return false
        clearRemote()
        return true
    }

    private fun clearRemote() {
        store.remoteUpdateBy = ""
        store.remoteUpdateTarget = ""
    }

    /** Un errore: nella striscia e, se l'aggiornamento l'aveva chiesto un altro dispositivo, a lui. */
    private fun fail(text: String, release: ReleaseInfo?) {
        _ui.value = UpdateUi.Failed(text, release)
        val to = store.remoteUpdateBy
        if (to.isNotEmpty()) {
            clearRemote()
            scope.launch { sendReply(to, RemoteUpdate.failedReply(myName(), text)) } // rete: mai sul thread principale
        }
    }

    /** All'avvio: se l'ultima installazione è andata, «Fatto! …» con le novità. */
    fun onStart() {
        // Activity ricreata mentre un aggiornamento è in corso o aspetta la conferma: non si tocca niente.
        val now = _ui.value
        if (now is UpdateUi.NeedsConfirmation || now is UpdateUi.Working || now is UpdateUi.Downloading) return
        val target = store.updatingTo ?: return
        store.updatingTo = null
        val installed = AppVersion.parse(target)
        if (installed != null && installed == current) _ui.value = UpdateUi.JustUpdated(BuildConfig.VERSION_NAME, store.updateNotes)
        cleanup()
    }

    /** Con l'app aperta: controllo subito se è passato abbastanza tempo, poi ogni 6 ore. */
    fun startPeriodic() {
        if (loop?.isActive == true) return
        loop = scope.launch {
            while (isActive) {
                val since = System.currentTimeMillis() - store.lastUpdateCheckEpochMs
                if (since >= AppInfo.CHECK_INTERVAL_MS || since < 0) check(manual = false)
                delay(AppInfo.CHECK_INTERVAL_MS.coerceAtMost(30 * 60 * 1000L))
            }
        }
    }

    fun stopPeriodic() {
        loop?.cancel()
        loop = null
    }

    fun dismiss() {
        val now = _ui.value
        if (now is UpdateUi.Downloading || now is UpdateUi.Working) return
        if (now is UpdateUi.NeedsConfirmation) {
            // Rinuncia: la sessione di PackageInstaller non resta appesa.
            runCatching { context.packageManager.packageInstaller.abandonSession(sessionId) }
            confirmIntent = null
            store.updatingTo = null
            notifications.cancelUpdateReady()
        }
        _ui.value = UpdateUi.Idle
    }

    /**
     * «Installa» (o la notifica «Aggiornamento pronto»): apre la finestra di conferma di Android. Va chiamata
     * dall'activity in primo piano. Restituisce falso se non c'è niente da confermare.
     */
    fun launchConfirmation(activity: android.app.Activity): Boolean {
        val intent = confirmIntent ?: return false
        notifications.cancelUpdateReady()
        val now = _ui.value
        if (now is UpdateUi.NeedsConfirmation) _ui.value = now.copy(launchNow = false)
        return try {
            activity.startActivity(intent)
            true
        } catch (_: Exception) {
            _ui.value = UpdateUi.Failed("Android non ha aperto la finestra di installazione.", pending)
            false
        }
    }

    /** «Controlla aggiornamenti» dal menu, o il controllo periodico. */
    fun check(manual: Boolean) {
        if (job?.isActive == true) return
        job = scope.launch {
            if (manual) _ui.value = UpdateUi.Working(PlanciaText.CHECKING_TEXT)
            val release = try {
                fetchLatest()
            } catch (e: Exception) {
                if (manual) _ui.value = UpdateUi.Failed("Non riesco a controllare gli aggiornamenti: ${e.message ?: "nessuna risposta"}.", null)
                return@launch
            }
            store.lastUpdateCheckEpochMs = System.currentTimeMillis()
            val result = UpdateChecker.evaluate(release, current)
            when (result.status) {
                UpdateCheckStatus.NewerAvailable -> download(result.release!!)
                UpdateCheckStatus.UpToDate -> if (manual) _ui.value = UpdateUi.UpToDate("marshmelloVPN è aggiornata: questa è l'ultima versione (${BuildConfig.VERSION_NAME}).")
                UpdateCheckStatus.Unavailable -> if (manual) _ui.value = UpdateUi.Failed("Non ho trovato una versione pubblicata da installare.", null)
            }
        }
    }

    /** Riprova dopo un errore o dopo aver dato il permesso di installare app. */
    fun retry() {
        val r = pending
        if (r == null) {
            check(manual = true)
            return
        }
        if (job?.isActive == true) return
        job = scope.launch { download(r) }
    }

    private fun fetchLatest(): ReleaseInfo? {
        val request = Request.Builder().url(AppInfo.LATEST_RELEASE_API_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "marshmelloVPN-Android/${BuildConfig.VERSION_NAME}")
            .build()
        http.newCall(request).execute().use { r ->
            if (r.code == 404) return null
            if (!r.isSuccessful) throw IOException("GitHub ha risposto ${r.code}")
            return UpdateChecker.parseLatestRelease(r.body?.string() ?: "")
        }
    }

    private fun download(release: ReleaseInfo) {
        pending = release
        val apk = release.apkAsset
        val sums = release.checksumsAsset
        if (apk == null || sums == null) {
            fail("La versione ${release.version} non ha il file da installare o le impronte: scaricala dalla pagina delle release.", release)
            return
        }
        val dir = File(context.cacheDir, "aggiornamento").apply { mkdirs() }
        val file = File(dir, ReleaseInfo.apkName(release.version))
        try {
            _ui.value = UpdateUi.Downloading(release.version, 0.0)
            val expected = Sha256Sums.parse(get(sums.downloadUrl).use { it.body?.string() })[apk.name]
                ?: throw IOException("in SHA256SUMS.txt manca l'impronta di ${apk.name}")
            get(apk.downloadUrl).use { r ->
                val body = r.body ?: throw IOException("risposta vuota")
                val total = body.contentLength().takeIf { it > 0 } ?: apk.size
                body.byteStream().use { input ->
                    file.outputStream().use { out ->
                        val buffer = ByteArray(64 * 1024)
                        var done = 0L
                        var lastShown = -1
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                            done += n
                            val pct = if (total > 0) (done * 100 / total).toInt() else 0
                            if (pct != lastShown) {
                                lastShown = pct
                                _ui.value = UpdateUi.Downloading(release.version, if (total > 0) done.toDouble() / total else 0.0)
                            }
                        }
                    }
                }
            }
            _ui.value = UpdateUi.Working(PlanciaText.VERIFYING_TEXT)
            if (!Sha256Sums.verify(file, expected)) {
                file.delete()
                fail("Il file scaricato non corrisponde all'impronta pubblicata: aggiornamento annullato.", release)
                return
            }
            install(release, file)
        } catch (e: Exception) {
            file.delete()
            fail("Aggiornamento non riuscito: ${e.message ?: "errore di rete"}.", release)
        }
    }

    private fun get(url: String): okhttp3.Response {
        val r = http.newCall(Request.Builder().url(url).header("User-Agent", "marshmelloVPN-Android/${BuildConfig.VERSION_NAME}").build()).execute()
        if (!r.isSuccessful) {
            r.close()
            throw IOException("il download ha risposto ${r.code}")
        }
        return r
    }

    private fun install(release: ReleaseInfo, file: File) {
        if (!context.packageManager.canRequestPackageInstalls()) {
            _ui.value = UpdateUi.NeedsPermission(release.version)
            store.remoteUpdateBy.takeIf { it.isNotEmpty() }?.let { to ->
                clearRemote()
                sendReply(to, RemoteUpdate.failedReply(myName(), RemoteUpdate.PERMISSION_WHY))
            }
            return
        }
        _ui.value = UpdateUi.Working(PlanciaText.installingText(release.version))
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        sessionId = id
        installer.openSession(id).use { session ->
            session.openWrite("marshmelloVPN.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            store.updatingTo = release.version.toString()
            store.updateNotes = release.notes
            val intent = Intent(context, InstallResultReceiver::class.java).setAction(InstallResultReceiver.ACTION)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(context, id, intent, flags)
            session.commit(pi.intentSender)
        }
        _ui.value = UpdateUi.Working(PlanciaText.CONFIRM_TEXT)
    }

    /** Il risultato di PackageInstaller (dal [InstallResultReceiver]); [confirm] è la finestra di conferma di Android. */
    fun onInstallResult(status: Int, message: String?, confirm: Intent?) {
        when (status) {
            PackageInstaller.STATUS_SUCCESS -> {
                confirmIntent = null
                notifications.cancelUpdateReady()
                cleanup()
            }
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                if (confirm == null) {
                    fail("Android non ha dato la finestra di installazione.", pending)
                    return
                }
                confirmIntent = confirm
                val version = pending?.version ?: current
                // Da dietro Android non apre finestre: notifica e pulsante «Installa» nella striscia.
                _ui.value = UpdateUi.NeedsConfirmation(version, launchNow = foreground)
                if (!foreground) notifications.updateReady(version.toString())
                // Chiesto da un altro dispositivo: gli si dice che sul telefono serve un tocco (l'esito arriva dopo).
                store.remoteUpdateBy.takeIf { it.isNotEmpty() }?.let { to ->
                    scope.launch { sendReply(to, RemoteUpdate.confirmReply(myName(), version.toString())) }
                }
            }
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                confirmIntent = null
                notifications.cancelUpdateReady()
                store.updatingTo = null
                fail("Installazione annullata.", pending)
            }
            else -> {
                confirmIntent = null
                notifications.cancelUpdateReady()
                store.updatingTo = null
                fail("Installazione non riuscita${message?.let { ": $it" } ?: ""}.", pending)
            }
        }
    }

    /** Apre le impostazioni di Android per consentire a marshmelloVPN di installare app. */
    fun permissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun cleanup() {
        File(context.cacheDir, "aggiornamento").deleteRecursively()
    }
}
