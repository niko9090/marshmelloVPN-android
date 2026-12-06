package io.github.niko9090.marshmellovpn.vpn

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import io.github.niko9090.marshmellovpn.core.EndpointPolicy
import io.github.niko9090.marshmellovpn.core.ExitCheckCause
import io.github.niko9090.marshmellovpn.core.ExitState
import io.github.niko9090.marshmellovpn.core.ExitVerdict
import io.github.niko9090.marshmellovpn.core.ExitWatch
import io.github.niko9090.marshmellovpn.core.HomeProbe
import io.github.niko9090.marshmellovpn.core.LateClose
import io.github.niko9090.marshmellovpn.core.LateCloseVerdict
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.core.TunnelPhase
import io.github.niko9090.marshmellovpn.core.TunnelPlan
import io.github.niko9090.marshmellovpn.core.TunnelSnapshot
import io.github.niko9090.marshmellovpn.core.VpnDefaults
import io.github.niko9090.marshmellovpn.core.VpnEndpointChoice
import io.github.niko9090.marshmellovpn.core.VpnExit
import io.github.niko9090.marshmellovpn.core.VpnStop
import io.github.niko9090.marshmellovpn.core.WireGuardConfig
import io.github.niko9090.marshmellovpn.data.Store
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Instant

/**
 * Il tunnel WireGuard del telefono (GoBackend, in user space). Sceglie da solo l'endpoint di casa o quello pubblico: casa
 * solo se dimostrata con [HomeProbe] (R1), di nuovo solo quando cambiano le reti locali (R2), e l'altro quando dopo 20
 * secondi il server non ha risposto. Con «Uscita da casa» manda tutto il traffico al server e prova che Internet
 * risponda. Un nostro cambio di profilo non lascia mai la VPN spenta (R3).
 */
class TunnelManager(private val context: Context, private val store: Store, private val networks: LocalNetworks) {
    private val backend: GoBackend by lazy { GoBackend(context.applicationContext) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _state = MutableStateFlow(TunnelSnapshot())
    val state: StateFlow<TunnelSnapshot> = _state.asStateFlow()

    private val _exit = MutableStateFlow(ExitState.Spenta)
    val exit: StateFlow<ExitState> = _exit.asStateFlow()

    /** Avvisi da mostrare una volta (per esempio «Uscita da casa spenta…»). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    @Volatile private var base: WireGuardConfig? = null
    @Volatile private var useLan = false
    @Volatile private var exitApplied = false
    /** Quando il profilo attuale è salito (da qui partono i 20 secondi per cambiare endpoint). */
    @Volatile private var appliedAt = 0L

    /** Un handshake da questo istante in poi è una risposta al profilo attuale (preso prima di `setState`). */
    @Volatile private var handshakeFloor = 0L
    @Volatile private var reconfiguring = false
    /** Rimedio in corso al tunnel spento dal servizio VPN vecchio (vedi `onStateChange`), il cambio rimediato e quando. */
    @Volatile private var recovering = false
    @Volatile private var recoveredSwitch = -1L
    private val recoveries = ArrayDeque<Long>()

    /** Il numero dell'ultimo nostro cambio (R3: un rimedio per cambio) e il profilo che GoBackend ha su adesso. */
    @Volatile private var switchId = 0L
    @Volatile private var appliedConfig: Config? = null

    /** Le reti locali per cui vale la scelta dell'endpoint (R2) e l'ultima prova di casa con la sua chiave (R1). */
    @Volatile private var chosenFor: String? = null
    @Volatile private var probedFor: String? = null
    @Volatile private var probedOk = false

    /** Cambi della rete di sicurezza fatti di fila senza un handshake su nessuno dei due endpoint (vedi [EndpointPolicy.toggleDelay]). */
    @Volatile private var togglesWithoutHandshake = 0
    /**
     * Quando è finito l'ultimo cambio di profilo fatto con il tunnel già su, o l'ultimo collegamento subito dopo un nostro
     * spegnimento (non un primo collegamento a freddo): vedi [LateClose].
     */
    @Volatile private var switchedAt = 0L
    /** Quando l'abbiamo spenta noi l'ultima volta («Scollega», importazione, cambio di account, «Registra di nuovo»). */
    @Volatile private var stoppedAt = 0L

    /** La prova dell'uscita in corso (con i suoi nuovi tentativi), chi l'ha chiesta e se la notifica è fuori. */
    private val exitLock = Any()
    private var exitJob: Job? = null
    @Volatile private var exitCause: ExitCheckCause? = null
    @Volatile private var exitNotified = false
    /** L'app è davanti: statistiche più spesso, e la VPN spenta da fuori si dice nell'app invece che con la notifica. */
    @Volatile private var foreground = false
    private var pollJob: Job? = null
    private var networkJob: Job? = null
    private var retryJob: Job? = null

    /**
     * Il tunnel è caduto da solo (riconfigurazione non riuscita, o spento da fuori con l'app dietro): l'Application lo
     * notifica. null dopo un collegamento riuscito: la notifica di prima si toglie.
     */
    @Volatile var onProblem: (String?) -> Unit = {}

    /** L'uscita da casa non raggiunge Internet: testo da notificare, oppure null per togliere la notifica. */
    @Volatile var onExitProblem: (String?) -> Unit = {}

    /**
     * La VPN si è spenta del tutto: «Scollega» dell'utente, spenta da fuori o giù da sola (resa dopo tre rimedi, cambio non
     * riuscito), per lo scambio con Tailscale. Riceve se il permesso VPN è passato a un'altra app; restituisce true se
     * Tailscale è stato riacceso.
     */
    @Volatile var onStopped: (permissionLost: Boolean) -> Boolean = { false }

    private val tunnel = object : Tunnel {
        override fun getName(): String = VpnDefaults.TUNNEL_NAME

        override fun onStateChange(newState: Tunnel.State) {
            // Spenta da fuori (un'altra VPN, Android): non va riaccesa all'avvio, e si dice perché. Durante un cambio di
            // profilo è normale.
            if (newState == Tunnel.State.DOWN && !reconfiguring && _state.value.phase == TunnelPhase.Up) {
                // Subito dopo un nostro cambio di profilo (con il tunnel già su), o un collegamento che segue di poco un
                // nostro spegnimento, non è stato nessuno da fuori: è il servizio VPN vecchio di GoBackend che si chiude in
                // ritardo e si porta via il tunnel nuovo. Si rimette su, una volta per cambio (R3), ma non se il permesso
                // VPN è passato a un'altra app (N7); dopo tre rimedi in un minuto ci si arrende e lo si dice.
                val now = System.currentTimeMillis()
                // Con un'altra VPN già accesa il permesso è suo: allora niente `prepare`, che glielo toglierebbe. Si sa solo
                // da Android 11; prima la nostra rete appena chiusa sembrerebbe di un'altra app (I-1.0.2-a).
                val permission = !foreignVpnNow() && runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
                val recent = synchronized(recoveries) { LateClose.recentCount(recoveries, now) }
                when (LateClose.verdict(now - switchedAt, switchId, recoveredSwitch, recent, permission)) {
                    LateCloseVerdict.Recover -> {
                        recoveredSwitch = switchId
                        synchronized(recoveries) {
                            recoveries.addLast(now)
                            while (recoveries.size > LateClose.MAX_RECOVERIES) recoveries.removeFirst()
                        }
                        recovering = true
                        scope.launch { recoverAfterLateClose() }
                        return
                    }
                    LateCloseVerdict.AlreadyRecovering -> return
                    LateCloseVerdict.GiveUp -> {
                        lost(LateClose.GIVE_UP_TEXT)
                        return
                    }
                    LateCloseVerdict.Outside -> Unit
                }
                // Se il permesso VPN non è più nostro (un'altra app VPN, per esempio Tailscale con «VPN sempre attiva», oppure
                // «Disconnetti» nelle impostazioni di Android) si dice che cosa controllare; il motivo resta anche nella
                // schermata, per chi apre l'app più tardi.
                val notice = VpnStop.closedFromOutside(permissionLost = !permission, foreground = foreground)
                store.vpnWanted = false
                stopPolling()
                base = null
                appliedConfig = null
                _state.value = TunnelSnapshot(TunnelPhase.Error, error = notice.text)
                _exit.value = ExitState.Spenta
                stopExitWatch()
                _notices.tryEmit(notice.text)
                if (notice.notify) onProblem(notice.text)
                onStopped(!permission)
            }
        }
    }

    init {
        networks.addListener { onNetworkChanged() }
    }

    val isUp: Boolean get() = _state.value.phase == TunnelPhase.Up

    /**
     * Le reti che adesso passano dal tunnel (AllowedIPs del profilo applicato, con l'uscita da casa anche 0.0.0.0/0);
     * vuoto se la VPN non è su. Servono a decidere quando si può usare un server «http://». Vuoto anche mentre il tunnel
     * si riconfigura o si rimette su (N5): per un attimo è giù e una richiesta uscirebbe dalla rete del momento.
     */
    fun tunnelNetworks(): List<String> {
        val b = base ?: return emptyList()
        if (!isUp || reconfiguring || recovering) return emptyList()
        return WireGuardConfig.splitList(TunnelPlan.build(b, useLan, exitApplied).allowedIPs)
    }

    /** Intent per il permesso VPN di Android, o null se c'è già. */
    fun permissionIntent(): Intent? = VpnService.prepare(context)

    /** L'app è davanti (o no): con l'app davanti le statistiche si aggiornano ogni 2 secondi, altrimenti ogni 15. */
    fun setForeground(front: Boolean) {
        foreground = front
    }

    /** Accende il tunnel con il profilo salvato. Restituisce null se va, altrimenti il motivo in italiano. */
    suspend fun connect(): String? = connectIf { true }

    /**
     * Accensione automatica (avvio del telefono): non con la VPN di un'altra app già accesa, perché `prepare` le
     * toglierebbe il posto. Restituisce null anche quando non prova.
     */
    suspend fun connectAutomatic(): String? = connectIf { !foreignVpnNow() }

    /** Un'altra app ha la VPN accesa (si sa solo da Android 11, vedi [LateClose.foreignVpn]). */
    private fun foreignVpnNow(): Boolean = LateClose.foreignVpn(Build.VERSION.SDK_INT, networks.otherVpnActive())

    /** Accende solo se [condition] è ancora vera dentro il mutex (per i nuovi tentativi automatici). */
    private suspend fun connectIf(condition: () -> Boolean): String? = withContext(Dispatchers.IO) {
        var done = false
        val error = mutex.withLock {
            if (!condition()) null else connectLocked().also { done = it == null }
        }
        if (done && exitApplied) startExitCheck(ExitCheckCause.Automatic)
        error
    }

    private fun connectLocked(): String? {
        val profile = store.profile
        val key = store.privateKey()
        if (profile == null || key == null || !profile.isComplete(true)) {
            return fail("Il telefono non è ancora registrato nella VPN.")
        }
        if (VpnService.prepare(context) != null) {
            return fail(VpnStop.PERMISSION_NEEDED)
        }
        val config = profile.toConfig(key)
        val problems = config.validate()
        if (problems.isNotEmpty()) return fail(problems.first())
        base = config
        _state.value = TunnelSnapshot(TunnelPhase.Starting, profile.shortAddress)
        // R1: l'endpoint di casa solo se dimostrato (prova dal Wi-Fi, al massimo 3 s); la scelta vale per queste reti.
        val locals = networks.current()
        chosenFor = localKey(locals)
        togglesWithoutHandshake = 0
        val lan = provenHome(config, locals)
        _state.update { it.copy(usingLan = lan) }
        // Subito dopo un nostro spegnimento il servizio VPN vecchio di GoBackend può non essersi ancora chiuso: si aspetta,
        // altrimenti la libreria lo riusa e quando si chiude si porta via il tunnel nuovo.
        val sinceStop = System.currentTimeMillis() - stoppedAt
        val wait = LateClose.waitBeforeConnect(sinceStop)
        if (wait > 0) Thread.sleep(wait)
        val error = apply(store.exitWanted, lan)
        if (error != null) return fail(error)
        // Se si chiude lo stesso in ritardo, il rimedio di LateClose lo rimette su invece di dire «spenta da fuori».
        if (LateClose.armsAfterConnect(sinceStop)) markSwitch()
        store.vpnWanted = true
        _state.value = TunnelSnapshot(TunnelPhase.Up, profile.shortAddress, startedAt = Instant.now(), usingLan = useLan)
        startPolling()
        onProblem(null)
        return null
    }

    /** Spegne il tunnel. [byUser]: l'utente non lo vuole più acceso (niente riaccensione all'avvio). */
    suspend fun disconnect(byUser: Boolean = true) = withContext(Dispatchers.IO) { mutex.withLock { disconnectLocked(byUser) } }

    private fun disconnectLocked(byUser: Boolean) {
        if (byUser) {
            store.vpnWanted = false
            retryJob?.cancel()
        }
        stopPolling()
        _state.update { it.copy(phase = TunnelPhase.Stopping) }
        try {
            reconfiguring = true
            backend.setState(tunnel, Tunnel.State.DOWN, null)
        } catch (_: Exception) {
        } finally {
            reconfiguring = false
            // GoBackend ha chiesto al suo servizio VPN di chiudersi (stopSelf): la chiusura vera arriva un po' dopo.
            stoppedAt = System.currentTimeMillis()
        }
        base = null
        appliedConfig = null
        _state.value = TunnelSnapshot()
        _exit.value = ExitState.Spenta
        stopExitWatch()
        if (byUser) onStopped(false)
    }

    /** «Uscita da casa»: si ricorda la scelta e, se la VPN è accesa, cambia subito il profilo. */
    suspend fun setExit(on: Boolean): Unit = withContext(Dispatchers.IO) { setExitBlocking(on) }

    private suspend fun setExitBlocking(on: Boolean) {
        store.exitWanted = on
        if (!on) stopExitWatch()
        if (!isUp) {
            _exit.value = ExitState.Spenta
            return
        }
        // Solo questa prova (subito dopo il tocco dell'utente) può spegnere l'uscita se Internet non risponde.
        val error = mutex.withLock { if (base == null) null else reapply(on, cause = ExitCheckCause.User) }
        if (error != null) {
            // Se il cambio non riesce si rimette su il profilo di prima (R3): la scelta salvata torna a quello che è
            // davvero applicato (altrimenti interruttore spento con l'uscita ancora attiva, o il contrario).
            if (isUp) store.exitWanted = exitApplied
            _notices.tryEmit("Non sono riuscito a cambiare l'uscita: $error")
        }
    }

    /**
     * GoBackend cambia profilo spegnendo il suo servizio VPN e, se non si è ancora chiuso, lo riusa per il tunnel nuovo:
     * quando poi il servizio vecchio si chiude, spegne anche il tunnel nuovo. Si lascia finire la chiusura e si rimette su
     * lo stesso profilo (questa volta con un servizio nuovo).
     */
    private suspend fun recoverAfterLateClose() {
        try {
            delay(RECOVER_DELAY_MS)
            mutex.withLock { if (base != null && isUp) reapply(exitApplied) }
        } finally {
            recovering = false
        }
    }

    /**
     * Mette su il tunnel con l'endpoint [lan] e l'uscita [exit]. Va chiamata col mutex. Con il tunnel già su (un cambio di
     * profilo, R3): prima giù, poi l'attesa che il servizio VPN vecchio di GoBackend si chiuda (come per «Collega»), poi
     * su; altrimenti la libreria riusa il servizio che si sta chiudendo e la chiusura si porta via il tunnel nuovo. Se il
     * profilo nuovo non sale si rimette quello di prima: un nostro cambio non lascia mai la VPN spenta.
     */
    private fun apply(exit: Boolean, lan: Boolean = useLan): String? {
        val b = base ?: return "Profilo mancante."
        val plan = TunnelPlan.build(b, lan, exit)
        return try {
            val config = Config.parse(ByteArrayInputStream(plan.toWgQuick().toByteArray(Charsets.UTF_8)))
            reconfiguring = true
            val previous = if (runCatching { backend.getState(tunnel) == Tunnel.State.UP }.getOrDefault(false)) appliedConfig else null
            if (previous != null) {
                backend.setState(tunnel, Tunnel.State.DOWN, null)
                stoppedAt = System.currentTimeMillis()
                Thread.sleep(LateClose.SETTLE_MS)
            }
            val before = System.currentTimeMillis()
            try {
                up(config)
            } catch (e: Exception) {
                if (previous != null && runCatching { up(previous) }.isSuccess) {
                    // Di nuovo su con il profilo di prima: la rete di sicurezza dei 20 secondi riparte da qui, e una chiusura
                    // tardiva subito dopo si rimedia come dopo ogni nostro cambio.
                    handshakeFloor = before
                    appliedAt = System.currentTimeMillis()
                    markSwitch()
                    _state.update { if (it.phase == TunnelPhase.Up) it.copy(lastHandshake = null) else it }
                }
                throw e
            }
            appliedConfig = config
            useLan = lan
            exitApplied = exit
            handshakeFloor = before
            appliedAt = System.currentTimeMillis()
            _exit.value = if (exit) ExitState.InVerifica else ExitState.Spenta
            _state.update { if (it.phase == TunnelPhase.Up) it.copy(usingLan = lan, lastHandshake = null) else it }
            null
        } catch (e: BackendException) {
            explain(e)
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        } finally {
            reconfiguring = false
        }
    }

    /**
     * Accende il tunnel con [config]. Se Android non fa ripartire il servizio VPN entro 2 secondi (succede sui telefoni
     * lenti) GoBackend rinuncia: un secondo tentativo di solito va.
     */
    private fun up(config: Config) {
        try {
            backend.setState(tunnel, Tunnel.State.UP, config)
        } catch (e: BackendException) {
            if (e.reason != BackendException.Reason.UNABLE_TO_START_VPN) throw e
            Thread.sleep(RETRY_SWITCH_MS)
            backend.setState(tunnel, Tunnel.State.UP, config)
        }
    }

    /**
     * Rimette su il tunnel fuori da `connect` (rete, endpoint, uscita). Va chiamata col mutex. Se non riesce e il tunnel
     * è rimasto giù, lo stato lo dice e si riprova più tardi: mai «Collegata» con il tunnel spento.
     */
    private fun reapply(exit: Boolean, lan: Boolean = useLan, cause: ExitCheckCause = ExitCheckCause.Automatic): String? {
        val error = apply(exit, lan) ?: run {
            markSwitch()
            // Con l'uscita il profilo nuovo va riprovato («Sto provando se Internet risponde…» non resta lì per sempre).
            if (exit) startExitCheck(cause)
            return null
        }
        val down = runCatching { backend.getState(tunnel) == Tunnel.State.DOWN }.getOrDefault(true)
        if (down) lost(error)
        return error
    }

    /**
     * Il tunnel è caduto da solo: stato «problema», avviso e nuovi tentativi se l'utente la vuole accesa. Tailscale, se
     * l'avevamo spento noi, si riaccende: allora niente nuovi tentativi, il posto resta a lui finché l'utente preme
     * «Collega» ([VpnStop.afterLost]).
     */
    private fun lost(reason: String) {
        stopPolling()
        base = null
        appliedConfig = null
        val plan = VpnStop.afterLost(reason, tailscaleRestored = onStopped(false), wanted = store.vpnWanted)
        if (store.vpnWanted != plan.wanted) store.vpnWanted = plan.wanted
        _state.value = TunnelSnapshot(TunnelPhase.Error, error = plan.text)
        _exit.value = ExitState.Spenta
        stopExitWatch()
        onProblem(plan.text)
        if (plan.retry) scheduleRetry() else retryJob?.cancel()
    }

    /** Dopo un'accensione automatica non riuscita (avvio del telefono): nuovi tentativi se la VPN è voluta. */
    fun retryLater() {
        if (store.vpnWanted && _state.value.phase == TunnelPhase.Error) scheduleRetry()
    }

    /** Riprova ad accendere dopo 30 s, 1, 2 e 5 minuti, finché l'utente la vuole accesa e non si è già riaccesa. */
    private fun scheduleRetry() {
        retryJob?.cancel()
        retryJob = scope.launch {
            for (seconds in listOf(30L, 60L, 120L, 300L)) {
                delay(seconds * 1_000)
                // Con la VPN di un'altra app accesa (per esempio Tailscale riacceso) non si riprova: `prepare` le toglierebbe il posto.
                val error = connectIf { store.vpnWanted && _state.value.phase == TunnelPhase.Error && !foreignVpnNow() }
                if (error == null) return@launch
            }
        }
    }

    private fun fail(message: String): String {
        _state.value = TunnelSnapshot(TunnelPhase.Error, error = message)
        return message
    }

    private fun explain(e: BackendException): String = when (e.reason) {
        BackendException.Reason.VPN_NOT_AUTHORIZED -> "Android non ha dato il permesso VPN a marshmelloVPN."
        BackendException.Reason.DNS_RESOLUTION_FAILURE -> "Non trovo l'indirizzo del server della VPN (controlla la connessione a Internet)."
        BackendException.Reason.UNABLE_TO_START_VPN, BackendException.Reason.TUN_CREATION_ERROR ->
            "Android non ha acceso la VPN (forse c'è un'altra VPN sempre attiva)."
        else -> "La VPN non si è accesa (${e.reason.name.lowercase()})."
    }

    // ---------- statistiche e scelta dell'endpoint ----------

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                poll()
                delay(if (foreground) 2_000 else 15_000)
            }
        }
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
    }

    private suspend fun poll() {
        if (!isUp) return
        // La libreria non protegge la sua tabella dei tunnel: niente statistiche durante una riconfigurazione.
        if (!mutex.tryLock()) return
        val stats = try {
            // Rete di sicurezza: «Collegata» ma il tunnel è giù (riaccensione non riuscita fuori dal nostro controllo).
            if (isUp && base != null && !recovering && backend.getState(tunnel) == Tunnel.State.DOWN) {
                lost("il tunnel non è più acceso.")
                return
            }
            backend.getStatistics(tunnel)
        } catch (_: Exception) {
            return
        } finally {
            mutex.unlock()
        }
        val peer = stats.peers().firstOrNull()?.let { stats.peer(it) }
        val hs = peer?.latestHandshakeEpochMillis()?.takeIf { it > 0 }
        _state.update {
            if (it.phase != TunnelPhase.Up) it
            else it.copy(lastHandshake = hs?.let(Instant::ofEpochMilli), rxBytes = stats.totalRx(), txBytes = stats.totalTx(), usingLan = useLan)
        }
        // Rete di sicurezza: nessuna risposta dal server da 20 secondi con questo endpoint, provo l'altro (casa ↔ Internet).
        val b = base ?: return
        val seen = hs != null && hs >= handshakeFloor
        if (seen) togglesWithoutHandshake = 0
        val hint = VpnEndpointChoice.onServerLan(b.lanEndpoint, networks.addresses())
        val since = System.currentTimeMillis() - appliedAt
        if (EndpointPolicy.shouldToggle(useLan, hint, seen, since, b.lanEndpoint.isNotEmpty(), b.persistentKeepalive > 0, togglesWithoutHandshake)) {
            mutex.withLock {
                if (base != null && isUp) {
                    togglesWithoutHandshake++
                    reapply(exitApplied, !useLan)
                }
            }
        }
    }

    /** Un nostro cambio di profilo è finito: da qui partono i 5 secondi di [LateClose], con un numero nuovo. */
    private fun markSwitch() {
        switchedAt = System.currentTimeMillis()
        switchId++
    }

    /** La chiave delle reti locali: rete (cambia a ogni nuovo collegamento al Wi-Fi), indirizzo, prefisso e router. */
    private fun localKey(locals: List<LocalNet>): String =
        EndpointPolicy.networkKey(locals.map { "${it.network}/${it.address}/${it.prefix}/${it.gateway}" })

    /**
     * R1: l'endpoint di casa solo con la stessa barra 24 e la prova di [HomeProbe] riuscita, fatta dal Wi-Fi o dal cavo
     * (la `socketFactory` di quella rete, mai il tunnel). Il risultato vale finché non cambiano le reti locali, il server
     * o l'endpoint di casa.
     */
    private fun provenHome(b: WireGuardConfig, locals: List<LocalNet>): Boolean {
        val local = VpnEndpointChoice.matchingLocal(b.lanEndpoint, locals.map { it.address })
        return EndpointPolicy.choose(hint = local != null) {
            val key = localKey(locals) + "#" + b.lanEndpoint + "#" + store.serverUrl
            if (probedFor == key) return@choose probedOk
            val net = locals.firstOrNull { it.address == local }
            val url = HomeProbe.healthUrl(store.serverUrl)
            val ip = WireGuardConfig.parseEndpoint(b.lanEndpoint)?.host
            val ok = net != null && url != null && ip != null && HomeProbe.check(url, ip, net.network.socketFactory)
            probedOk = ok
            probedFor = key
            ok
        }
    }

    /**
     * La rete è cambiata: aspetto che si assesti, poi decido con [EndpointPolicy] (R2). Con le stesse reti locali
     * l'endpoint resta; con reti diverse (un altro Wi-Fi, dal Wi-Fi al 5G) si sceglie di nuovo con la prova di casa, fatta
     * fuori dal mutex perché può durare fino a 3 secondi.
     */
    private fun onNetworkChanged() {
        if (!isUp) return
        networkJob?.cancel()
        networkJob = scope.launch {
            delay(2_000)
            val b = base ?: return@launch
            if (!isUp) return@launch
            val locals = networks.current()
            val key = localKey(locals)
            val changed = key != chosenFor
            val hint = VpnEndpointChoice.matchingLocal(b.lanEndpoint, locals.map { it.address }) != null
            val lan = EndpointPolicy.afterNetworkChange(useLan, changed, hint) { provenHome(b, locals) }
            ensureActive()
            mutex.withLock {
                if (base !== b || !isUp || !changed) return@withLock
                // Le reti sono cambiate ancora durante la prova: decide il giro dopo.
                if (localKey(networks.current()) != key) return@withLock
                chosenFor = key
                // Reti nuove: la rete di sicurezza riparte veloce.
                togglesWithoutHandshake = 0
                if (lan != useLan) reapply(exitApplied, lan)
            }
        }
    }

    // ---------- uscita da casa ----------

    /** Fa partire (o ripartire) la prova dell'uscita; quella in corso si ferma, ma se l'aveva chiesta l'utente resta sua. */
    private fun startExitCheck(requested: ExitCheckCause) {
        synchronized(exitLock) {
            val cause = ExitWatch.mergeCause(exitCause, requested)
            exitJob?.cancel()
            exitCause = cause
            exitJob = scope.launch { watchExit(cause) }
        }
    }

    /** Uscita spenta, VPN spenta o caduta: niente più prove e niente notifica. */
    private fun stopExitWatch() {
        synchronized(exitLock) {
            exitJob?.cancel()
            exitJob = null
            exitCause = null
        }
        clearExitNotification()
    }

    private fun clearExitNotification() {
        if (exitNotified) {
            exitNotified = false
            onExitProblem(null)
        }
    }

    /**
     * Prova l'uscita e decide con [ExitWatch] (N6 della revisione): riuscita → «Attiva»; dopo il tocco dell'utente una
     * prova non riuscita la spegne e lo dice; dopo un collegamento o un cambio automatico l'uscita resta applicata, lo
     * stato dice «riprovo…», una notifica alla prima volta e nuove prove a 15 s, 30 s, 60 s, poi ogni 2 minuti.
     */
    private suspend fun watchExit(first: ExitCheckCause) {
        var cause = first
        var failures = 0
        while (true) {
            if (failures == 0) _exit.value = ExitState.InVerifica
            val ok = probeAfterHandshake() ?: return
            if (!currentCoroutineContext().isActive) return
            when (val verdict = ExitWatch.verdict(ok, cause, failures + 1)) {
                ExitVerdict.Active -> {
                    _exit.value = ExitState.Attiva
                    clearExitNotification()
                    exitCause = null
                    return
                }
                ExitVerdict.TurnOff -> {
                    exitCause = null
                    store.exitWanted = false
                    mutex.withLock { if (base != null && isUp) reapply(false) }
                    _exit.value = ExitState.NonDisponibile
                    clearExitNotification()
                    _notices.tryEmit(PlanciaText.EXIT_TURNED_OFF)
                    return
                }
                is ExitVerdict.Retry -> {
                    failures++
                    cause = ExitCheckCause.Automatic
                    exitCause = cause
                    _exit.value = ExitState.NonRaggiungibile
                    if (verdict.notify && !exitNotified) {
                        exitNotified = true
                        onExitProblem(ExitWatch.NOTIFICATION_TEXT)
                    }
                    delay(verdict.afterMs)
                    if (!isUp || !exitApplied || !store.exitWanted) return
                }
            }
        }
    }

    /** Aspetta la risposta del server (al massimo 15 s), poi prova Internet passando dal server; null se l'uscita non c'è più. */
    private suspend fun probeAfterHandshake(): Boolean? {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < 15_000) {
            poll()
            val hs = _state.value.lastHandshake
            if (hs != null && hs.toEpochMilli() >= handshakeFloor) break
            delay(1_000)
        }
        if (!isUp || !exitApplied) return null
        return _state.value.lastHandshake != null && probe()
    }

    private fun probe(): Boolean = try {
        Socket().use { it.connect(InetSocketAddress(VpnExit.PROBE_HOST, VpnExit.PROBE_PORT), VpnExit.PROBE_TIMEOUT_MS) }
        true
    } catch (_: Exception) {
        false
    }

    companion object {
        /** Attesa prima di ritentare un cambio di profilo che Android non ha fatto in tempo ad accettare. */
        private const val RETRY_SWITCH_MS = 1_000L

        /** Attesa prima di rimettere su il tunnel spento dal servizio VPN vecchio (la sua chiusura deve finire). */
        private const val RECOVER_DELAY_MS = 700L

        /** Accensione chiesta da Android (VPN sempre attiva): la gestisce l'Application. */
        fun setAlwaysOnHandler(handler: () -> Unit) {
            GoBackend.setAlwaysOnCallback { handler() }
        }
    }
}
