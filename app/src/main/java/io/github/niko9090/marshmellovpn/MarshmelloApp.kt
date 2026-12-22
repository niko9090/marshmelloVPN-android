package io.github.niko9090.marshmellovpn

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.util.Log
import io.github.niko9090.marshmellovpn.core.AccountSession
import io.github.niko9090.marshmellovpn.core.CleartextPolicy
import io.github.niko9090.marshmellovpn.core.DeviceNames
import io.github.niko9090.marshmellovpn.core.Doh
import io.github.niko9090.marshmellovpn.core.FileAddressMemory
import io.github.niko9090.marshmellovpn.core.RetryCause
import io.github.niko9090.marshmellovpn.core.LogBook
import io.github.niko9090.marshmellovpn.core.Reconfirm
import io.github.niko9090.marshmellovpn.core.ServerAddress
import io.github.niko9090.marshmellovpn.core.SyncClient
import io.github.niko9090.marshmellovpn.core.WireGuardKeys
import io.github.niko9090.marshmellovpn.data.Accounts
import io.github.niko9090.marshmellovpn.data.Store
import io.github.niko9090.marshmellovpn.vpn.LocalNetworks
import io.github.niko9090.marshmellovpn.vpn.TailscaleBridge
import io.github.niko9090.marshmellovpn.vpn.TunnelManager
import io.github.niko9090.marshmellovpn.vpn.Waker
import io.github.niko9090.marshmellovpn.work.InboxJob
import io.github.niko9090.marshmellovpn.work.Notifications
import io.github.niko9090.marshmellovpn.work.Poller
import io.github.niko9090.marshmellovpn.work.Transfers
import io.github.niko9090.marshmellovpn.work.UpdateManager
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.io.File
import java.net.InetAddress

/** Tutti i pezzi dell'app, creati una volta per processo. */
class AppGraph(private val app: Application) {
    /** Un errore imprevisto in un lavoro di fondo non deve chiudere l'app (e con lei la VPN). */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, _ -> })
    val store = Store(app)
    val notifications = Notifications(app) { store.notificationToken }
    val networks = LocalNetworks(app)

    /** Il registro che l'utente può condividere dal menu («Condividi registro»): tunnel, relay e riconferma. */
    val logBook = LogBook(File(app.filesDir, "registro.txt"))
    /**
     * L'indirizzo del server della VPN (e del relay, e della riconferma): DNS delle reti vere, poi DNS-over-HTTPS, poi
     * l'ultimo IP buono salvato. Mai il DNS del tunnel.
     */
    val addresses = ServerAddress(
        network = { host -> networks.ipv4OnRealNetworks(host) },
        doh = { host -> Doh.lookup(host, networks.dohClient()) },
        memory = FileAddressMemory(File(app.filesDir, "indirizzi-server.txt")),
    )
    val tunnel = TunnelManager(app, store, networks, addresses, logBook)
    val tailscale = TailscaleBridge(app, store, networks)

    /** Perché serve di nuovo l'accesso (null = non serve). */
    private val _signInNeeded = MutableStateFlow(if (store.needsSignIn) store.signInReason.ifEmpty { SIGN_IN_AGAIN } else null)
    val signInNeeded: StateFlow<String?> = _signInNeeded.asStateFlow()

    val session = AccountSession(
        vault = store,
        deviceLabel = { store.profile?.deviceName ?: defaultPhoneName() },
        onSignInRequired = { reason ->
            store.signInReason = reason
            store.needsSignIn = true
            _signInNeeded.value = reason
        },
    )
    val accounts = Accounts(store, session)
    val waker = Waker(store, networks, tunnel)
    val transfers = Transfers(app, store, session, notifications, scope)
    val poller = Poller(store, session, tunnel, transfers, waker, notifications) { line -> runCatching { logBook.add(line) } }
    val updates = UpdateManager(app, store, notifications)

    /**
     * La riconferma del profilo (rdpm-sync 1.4.0): finché la VPN è voluta (anche col tunnel che non risponde) il telefono
     * chiede di nuovo il suo profilo al server, 1 minuto dopo l'accensione e poi ogni 15 minuti, sempre dalla rete vera
     * e mai dal tunnel. Un indirizzo nuovo (dalla plancia del server) rimette su il tunnel.
     */
    val reconfirm = Reconfirm(
        session = session,
        outsideClient = {
            networks.internetNetwork()?.let { net ->
                Reconfirm.outsideClient(store.serverUrl, net.socketFactory) { host ->
                    // Il DNS della rete vera (0.0.0.0 e 127.x valgono come «non risolto»); se non risponde, o filtra il
                    // nome, il DNS-over-HTTPS o l'IP salvato.
                    runCatching { net.getAllByName(host).filter { ServerAddress.usable(host, it) } }.getOrNull().orEmpty().ifEmpty {
                        addresses.find(host, useNetwork = false)?.let { runCatching { InetAddress.getByName(it.ip) }.getOrNull() }
                            ?.let { listOf(it) }.orEmpty()
                    }
                }
            }
        },
        inAccount = { store.signedIn && !store.needsSignIn },
        readProfile = { store.profile },
        saveProfile = { store.profile = it },
        publicKey = { store.privateKey()?.let { runCatching { WireGuardKeys.publicKeyFromPrivate(it) }.getOrNull() } },
        onTunnelChanged = { tunnel.profileChanged() },
        // Il server ha il telefono nell'account: via la scheda «Registra di nuovo», e la plancia si aggiorna.
        onConfirmed = { poller.phoneRegistered() },
        // Stessa etichetta delle righe del tunnel nel registro di Android (logcat).
        log = { line ->
            runCatching { Log.i("marshmelloVPN", line) }
            runCatching { logBook.add(line) }
        },
    )

    fun signInFixed() {
        store.needsSignIn = false
        store.signInReason = ""
        _signInNeeded.value = null
        notifications.cancelSignInNeeded()
        poller.refreshNow()
    }

    fun defaultPhoneName(): String = DeviceNames.phoneName(Build.MODEL, Build.MANUFACTURER)

    fun start() {
        SyncClient.userAgent = "marshmelloVPN-Android/${BuildConfig.VERSION_NAME}"
        // «http://» solo dentro il tunnel acceso (N1 e N1-bis delle revisioni).
        SyncClient.cleartextRoute = { host -> CleartextPolicy.route(host, tunnel.isUp, tunnel.tunnelNetworks()) }
        notifications.createChannels()
        tunnel.onProblem = { text -> if (text != null) notifications.vpnProblem(text) else notifications.cancelVpnProblem() }
        tunnel.onExitProblem = { text -> if (text != null) notifications.exitProblem(text) else notifications.cancelExitProblem() }
        tunnel.onStopped = { permissionLost -> tailscale.afterStop(permissionLost) }
        networks.start()
        // «Aggiorna marshmelloVPN» fra i dispositivi dell'account: il comando arriva dai trasferimenti, l'esito torna come testo
        transfers.onUpdateCommand = { from -> updates.remoteUpdate(from) }
        updates.sendReply = { to, text -> transfers.sendQuietText(to, text) }
        updates.myName = { transfers.myName() }
        updates.sendStatus = { to, body -> transfers.sendStatus(to, body) }
        // dopo un aggiornamento chiesto da lontano: «aggiornata alla …» (si riprova per qualche minuto se la rete non c'è ancora)
        scope.launch(Dispatchers.IO) {
            repeat(20) {
                delay(15_000)
                if (updates.replyAfterRemoteUpdate()) return@launch
            }
        }
        // I file a pezzi lasciati a metà riprendono da soli (tranne quelli in pausa).
        transfers.start()
        poller.start(scope)
        // La riconferma gira finché la VPN è voluta (ogni fase tranne spenta e «mi scollego»); ogni giro va su
        // Dispatchers.IO, mai sul thread principale.
        scope.launch { reconfirm.whileWanted(tunnel.state.map { it.phase }) }
        // Android accende la VPN da solo («VPN sempre attiva»): uso il profilo salvato. Se non va, i nuovi tentativi
        // partono da soli (connectAlwaysOn) e la notifica lo dice.
        TunnelManager.setAlwaysOnHandler {
            scope.launch(Dispatchers.IO) {
                if (store.setupComplete && !tunnel.isUp) {
                    tunnel.connectAlwaysOn()?.let { if (!tunnel.retrying) notifications.vpnProblem(it) }
                }
            }
        }
        // Lo schermo sbloccato: se la VPN è voluta ma giù, un tentativo subito (Android lo manda solo a chi si registra
        // mentre l'app gira; con l'app chiusa ci pensano la sveglia e l'avvio dell'app).
        runCatching {
            val unlock = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_USER_PRESENT) tunnel.retryNow(RetryCause.Unlock)
                }
            }
            val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                app.registerReceiver(unlock, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                app.registerReceiver(unlock, filter)
            }
        }
        // L'app si è appena avviata (anche da sola, per esempio dopo che Android l'ha chiusa): con la VPN voluta ma giù
        // si prova subito a riaccenderla.
        tunnel.retryNow(RetryCause.ProcessStart)
    }
}

private const val SIGN_IN_AGAIN = "Il server ha rifiutato la password salvata (forse è cambiata): accedi di nuovo."

class MarshmelloApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        graph.start()
        // I file in arrivo anche con l'app chiusa e la VPN spenta: Android sveglia l'app ogni 15 minuti circa.
        InboxJob.schedule(this)
    }
}
