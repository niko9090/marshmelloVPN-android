package io.github.niko9090.marshmellovpn.vpn

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.wireguard.android.backend.BackendException
import com.wireguard.android.backend.GoBackend
import com.wireguard.android.backend.Tunnel
import com.wireguard.config.Config
import io.github.niko9090.marshmellovpn.core.EndpointPolicy
import io.github.niko9090.marshmellovpn.core.ExitCheckCause
import io.github.niko9090.marshmellovpn.core.ExitState
import io.github.niko9090.marshmellovpn.core.ExitVerdict
import io.github.niko9090.marshmellovpn.core.ExitWatch
import io.github.niko9090.marshmellovpn.core.FoundAddress
import io.github.niko9090.marshmellovpn.core.HomeCheck
import io.github.niko9090.marshmellovpn.core.HomeProbe
import io.github.niko9090.marshmellovpn.core.KeyRead
import io.github.niko9090.marshmellovpn.core.IpText
import io.github.niko9090.marshmellovpn.core.LateClose
import io.github.niko9090.marshmellovpn.core.LateCloseVerdict
import io.github.niko9090.marshmellovpn.core.LinkMode
import io.github.niko9090.marshmellovpn.core.LinkPolicy
import io.github.niko9090.marshmellovpn.core.LinkText
import io.github.niko9090.marshmellovpn.core.LogBook
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.core.Reconnect
import io.github.niko9090.marshmellovpn.core.RelayHttp
import io.github.niko9090.marshmellovpn.core.RelayPath
import io.github.niko9090.marshmellovpn.core.RelayRoute
import io.github.niko9090.marshmellovpn.core.RelaySwitch
import io.github.niko9090.marshmellovpn.core.RelayUrl
import io.github.niko9090.marshmellovpn.core.RetryCause
import io.github.niko9090.marshmellovpn.core.Rounds
import io.github.niko9090.marshmellovpn.core.ServerAddress
import io.github.niko9090.marshmellovpn.core.TunnelPhase
import io.github.niko9090.marshmellovpn.core.TunnelPlan
import io.github.niko9090.marshmellovpn.core.TunnelSnapshot
import io.github.niko9090.marshmellovpn.core.VpnBypass
import io.github.niko9090.marshmellovpn.core.VpnDefaults
import io.github.niko9090.marshmellovpn.core.VpnEndpointChoice
import io.github.niko9090.marshmellovpn.core.VpnExit
import io.github.niko9090.marshmellovpn.core.VpnStop
import io.github.niko9090.marshmellovpn.core.WebSocketRelayBridge
import io.github.niko9090.marshmellovpn.core.WireGuardConfig
import io.github.niko9090.marshmellovpn.core.WireGuardKeys
import io.github.niko9090.marshmellovpn.data.Store
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dns
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

/**
 * Il tunnel WireGuard del telefono (GoBackend, in user space). Sceglie da solo come arrivare al server ([LinkPolicy]):
 * l'endpoint di casa solo se dimostrata con [HomeProbe] (R1), quello pubblico, o il collegamento di riserva via HTTPS
 * (relay, [RelaySwitch]) quando WireGuard in UDP non riceve risposta. Sceglie di nuovo dall'inizio solo quando cambiano
 * le reti locali (R2) o il server non risponde da 5 minuti. Con «Uscita da casa» manda tutto il traffico al server e
 * prova che Internet risponda. Un nostro cambio di profilo non lascia mai la VPN spenta (R3).
 */
class TunnelManager(
    private val context: Context,
    private val store: Store,
    private val networks: LocalNetworks,
    /** L'indirizzo del server: DNS delle reti vere, DNS-over-HTTPS, IP salvato. La libreria WireGuard riceve solo l'IP. */
    private val addresses: ServerAddress,
    /** Il registro che l'utente può condividere ([log] ci scrive ogni riga). */
    private val logBook: LogBook? = null,
) {
    private val backend: GoBackend by lazy { GoBackend(context.applicationContext) }
    /** Un'eccezione non prevista in un lavoro del tunnel finisce nel registro invece di chiudere l'app (e la VPN). */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + Rounds.handler { log(LinkText.unexpected(it)) })
    private val mutex = Mutex()

    /** I nuovi tentativi di riaccendere la VPN voluta ma giù: mai finiti finché l'utente non preme «Scollega». */
    private val reconnect = Reconnect()

    /** La sveglia di Android per il prossimo tentativo: suona anche col telefono addormentato. */
    private val alarm = RetryAlarm(context)

    /** Il problema di adesso, senza la riga «Riprovo fra…» che gli si aggiunge a ogni tentativo andato male. */
    @Volatile private var problemText = ""

    /** L'ultimo apply() è fallito perché Android non ha dato il permesso VPN (allora non si insiste da soli). */
    @Volatile private var applyDenied = false

    /** L'ultima accensione non riuscita è un guasto che passa (rete, server, Keystore), non il permesso o il profilo. */
    @Volatile private var lastFailTemporary = false

    /** Il tentativo in corso ([attempt]): chi arriva mentre gira lo aspetta (per esempio la sveglia di Android). */
    @Volatile private var attemptJob: Job? = null

    /** Un tentativo «subito» rimandato di qualche secondo per non farne due troppo vicini: al massimo uno. */
    @Volatile private var soonJob: Job? = null

    /** La riga «uso 25 secondi di keepalive» si scrive una volta, non a ogni tentativo. */
    @Volatile private var keepaliveNoted = false

    private val _state = MutableStateFlow(TunnelSnapshot())
    val state: StateFlow<TunnelSnapshot> = _state.asStateFlow()

    private val _exit = MutableStateFlow(ExitState.Spenta)
    val exit: StateFlow<ExitState> = _exit.asStateFlow()

    /** Avvisi da mostrare una volta (per esempio «Uscita da casa spenta…»). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    @Volatile private var base: WireGuardConfig? = null
    /** Il modo applicato (UDP pubblico, UDP di casa, relay) e il profilo davvero dato a GoBackend. */
    @Volatile private var mode = LinkMode.Public
    @Volatile private var appliedPlan: WireGuardConfig? = null
    @Volatile private var exitApplied = false
    /** Quando il profilo attuale è salito (da qui partono i 20 o 30 secondi per cambiare modo). */
    @Volatile private var appliedAt = 0L
    /** Il modo applicato ha già avuto un handshake: è «conosciuto» e il registro l'ha già scritto. */
    @Volatile private var announced = false

    /** L'indirizzo del relay per il profilo ([RelayUrl.forProfile]) e l'ultimo IPv4 trovato per ogni nome (in minuscolo). */
    @Volatile private var relayUrl: String? = null
    private val relayIps = ConcurrentHashMap<String, String>()

    /** La strada del client del relay trovata per ultima ([resolveRelay]) e quella del profilo applicato col relay. */
    @Volatile private var relayPath: RelayPath? = null
    @Volatile private var appliedRelayPath: RelayPath? = null

    /**
     * La ricerca dell'IPv4 in corso per ogni nome (in minuscolo): una sola per nome. Il DNS di Android non si interrompe,
     * quindi dopo i 3 s non si lascia indietro una ricerca per ogni tentativo: il tentativo dopo aspetta quella di prima.
     */
    private val relayLookups = ConcurrentHashMap<String, Deferred<String?>>()

    /** Le reti locali ([localKey]) su cui il server ha risposto 404/400/426 al relay (null: nessun rifiuto da ricordare). */
    @Volatile private var relayRefusedOn: String? = null

    /** L'ultimo tentativo verso il relay (anche saltato), per «sempre via HTTPS» ([LinkPolicy.backToRelay]). */
    @Volatile private var relayTriedAt: Long? = null

    /** L'ultimo [apply] ha lasciato su il profilo di prima (relay saltato e il tentativo dopo era quello già in uso). */
    private var keptCurrent = false

    /** Il tentativo (il suo [appliedAt]) per cui il registro dice già che non c'è altro da provare. */
    @Volatile private var stuckNoted = -1L

    /**
     * Il nome del server che adesso non si trova ([ServerAddress]): il tunnel è su senza endpoint e aspetta. L'indirizzo
     * si cerca di nuovo ogni [ServerAddress.RETRY_MS] (da [addressTriedAt]) e a ogni cambio di rete ([poll]).
     */
    @Volatile private var waitingFor: String? = null
    @Volatile private var addressTriedAt = 0L

    /** Il profilo applicato non ha trovato il nome del server (in attesa, o intanto via HTTPS): lo stato lo dice. */
    @Volatile private var serverMissing = false

    /** L'ultima riga sull'indirizzo del server scritta nel registro: la stessa non si ripete a ogni cambio di modo. */
    @Volatile private var addressNoted: String? = null

    /**
     * Il DNS delle reti vere del telefono, per i nomi che il client del relay non ha già risolti; se non risponde, il
     * DNS-over-HTTPS o l'ultimo IP buono salvato ([ServerAddress]).
     */
    private val realNetworksDns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> = networks.lookupAll(hostname).ifEmpty {
            addresses.find(hostname, useNetwork = false)?.let { runCatching { InetAddress.getByName(it.ip) }.getOrNull() }
                ?.let { listOf(it) }.orEmpty()
        }
    }

    /** La chiave `Relay` non valida già scritta nel registro (una volta sola). */
    @Volatile private var warnedRelayKey: String? = null

    /**
     * Il relay di questa sessione dell'app: se il server risponde 404/400/426 non si riprova per un po' (2 minuti, o un'ora
     * con «sempre via HTTPS» e l'UDP che risponde: [LinkPolicy.relayRetryMs]) o fino al cambio di rete. Il client cerca i nomi non
     * già risolti col DNS delle reti vere, mai con quello del tunnel.
     */
    private val relay = RelaySwitch(
        newBridge = { url, path, listener ->
            WebSocketRelayBridge(url, RelayHttp.client(path, realNetworksDns), listener)
        },
        log = ::log,
        onServerWithoutRelay = { code -> onServerWithoutRelay(code) },
        onBroken = { onRelayBroken() },
        retryMs = { LinkPolicy.relayRetryMs(store.relayAlways, udpAnswering) },
    )

    /** Il tunnel UDP risponde adesso ([LinkPolicy.udpAnswers]): lo aggiorna ogni controllo delle statistiche. */
    @Volatile private var udpAnswering = false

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

    /** Le reti locali per cui vale la scelta dell'endpoint (R2), se lì la casa era dimostrata, e l'ultima prova (R1). */
    @Volatile private var chosenFor: String? = null
    /** La prova di casa per le reti in uso ([EndpointPolicy.check]). */
    @Volatile private var home = HomeCheck.NotHome
    private val inside: Boolean get() = home == HomeCheck.Proven
    @Volatile private var probedFor: String? = null
    @Volatile private var probedOk = false

    /** Cambi della rete di sicurezza fatti di fila senza un handshake su nessun modo (vedi [LinkPolicy.attemptTimeout]). */
    @Volatile private var togglesWithoutHandshake = 0

    /**
     * Le reti locali (sottorete e router, senza l'id di Android che cambia a ogni collegamento) dove l'UDP pubblico si
     * aggancia e poi si zittisce ([LinkPolicy.udpSilenced]), con l'ora: lì si parte dal relay per [LinkPolicy.FRAGILE_MS].
     */
    private val fragileNetworks = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun fragileKey(locals: List<LocalNet>): String =
        locals.map { "${it.subnet}/${it.gateway}" }.sorted().joinToString("|")

    private fun udpFragile(locals: List<LocalNet>, now: Long = System.currentTimeMillis()): Boolean =
        locals.isNotEmpty() && LinkPolicy.stillFragile(fragileNetworks[fragileKey(locals)], now)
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
    private var serverLanJob: Job? = null
    private var profileJob: Job? = null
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
                val foreign = foreignVpnNow()
                val permissionOurs = runCatching { VpnService.prepare(context) == null }.getOrDefault(false)
                val permission = !foreign && permissionOurs
                val recent = synchronized(recoveries) { LateClose.recentCount(recoveries, now) }
                when (LateClose.verdict(now - switchedAt, switchId, recoveredSwitch, recent, permission)) {
                    LateCloseVerdict.Recover -> {
                        log(LinkText.LATE_CLOSE)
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
                // Permesso ancora nostro e nessun'altra VPN: non l'ha chiesto nessuno (per esempio il servizio VPN chiuso dal
                // sistema, o una chiusura tardiva oltre i 5 secondi). È una caduta: la VPN resta voluta e si riaccende.
                if (VpnStop.closedFromOutsideIsLost(permissionOurs, foreign)) {
                    lost(LinkText.CLOSED_BY_ANDROID)
                    return
                }
                // Il permesso VPN non è più nostro (un'altra app VPN, per esempio Tailscale con «VPN sempre attiva», oppure
                // «Disconnetti» nelle impostazioni di Android): si spegne davvero e si dice che cosa controllare; il motivo
                // resta anche nella schermata, per chi apre l'app più tardi.
                val notice = VpnStop.closedFromOutside(permissionLost = true, foreground = foreground)
                log(notice.text)
                store.vpnWanted = false
                stopRetrying()
                stopPolling()
                base = null
                appliedConfig = null
                appliedPlan = null
                appliedRelayPath = null
                relay.stop()
                _state.value = TunnelSnapshot(TunnelPhase.Error, error = notice.text)
                _exit.value = ExitState.Spenta
                stopExitWatch()
                _notices.tryEmit(notice.text)
                if (notice.notify) onProblem(notice.text)
                onStopped(true)
            }
        }
    }

    init {
        networks.addListener {
            // Senza indirizzo del server: a ogni cambio di rete si cerca di nuovo subito (al prossimo controllo).
            if (waitingFor != null) addressTriedAt = 0L
            onNetworkChanged()
        }
    }

    /** La VPN è giù ma voluta e ci sono nuovi tentativi programmati («Scollega» li ferma). */
    val retrying: Boolean get() = store.vpnWanted && !isUp && reconnect.isActive

    val isUp: Boolean get() = _state.value.phase == TunnelPhase.Up

    /**
     * Le reti che adesso passano dal tunnel (AllowedIPs del profilo applicato: con l'uscita da casa anche 0.0.0.0/0, col
     * relay senza il suo server); vuoto se la VPN non è su. Servono a decidere quando si può usare un server «http://».
     * Vuoto anche mentre il tunnel si riconfigura o si rimette su (N5): per un attimo è giù e una richiesta uscirebbe
     * dalla rete del momento.
     */
    fun tunnelNetworks(): List<String> {
        if (base == null) return emptyList()
        if (!isUp || reconfiguring || recovering) return emptyList()
        return WireGuardConfig.splitList(appliedPlan?.allowedIPs)
    }

    /** Intent per il permesso VPN di Android, o null se c'è già. */
    fun permissionIntent(): Intent? = VpnService.prepare(context)

    /** L'app è davanti (o no): con l'app davanti le statistiche si aggiornano ogni 2 secondi, altrimenti ogni 15. */
    fun setForeground(front: Boolean) {
        foreground = front
    }

    /**
     * Accende il tunnel con il profilo salvato. Restituisce null se va, altrimenti il motivo in italiano. Se non va per
     * un motivo che non è il permesso o il profilo, la VPN resta voluta e si riprova da soli ([retryAfterFailure]).
     */
    suspend fun connect(): String? = connectIf { true }.also { if (it != null && lastFailTemporary) retryAfterFailure() }

    /**
     * Accensione automatica (avvio del telefono): non con la VPN di un'altra app già accesa, perché `prepare` le
     * toglierebbe il posto. Restituisce null anche quando non prova.
     */
    suspend fun connectAutomatic(): String? =
        connectIf { !isUp && !foreignVpnNow() }.also { if (it != null && lastFailTemporary) retryAfterFailure() }

    /** Accensione chiesta da Android («VPN sempre attiva»): solo se non è già su. */
    suspend fun connectAlwaysOn(): String? = connectIf { !isUp }.also { if (it != null && lastFailTemporary) retryAfterFailure() }

    /**
     * Un tentativo di riaccendere la VPN voluta ma giù, per [cause]: all'ora programmata, a un cambio di rete, allo
     * sblocco dello schermo, all'avvio dell'app o al controllo periodico ([Reconnect.begin] decide se è il momento).
     * Non lancia mai: un tentativo andato male ne programma un altro.
     */
    fun retryNow(cause: RetryCause): Job = scope.launch { attempt(cause) }

    private suspend fun attempt(cause: RetryCause, again: Boolean = true) {
        if (!store.vpnWanted || !store.setupComplete || isUp) return
        // Mentre l'utente spegne non si riprova. Mentre si accende sì: il tentativo aspetta il suo turno (mutex), e se
        // l'accensione riesce non fa niente; la distanza minima evita di ripartire subito dopo.
        if (_state.value.phase == TunnelPhase.Stopping) return
        val now = SystemClock.elapsedRealtime()
        if (!reconnect.begin(cause, now)) {
            val left = reconnect.gapLeft(cause, now)
            if (left > 0) {
                // Troppo vicino all'ultimo tentativo: si rimanda di quel poco (uno solo in attesa).
                if (soonJob?.isActive != true) soonJob = scope.launch { delay(left); attempt(cause) }
            } else {
                // Un tentativo è già in corso: lo si aspetta. Se non è bastato si riprova per questo motivo (la rete può
                // essere cambiata mentre provava con quella di prima); all'ora programmata basta quello in corso.
                attemptJob?.join()
                if (again && cause != RetryCause.Timer) attempt(cause, again = false)
            }
            return
        }
        attemptJob = currentCoroutineContext()[Job]
        try {
            // Tailscale spento da noi: dopo 10 minuti di tentativi andati male il posto torna a lui.
            if (reconnect.tailscaleDue(store.tailscalePaused, now) && giveBackToTailscale()) return
            val error = Rounds.guarded({ log(LinkText.unexpected(it)) }) {
                connectIf {
                    (store.vpnWanted && !isUp && !foreignVpnNow()).also { if (it) log(LinkText.retrying(cause)) }
                }
            }
            when {
                isUp || !store.vpnWanted -> Unit
                // Il permesso VPN o il profilo: riprovare da soli non serve. Si dice cosa fare e si aspetta l'utente (o un
                // profilo nuovo, o lo sblocco dello schermo).
                error != null && !lastFailTemporary -> {
                    stopRetrying()
                    onProblem(error)
                }
                // Non riuscito, o non provato (un'altra VPN accesa): il prossimo tentativo. Lo stato di errore non è mai finale.
                else -> retryAfterFailure()
            }
        } finally {
            reconnect.done()
        }
    }

    /**
     * Un tentativo (o la caduta stessa) non è andato: con la VPN voluta e giù si programma il prossimo, col timer
     * dell'app e con la sveglia di Android, e lo stato e la notifica dicono «Riprovo fra N minuti (alle HH:MM)».
     */
    private fun retryAfterFailure() {
        if (!store.vpnWanted || isUp) return
        val wait = reconnect.failed(SystemClock.elapsedRealtime(), store.tailscalePaused)
        scheduleRetry(wait)
        val retry = LinkText.retryIn(wait, Instant.now().plusMillis(wait), ZoneId.systemDefault())
        val text = (problemText.ifEmpty { _state.value.error }.trim() + " " + retry).trim()
        log(retry)
        _state.update { if (it.phase == TunnelPhase.Error || it.phase == TunnelPhase.Off) it.copy(phase = TunnelPhase.Error, error = text, retrying = true) else it }
        onProblem(text)
    }

    /** Il prossimo tentativo fra [waitMs]: il timer dell'app (sveglio) e la sveglia di Android (anche addormentato). */
    private fun scheduleRetry(waitMs: Long) {
        retryJob?.cancel()
        retryJob = scope.launch {
            delay(waitMs)
            retryNow(RetryCause.Timer)
        }
        alarm.set(waitMs)
    }

    /** Collegata, o spenta dall'utente: niente più tentativi né sveglie. */
    private fun stopRetrying() {
        reconnect.stop()
        retryJob?.cancel()
        retryJob = null
        alarm.cancel()
    }

    /**
     * Tailscale l'avevamo spento noi e la nostra VPN è giù da 10 minuti di tentativi: si riaccende lui e i nostri
     * tentativi si fermano. Restituisce false se Tailscale non è stato riacceso (allora si continua a provare).
     */
    private fun giveBackToTailscale(): Boolean {
        if (!onStopped(false)) return false
        stopRetrying()
        store.vpnWanted = false
        problemText = VpnStop.TAILSCALE_BACK
        _state.value = TunnelSnapshot(TunnelPhase.Error, error = VpnStop.TAILSCALE_BACK)
        log(LinkText.lost(VpnStop.TAILSCALE_BACK, retry = false))
        onProblem(VpnStop.TAILSCALE_BACK)
        return true
    }

    /** Un'altra app ha la VPN accesa (si sa solo da Android 11, vedi [LateClose.foreignVpn]). */
    private fun foreignVpnNow(): Boolean = LateClose.foreignVpn(Build.VERSION.SDK_INT, networks.otherVpnActive())

    /** Accende solo se [condition] è ancora vera dentro il mutex (per i nuovi tentativi automatici). */
    private suspend fun connectIf(condition: () -> Boolean): String? = withContext(Dispatchers.IO) {
        var done = false
        val error = mutex.withLock {
            if (!condition()) null else connectGuarded().also { done = it == null }
        }
        if (done && exitApplied) startExitCheck(ExitCheckCause.Automatic)
        error
    }

    /** [connectLocked], ma un errore imprevisto diventa un guasto che passa (stato «errore», si riprova) e non resta «Starting». */
    private suspend fun connectGuarded(): String? = try {
        connectLocked()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log(LinkText.unexpected(e))
        failTemporary("Errore imprevisto all'accensione (${e.javaClass.simpleName}).")
    }

    private suspend fun connectLocked(): String? {
        reconnect.attempted(SystemClock.elapsedRealtime())
        val profile = store.profile
        val read = store.readPrivateKey()
        if (profile == null || read == KeyRead.Missing || !profile.isComplete(true)) {
            return fail("Il telefono non è ancora registrato nella VPN.")
        }
        // La chiave c'è ma il Keystore adesso non la legge: un errore che passa, si riprova (niente «non registrato»).
        val key = (read as? KeyRead.Ok)?.key ?: return failTemporary(LinkText.KEY_UNREADABLE)
        if (VpnService.prepare(context) != null) {
            return fail(VpnStop.PERMISSION_NEEDED)
        }
        val config = tunnelConfig(profile.toConfig(key))
        val problems = config.validate()
        if (problems.isNotEmpty()) return fail(problems.first())
        if (config.persistentKeepalive != profile.persistentKeepalive && !keepaliveNoted) {
            keepaliveNoted = true
            log(LinkText.keepaliveAdded(config.persistentKeepalive))
        }
        base = config
        // Una chiave Relay non valida non ferma niente: si ignora (una riga nel registro) e vale la regola dopo.
        if (RelayUrl.invalidKey(profile.relay) && warnedRelayKey != profile.relay) {
            warnedRelayKey = profile.relay
            log(LinkText.invalidRelayKey(profile.relay))
        }
        relayUrl = RelayUrl.forProfile(profile, store.serverUrl)
        relayPath = null
        _state.value = TunnelSnapshot(TunnelPhase.Starting, profile.shortAddress)
        // R1: l'endpoint di casa solo se dimostrato (prova dal Wi-Fi, al massimo 3 s); la scelta vale per queste reti.
        val locals = networks.current()
        val networksNow = localKey(locals)
        chosenFor = networksNow
        // Un 404/400/426 arrivato su altre reti si dimentica anche se il cambio è avvenuto con la VPN spenta.
        if (LinkPolicy.forgetRefusal(relayRefusedOn, networksNow)) {
            relayRefusedOn = null
            relay.networkChanged()
        }
        relayTriedAt = null
        togglesWithoutHandshake = 0
        home = homeCheck(config, locals)
        val order = order(config)
        val first = order.first()
        log(LinkText.plan(order, store.exitWanted, relayUrl, relay.unsupportedCode))
        log(LinkText.keys(publicKeyOf(config), config.peerPublicKey))
        noteNotHome(config, locals)
        // La strada del relay (proxy, IPv4) si cerca all'accensione, col tunnel ancora giù, al massimo 3 s e mai sul thread
        // principale: serve subito solo con «sempre via HTTPS», altrimenti si cerca intanto e si tiene per quando servirà.
        if (first == LinkMode.Relay) resolveRelay() else scope.launch { resolveRelay() }
        _state.update { it.copy(usingLan = first == LinkMode.Lan, viaRelay = first == LinkMode.Relay) }
        // Subito dopo un nostro spegnimento il servizio VPN vecchio di GoBackend può non essersi ancora chiuso: si aspetta,
        // altrimenti la libreria lo riusa e quando si chiude si porta via il tunnel nuovo.
        val sinceStop = System.currentTimeMillis() - stoppedAt
        val wait = LateClose.waitBeforeConnect(sinceStop)
        if (wait > 0) Thread.sleep(wait)
        val error = apply(store.exitWanted, first)
        // Android non ha acceso il tunnel: se non è il permesso, la VPN resta voluta e si riprova da soli.
        if (error != null) return if (applyDenied) fail(error) else failTemporary(error)
        // Se si chiude lo stesso in ritardo, il rimedio di LateClose lo rimette su invece di dire «spenta da fuori».
        if (LateClose.armsAfterConnect(sinceStop)) markSwitch()
        store.vpnWanted = true
        stopRetrying()
        problemText = ""
        _state.value = TunnelSnapshot(
            TunnelPhase.Up, profile.shortAddress, startedAt = Instant.now(),
            usingLan = mode == LinkMode.Lan, viaRelay = mode == LinkMode.Relay, serverMissing = serverMissing,
        )
        startPolling()
        onProblem(null)
        return null
    }

    /** Spegne il tunnel. [byUser]: l'utente non lo vuole più acceso (niente riaccensione all'avvio). */
    suspend fun disconnect(byUser: Boolean = true) = withContext(Dispatchers.IO) { mutex.withLock { disconnectLocked(byUser) } }

    private fun disconnectLocked(byUser: Boolean) {
        log(LinkText.stopped(byUser))
        if (byUser) {
            store.vpnWanted = false
            stopRetrying()
            problemText = ""
            onProblem(null)
        }
        stopPolling()
        udpAnswering = false
        waitingFor = null
        serverMissing = false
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
        appliedPlan = null
        appliedRelayPath = null
        relay.stop()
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
     * «Collegamento: automatico / sempre via HTTPS»: si ricorda la scelta e, con la VPN accesa, si sceglie di nuovo
     * dall'inizio ([LinkPolicy.order]): con «sempre via HTTPS» subito il relay, con «automatico» di nuovo l'UDP.
     */
    suspend fun setRelayAlways(on: Boolean): Unit = withContext(Dispatchers.IO) {
        store.relayAlways = on
        if (on) relay.unsupportedCode?.let { _notices.tryEmit(LinkText.noRelay(it)) }
        val b = base ?: return@withContext
        if (!isUp) return@withContext
        val first = order(b).first()
        if (first == LinkMode.Relay) resolveRelay()
        val error = mutex.withLock {
            if (base !== b || !isUp || first == mode) return@withLock null
            togglesWithoutHandshake = 0
            reapply(exitApplied, first)
        }
        if (error != null) _notices.tryEmit("Non sono riuscito a cambiare il collegamento: $error")
    }

    /**
     * Il server (o un proxy in mezzo) ha risposto 404/400/426 al relay ([RelaySwitch]): non si prova per un'ora o fino al
     * cambio di rete, e se era in uso si passa subito al tentativo dopo. Con «sempre via HTTPS» lo si dice anche
     * all'utente.
     */
    private fun onServerWithoutRelay(httpCode: Int) {
        relayRefusedOn = localKey(networks.current())
        if (store.relayAlways) _notices.tryEmit(LinkText.noRelay(httpCode))
        scope.launch {
            mutex.withLock {
                val b = base ?: return@withLock
                if (!isUp || mode != LinkMode.Relay) return@withLock
                togglesWithoutHandshake = 0
                reapply(exitApplied, LinkPolicy.afterRelayGone(order(b, relayAllowed = true), order(b)))
            }
        }
    }

    /**
     * Il ponte del relay in uso si è guastato e chiuso ([RelaySwitch]): il tentativo è fallito subito, si passa al modo
     * dopo senza il relay. Con «sempre via HTTPS» ci si torna dopo 2 minuti ([LinkPolicy.backToRelay]), con un ponte nuovo.
     */
    private fun onRelayBroken() {
        scope.launch {
            mutex.withLock {
                val b = base ?: return@withLock
                if (!isUp || mode != LinkMode.Relay) return@withLock
                // Conta come un tentativo verso il relay appena fallito: si ritorna dopo 2 minuti, non al giro dopo.
                relayTriedAt = System.currentTimeMillis()
                togglesWithoutHandshake++
                reapply(exitApplied, LinkPolicy.afterRelayGone(order(b, relayAllowed = true), order(b, relayAllowed = false)))
            }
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
     * Mette su il tunnel con il modo [next] e l'uscita [exit]. Va chiamata col mutex. Con il tunnel già su (un cambio di
     * profilo, R3): prima giù, poi l'attesa che il servizio VPN vecchio di GoBackend si chiuda (come per «Collega»), poi
     * su; altrimenti la libreria riusa il servizio che si sta chiudendo e la chiusura si porta via il tunnel nuovo. Se il
     * profilo nuovo non sale si rimette quello di prima: un nostro cambio non lascia mai la VPN spenta.
     *
     * Col relay il ponte locale si apre prima (la sua porta va nel profilo) e il WebSocket parte solo col profilo su; se
     * il profilo nuovo non sale, quello di prima ritrova il suo ponte ([RelaySwitch.rollback]). Se le reti del tunnel
     * prenderebbero la connessione del relay e non c'è un IPv4 da togliere ([LinkPolicy.relayUsable]) il relay si salta
     * per questo tentativo: una riga nel registro e il tentativo dopo ([LinkPolicy.afterRelayGone]); se quello è il
     * profilo già su, niente spegni-e-riaccendi: riparte solo il suo tempo ([keptCurrent]).
     */
    private fun apply(exit: Boolean, requested: LinkMode = mode): String? {
        val b = base ?: return "Profilo mancante."
        keptCurrent = false
        applyDenied = false
        var next = requested
        // Il nome del server per i modi in UDP si cerca qui, una volta per nome in questo giro ([ServerAddress]): la
        // libreria WireGuard riceve solo l'IP e non usa mai il DNS del processo (la causa di «Non trovo l'indirizzo…»).
        // Tutte le ricerche di questo giro insieme non superano [ServerAddress.LOOKUP_MS] (5 s): poi l'IP salvato.
        val found = HashMap<String, FoundAddress?>()
        val lookupEnd = System.currentTimeMillis() + ServerAddress.LOOKUP_MS
        fun addressOf(m: LinkMode): FoundAddress? {
            val host = udpName(b, m) ?: return null
            if (!found.containsKey(host)) found[host] = addresses.find(host, waitMs = lookupEnd - System.currentTimeMillis())
            return found[host]
        }
        var missing = false
        // Il nome non si trova e c'è il relay: intanto si va lì (il relay cerca il suo nome da sé, o passa dal proxy).
        udpName(b, next)?.let { host ->
            if (addressOf(next) == null && LinkMode.Relay in order(b)) {
                noteAddress(LinkText.addressMissing(host, relay = true))
                missing = true
                next = LinkMode.Relay
            }
        }
        var path: RelayPath? = null
        if (next == LinkMode.Relay) {
            relayTriedAt = System.currentTimeMillis()
            val url = relayUrl
            path = url?.let { relayPath ?: quickRelayPath(it) }
            val plain = WireGuardConfig.splitList(TunnelPlan.build(b, false, exit).allowedIPs)
            val relayIp = path?.let { p -> url?.let { RelayPath.hostToResolve(it, p.proxy) }?.let { relayIps[it] } }
            if (path == null || !LinkPolicy.relayUsable(plain, path.excludedIp, relayIp)) {
                if (url != null) log(LinkText.RELAY_SKIPPED)
                next = LinkPolicy.afterRelayGone(order(b, relayAllowed = true), order(b, relayAllowed = false))
                path = null
                val up = runCatching { backend.getState(tunnel) == Tunnel.State.UP }.getOrDefault(false)
                if (next == mode && exit == exitApplied && appliedPlan != null && up) {
                    appliedAt = System.currentTimeMillis()
                    keptCurrent = true
                    return null
                }
            }
        }
        var prepared = false
        var committed = false
        return try {
            val route = if (next == LinkMode.Relay && path != null) {
                prepared = true
                RelayRoute(relay.prepare(relayUrl!!, path), path.excludedIp)
            } else {
                null
            }
            val plan = TunnelPlan.build(b, next, exit, route)
            // In UDP l'endpoint va alla libreria con l'IP; se il nome non si trova da nessuna parte il tunnel sale senza
            // endpoint e aspetta (niente «VPN spenta»): lo si cerca di nuovo ogni 30 s e a ogni cambio di rete.
            val name = udpName(b, next)
            val address = addressOf(next)
            if (name != null) {
                noteAddress(if (address != null) LinkText.address(name, address) else LinkText.addressMissing(name, relay = false))
                if (address == null) missing = true
            }
            val ready = ServerAddress.ready(plan, address)
            // Android Auto resta fuori dalla VPN ([VpnBypass]). Il profilo senza esclusioni è già pronto: se Android
            // rifiuta un'app esclusa la VPN sale lo stesso.
            val apps = excludedApps()
            val plain = parse(ready, emptyList())
            var config = if (apps.isEmpty()) plain else parse(ready, apps)
            reconfiguring = true
            val previous = if (runCatching { backend.getState(tunnel) == Tunnel.State.UP }.getOrDefault(false)) appliedConfig else null
            if (previous != null) {
                backend.setState(tunnel, Tunnel.State.DOWN, null)
                stoppedAt = System.currentTimeMillis()
                Thread.sleep(LateClose.SETTLE_MS)
            }
            val before = System.currentTimeMillis()
            try {
                try {
                    up(config)
                } catch (e: PackageManager.NameNotFoundException) {
                    // Un'app esclusa non c'è più (tolta fra il controllo e l'accensione): senza esclusioni.
                    log("Android non accetta le app escluse dalla VPN: collegamento senza esclusioni.")
                    config = plain
                    up(plain)
                }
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
            relay.commit(relayApplied = next == LinkMode.Relay)
            committed = true
            appliedRelayPath = if (next == LinkMode.Relay) path else null
            appliedConfig = config
            appliedPlan = plan
            waitingFor = if (name != null && address == null) name else null
            if (waitingFor != null) addressTriedAt = System.currentTimeMillis()
            serverMissing = missing
            mode = next
            announced = false
            exitApplied = exit
            handshakeFloor = before
            appliedAt = System.currentTimeMillis()
            _exit.value = if (exit) ExitState.InVerifica else ExitState.Spenta
            _state.update {
                if (it.phase == TunnelPhase.Up) {
                    it.copy(usingLan = next == LinkMode.Lan, viaRelay = next == LinkMode.Relay, lastHandshake = null, serverMissing = missing)
                } else {
                    it
                }
            }
            log(LinkText.trying(next, relayUrl))
            null
        } catch (e: BackendException) {
            applyDenied = e.reason == BackendException.Reason.VPN_NOT_AUTHORIZED
            explain(e)
        } catch (e: Exception) {
            e.message ?: e.javaClass.simpleName
        } finally {
            if (prepared && !committed) relay.rollback()
            reconfiguring = false
        }
    }

    /** Il nome del server nell'endpoint del modo [m] in UDP; null col relay o se l'endpoint è già un IP. */
    private fun udpName(b: WireGuardConfig, m: LinkMode): String? =
        if (m == LinkMode.Relay) null else ServerAddress.nameIn(VpnEndpointChoice.apply(b, m == LinkMode.Lan).endpoint)

    /** Una riga sull'indirizzo del server, ma non la stessa di prima (non a ogni cambio di modo). */
    private fun noteAddress(line: String) {
        if (line == addressNoted) return
        addressNoted = line
        log(line)
    }

    /** Le app da tenere fuori dalla VPN adesso ([VpnBypass]): solo quelle installate, le altre Android le rifiuta. */
    private fun excludedApps(): List<String> = VpnBypass.excluded { name ->
        context.packageManager.getPackageInfo(name, 0)
        true
    }

    /** Il profilo [plan] per la libreria, con le app [apps] fuori dalla VPN. */
    private fun parse(plan: WireGuardConfig, apps: List<String>): Config =
        Config.parse(ByteArrayInputStream(plan.toWgQuick(apps).toByteArray(Charsets.UTF_8)))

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
    private fun reapply(exit: Boolean, next: LinkMode = mode, cause: ExitCheckCause = ExitCheckCause.Automatic): String? {
        val error = apply(exit, next) ?: run {
            // Niente è cambiato (relay saltato, il profilo già su resta): nessun cambio da rimediare né uscita da riprovare.
            if (keptCurrent) return null
            markSwitch()
            // Con l'uscita il profilo nuovo va riprovato («Sto provando se Internet risponde…» non resta lì per sempre).
            if (exit) startExitCheck(cause)
            return null
        }
        log(LinkText.switchFailed(error))
        val down = runCatching { backend.getState(tunnel) == Tunnel.State.DOWN }.getOrDefault(true)
        if (down) lost(error)
        return error
    }

    /**
     * Il tunnel è caduto da solo: stato «problema», avviso e nuovi tentativi, per sempre, se l'utente la vuole accesa
     * ([retryAfterFailure]). Tailscale, se l'avevamo spento noi, si riaccende solo dopo 10 minuti di tentativi andati
     * male ([giveBackToTailscale]); subito solo se la VPN non era più voluta ([VpnStop.afterLost]).
     */
    private fun lost(reason: String) {
        stopPolling()
        waitingFor = null
        serverMissing = false
        base = null
        appliedConfig = null
        appliedPlan = null
        appliedRelayPath = null
        relay.stop()
        // Tailscale, se l'avevamo spento noi, non si riaccende subito: prima si riprova la nostra VPN, e il posto torna a
        // lui solo dopo 10 minuti di tentativi andati male ([giveBackToTailscale]).
        val wanted = store.vpnWanted
        val plan = VpnStop.afterLost(reason, tailscaleRestored = !wanted && onStopped(false), wanted = wanted)
        reconnect.attempted(SystemClock.elapsedRealtime())
        if (store.vpnWanted != plan.wanted) store.vpnWanted = plan.wanted
        problemText = plan.text
        _state.value = TunnelSnapshot(TunnelPhase.Error, error = plan.text)
        _exit.value = ExitState.Spenta
        stopExitWatch()
        log(LinkText.lost(plan.text, plan.retry))
        if (plan.retry) {
            retryAfterFailure()
        } else {
            stopRetrying()
            onProblem(plan.text)
        }
    }

    private fun fail(message: String): String {
        log(LinkText.notStarted(message))
        lastFailTemporary = false
        problemText = message
        _state.value = TunnelSnapshot(TunnelPhase.Error, error = message)
        return message
    }

    /** Un'accensione non riuscita per un motivo che passa (non il permesso, non il profilo): la VPN resta voluta. */
    private fun failTemporary(message: String): String {
        store.vpnWanted = true
        return fail(message).also { lastFailTemporary = true }
    }

    /** Il profilo da far girare: quello salvato, col keepalive di riserva se il profilo ne ha 0 ([VpnDefaults.keepalive]). */
    private fun tunnelConfig(config: WireGuardConfig): WireGuardConfig =
        config.copy(persistentKeepalive = VpnDefaults.keepalive(config.persistentKeepalive))

    private fun explain(e: BackendException): String = when (e.reason) {
        BackendException.Reason.VPN_NOT_AUTHORIZED -> "Android non ha dato il permesso VPN a marshmelloVPN."
        BackendException.Reason.DNS_RESOLUTION_FAILURE -> "Non trovo l'indirizzo del server della VPN (controlla la connessione a Internet)."
        BackendException.Reason.UNABLE_TO_START_VPN, BackendException.Reason.TUN_CREATION_ERROR ->
            "Android non ha acceso la VPN (forse c'è un'altra VPN sempre attiva)."
        else -> "La VPN non si è accesa (${e.reason.name.lowercase()})."
    }

    // ---------- statistiche e scelta del modo ----------

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            while (isActive) {
                // Un giro andato male si scrive nel registro e il ciclo continua.
                Rounds.guarded({ log(LinkText.unexpected(it)) }) { poll() }
                // Con l'app dietro ogni 15 s, ma senza saltare la scadenza del tentativo in corso: il relay parte a 20 s,
                // non al giro dei 30 (prima 33,6 s nell'emulatore).
                delay(LinkPolicy.pollDelay(if (foreground) 2_000 else 15_000, untilDeadline(System.currentTimeMillis())))
            }
        }
    }

    /**
     * Fra quanto scade il tentativo in corso senza handshake ([LinkPolicy.attemptTimeout]); null se non c'è una scadenza:
     * handshake già visto ([announced]) o niente keepalive (allora il silenzio non vuol dire niente).
     */
    private fun untilDeadline(now: Long): Long? {
        val b = base ?: return null
        if (announced || b.persistentKeepalive <= 0) return null
        return appliedAt + LinkPolicy.attemptTimeout(mode, togglesWithoutHandshake) - now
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
        // Prima il momento del cambio, poi il modo: se intanto arriva un cambio, il controllo sotto col lucchetto lo vede.
        val observed = appliedAt
        val current = mode
        _state.update {
            if (it.phase != TunnelPhase.Up) it
            else it.copy(
                lastHandshake = hs?.let(Instant::ofEpochMilli), rxBytes = stats.totalRx(), txBytes = stats.totalTx(),
                usingLan = current == LinkMode.Lan, viaRelay = current == LinkMode.Relay,
            )
        }
        // Rete di sicurezza ([LinkPolicy]): nessuna risposta col modo in uso entro il suo tempo (20 s in UDP, 30 s col
        // relay), provo il prossimo; modo conosciuto ma server zitto da 5 minuti, di nuovo dall'inizio.
        val b = base ?: return
        val now = System.currentTimeMillis()
        // Il nome del server non si trova e il tunnel aspetta senza endpoint: ogni 30 s (subito dopo un cambio di rete)
        // lo si cerca di nuovo, fuori dal lucchetto; trovato, il tunnel si rimette su con l'IP.
        val waiting = waitingFor
        if (waiting != null && ServerAddress.retryDue(addressTriedAt, now)) {
            addressTriedAt = now
            if (addresses.find(waiting) != null) {
                mutex.withLock {
                    if (waitingFor == waiting && base != null && isUp && appliedAt == observed) {
                        togglesWithoutHandshake = 0
                        reapply(exitApplied, mode)
                    }
                }
            }
            return
        }
        val seen = hs != null && hs >= handshakeFloor
        if (seen) {
            togglesWithoutHandshake = 0
            if (!announced) {
                announced = true
                log(LinkText.up(current, store.relayAlways))
            }
        }
        udpAnswering = LinkPolicy.udpAnswers(current, seen, hs?.let { now - it })
        val keepalive = b.persistentKeepalive > 0
        val startOver = LinkPolicy.shouldStartOver(seen, hs?.let { now - it }, keepalive)
        // UDP pubblico agganciato e poi muto su un Wi-Fi o un cavo: la rete blocca WireGuard dopo l'handshake. La segno,
        // così l'ordine qui sotto parte dal relay invece di rifare l'UDP (e altri 5 minuti muti) per sempre.
        val locals = networks.current()
        val fragileNow = LinkPolicy.udpSilenced(startOver, current, locals.isNotEmpty()) && relayUrl != null && relay.available
        if (fragileNow) fragileNetworks[fragileKey(locals)] = now
        val order = order(b)
        // «Sempre via HTTPS» in UDP col relay di nuovo disponibile (dopo l'ora di esclusione, un guasto): si torna al relay
        // anche con un handshake.
        val backToRelay = LinkPolicy.backToRelay(
            store.relayAlways, relayUrl != null && relay.available, current, relayTriedAt?.let { now - it },
        )
        val target = when {
            startOver -> order.first()
            LinkPolicy.shouldAdvance(current, order, seen, now - observed, keepalive, togglesWithoutHandshake) -> LinkPolicy.next(current, order)
            backToRelay -> LinkMode.Relay
            else -> {
                // Nessuna risposta e niente altro da provare (per esempio il relay escluso dopo un 400): si resta lì, ma il
                // registro lo dice una volta per tentativo.
                val waited = now - observed
                if (!seen && keepalive && order == listOf(current) && stuckNoted != observed &&
                    waited >= LinkPolicy.attemptTimeout(current, togglesWithoutHandshake)
                ) {
                    stuckNoted = observed
                    log(LinkText.nothingElse(current, waited / 1_000, relayUrl, relay.unsupportedCode))
                }
                return
            }
        }
        // L'IPv4 del server del relay si cerca prima di prendere il lucchetto (può durare fino a 3 s).
        if (target == LinkMode.Relay) resolveRelay()
        mutex.withLock {
            // Intanto un altro cambio (rete, uscita, rimedio) ha già rimesso su il tunnel: decide il giro dopo.
            if (base == null || !isUp || appliedAt != observed) return@withLock
            when {
                startOver -> {
                    log(if (fragileNow) LinkText.UDP_FRAGILE else LinkText.SILENCE)
                    togglesWithoutHandshake = 0
                }
                target == LinkMode.Relay && backToRelay && seen -> togglesWithoutHandshake = 0
                else -> togglesWithoutHandshake++
            }
            reapply(exitApplied, target)
        }
    }

    /** L'ordine dei tentativi adesso ([LinkPolicy.order]); [relayAllowed] falso: come senza relay. */
    private fun order(b: WireGuardConfig, relayAllowed: Boolean = relayUrl != null && relay.available): List<LinkMode> =
        LinkPolicy.order(
            inside = inside,
            hasLan = b.lanEndpoint.isNotEmpty(),
            lanHint = EndpointPolicy.lanAsLastResort(VpnEndpointChoice.onServerLan(b.lanEndpoint, networks.addresses()), home),
            relay = relayAllowed,
            alwaysRelay = store.relayAlways,
            udpFragile = udpFragile(networks.current()),
        )

    /**
     * La strada del client del relay ([RelayPath]): il proxy di sistema per l'indirizzo e, con la stessa regola del
     * server ([ServerAddress]: reti vere, DNS-over-HTTPS, IP salvato), l'IPv4 del proxy o, senza proxy, del server. Al
     * massimo 3 s, fuori dal lucchetto e mai sul thread principale; se non si trova, l'ultimo IPv4 trovato o il nome. Si
     * tiene per il profilo col relay.
     */
    private suspend fun resolveRelay(): RelayPath? {
        val url = relayUrl ?: return null
        val proxy = systemProxy(url)
        RelayPath.hostToResolve(url, proxy)?.let { host ->
            val lookup = relayLookups.compute(host) { _, running ->
                running?.takeIf { it.isActive } ?: scope.async {
                    runCatching { addresses.find(host)?.ip }.getOrNull()?.also { relayIps[host] = it }
                }
            }
            if (lookup != null) withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { lookup.await() }
        }
        val path = RelayPath.plan(url, proxy) { relayIps[it.lowercase()] }
        if (relayUrl == url) relayPath = path
        return path
    }

    /** Senza aspettare il DNS: il proxy di adesso e gli IPv4 già trovati (la strada non si è ancora cercata). */
    private fun quickRelayPath(url: String): RelayPath = RelayPath.plan(url, systemProxy(url)) { relayIps[it.lowercase()] }

    /** Il proxy di sistema per l'indirizzo del relay (quello che userebbe OkHttp), null se diretto. */
    private fun systemProxy(url: String): Proxy? = RelayPath.proxyFor(url, runCatching { ProxySelector.getDefault() }.getOrNull())

    /**
     * Una riga del registro sul collegamento: nel registro di Android (logcat) e in quello che l'utente può condividere
     * ([LogBook]). Mai il contenuto dei pacchetti, mai chiavi o token.
     */
    private fun log(text: String) {
        runCatching { Log.i(LOG_TAG, text) }
        runCatching { logBook?.add(text) }
    }

    /**
     * Lo stato di adesso per il registro da condividere: fase, modo, impostazioni, indirizzo del relay e profilo (senza
     * chiavi). Si può chiamare da qualsiasi thread.
     */
    fun diagnosis(): List<String> {
        val s = _state.value
        val now = System.currentTimeMillis()
        val b = base
        val profile = store.profile
        return buildList {
            val phase = when (s.phase) {
                TunnelPhase.Off -> "spenta"
                TunnelPhase.Starting -> "si accende"
                TunnelPhase.Up -> "accesa"
                TunnelPhase.Stopping -> "si spegne"
                TunnelPhase.Error -> "giù per un problema"
            }
            add("Stato della VPN: $phase" + if (s.error.isNotEmpty()) " (${s.error})" else "")
            if (b != null) {
                add(
                    "Collegamento in uso: ${LinkText.name(mode)} da ${(now - appliedAt) / 1_000} s; ultimo handshake: " +
                        (s.lastHandshake?.let { "${(now - it.toEpochMilli()) / 1_000} s fa" } ?: "nessuno") +
                        "; cambi senza risposta: $togglesWithoutHandshake",
                )
            }
            add(
                "Impostazioni: collegamento ${if (store.relayAlways) "sempre via HTTPS" else "automatico"}, uscita da casa " +
                    if (store.exitWanted) "accesa" else "spenta",
            )
            add("Via HTTPS: ${relayUrl ?: profile?.let { RelayUrl.forProfile(it, store.serverUrl) } ?: "nessun indirizzo"}" +
                (relay.unsupportedCode?.let { " (escluso per ora: il server ha risposto HTTP $it)" } ?: ""))
            if (profile != null) {
                add(
                    "Profilo: indirizzo ${profile.address}, endpoint ${profile.endpoint}, endpoint di casa " +
                        "${profile.lanEndpoint.ifEmpty { "nessuno" }}, keepalive ${profile.persistentKeepalive} s, reti " +
                        "${profile.allowedIPs}" + if (profile.manual) " (da un file .conf)" else "",
                )
            }
            val locals = networks.current()
            if (b != null) add(LinkText.keys(publicKeyOf(b), b.peerPublicKey))
            addressNoted?.let { add(it) }
            add(
                "Reti locali (Wi-Fi o cavo): ${locals.size}; casa: " + when (home) {
                    HomeCheck.Proven -> "dimostrata"
                    HomeCheck.NotHome -> "no"
                    HomeCheck.Unproven -> "non si può provare (l'endpoint di casa resta l'ultimo tentativo)"
                },
            )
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
    private fun homeCheck(b: WireGuardConfig, locals: List<LocalNet>): HomeCheck {
        val local = VpnEndpointChoice.matchingLocal(b.lanEndpoint, locals.map { it.address })
        return EndpointPolicy.check(hint = local != null, probe = homeProbe(b, locals, local))
    }

    /**
     * La prova di [HomeProbe] da [local], o null se non si può fare: nessuna rete vera con quell'indirizzo, server scritto
     * come IP o non «https://», endpoint di casa senza IPv4. Un esito vale per le stesse reti, server ed endpoint di casa.
     */
    private fun homeProbe(b: WireGuardConfig, locals: List<LocalNet>, local: String?): (() -> Boolean)? {
        val net = locals.firstOrNull { it.address == local } ?: return null
        val url = HomeProbe.healthUrl(store.serverUrl) ?: return null
        val ip = WireGuardConfig.parseEndpoint(b.lanEndpoint)?.host?.takeIf { IpText.isIpv4(it) } ?: return null
        return {
            val key = localKey(locals) + "#" + b.lanEndpoint + "#" + store.serverUrl
            if (probedFor == key) {
                probedOk
            } else {
                HomeProbe.check(url, ip, net.network.socketFactory).also {
                    probedOk = it
                    probedFor = key
                }
            }
        }
    }

    /** Stessi numeri di casa ma la prova non risponde: si dice nel registro, così si capisce perché niente endpoint di casa. */
    private fun noteNotHome(b: WireGuardConfig, locals: List<LocalNet>) {
        if (home == HomeCheck.NotHome && VpnEndpointChoice.matchingLocal(b.lanEndpoint, locals.map { it.address }) != null) {
            log(LinkText.NOT_HOME)
        }
    }

    /** La chiave pubblica del telefono nel profilo [b] (null se la chiave privata non è valida). */
    private fun publicKeyOf(b: WireGuardConfig): String? =
        runCatching { WireGuardKeys.publicKeyFromPrivate(b.privateKey) }.getOrNull()

    /**
     * La rete è cambiata: aspetto che si assesti (6 s con ogni modo: [LinkPolicy.networkDelay]), poi decido (R2).
     * Con le stesse reti locali il modo resta; con reti diverse (un altro Wi-Fi, dal Wi-Fi al 5G) si sceglie di nuovo
     * dall'inizio con la prova di casa, fatta fuori dal mutex perché può durare fino a 3 secondi, e il primo modo si
     * rimette su (1,5 s di VPN spenta) anche se è lo stesso UDP già in uso ([LinkPolicy.reapplyAfterNetworkChange]):
     * solo un handshake nuovo dice se la rete nuova lascia passare WireGuard, e se non arriva entro 20 s si passa al
     * relay. Col relay in uso si torna così all'UDP, più veloce dove passa; se si resta sul relay il suo WebSocket si
     * riapre subito ([RelaySwitch.networkChanged]). Un «server senza relay» (forse un proxy aziendale della rete di prima)
     * si dimentica; a VPN spenta lo fa l'accensione dopo ([LinkPolicy.forgetRefusal]).
     */
    private fun onNetworkChanged() {
        if (!isUp) {
            // VPN voluta ma giù: la rete nuova (o tornata) è un buon momento per riprovare subito.
            if (Reconnect.retryOnNetworkChange(isUp, store.vpnWanted)) retryNow(RetryCause.Network)
            return
        }
        networkJob?.cancel()
        val wait = LinkPolicy.networkDelay(mode)
        networkJob = scope.launch {
            delay(wait)
            val b = base ?: return@launch
            if (!isUp) return@launch
            val locals = networks.current()
            val key = localKey(locals)
            val changed = key != chosenFor
            if (!changed) return@launch
            relayRefusedOn = null
            relay.networkChanged()
            val local = VpnEndpointChoice.matchingLocal(b.lanEndpoint, locals.map { it.address })
            val hint = local != null
            val checked = EndpointPolicy.afterNetworkChange(home, changed, hint, homeProbe(b, locals, local))
            ensureActive()
            val first = LinkPolicy.order(
                inside = checked == HomeCheck.Proven,
                hasLan = b.lanEndpoint.isNotEmpty(),
                lanHint = EndpointPolicy.lanAsLastResort(hint, checked),
                relay = relayUrl != null && relay.available,
                alwaysRelay = store.relayAlways,
                udpFragile = udpFragile(locals),
            ).first()
            val path = if (first == LinkMode.Relay) resolveRelay() else null
            ensureActive()
            mutex.withLock {
                if (base !== b || !isUp) return@withLock
                // Le reti sono cambiate ancora durante la prova: decide il giro dopo.
                if (localKey(networks.current()) != key) return@withLock
                chosenFor = key
                home = checked
                noteNotHome(b, locals)
                // Reti nuove: la rete di sicurezza riparte veloce.
                togglesWithoutHandshake = 0
                val pathChanged = path != null && path != appliedRelayPath
                if (LinkPolicy.reapplyAfterNetworkChange(mode, first, pathChanged)) {
                    log(LinkText.NETWORK_CHANGED)
                    reapply(exitApplied, first)
                }
            }
        }
    }

    /**
     * Il server pubblica un altro indirizzo nella sua rete ([io.github.niko9090.marshmellovpn.core.ServerLan]; il profilo
     * salvato è già aggiornato da chi chiama). Con la VPN spenta non c'è niente da fare: l'accensione dopo legge il
     * profilo. Con la VPN accesa si rifà la prova di casa con l'indirizzo nuovo (fuori dal mutex: fino a 3 secondi) e il
     * tunnel si rimette su solo se serve: cambia il primo modo (per esempio da Internet all'endpoint di casa, perché il
     * vecchio indirizzo non rispondeva più) oppure si era già sull'endpoint di casa, che adesso è un altro.
     */
    fun serverLanChanged(lanEndpoint: String) {
        if (!isUp) return
        serverLanJob?.cancel()
        serverLanJob = scope.launch {
            val old = base ?: return@launch
            if (!isUp || old.lanEndpoint == lanEndpoint) return@launch
            val b = old.copy(lanEndpoint = lanEndpoint)
            val locals = networks.current()
            val key = localKey(locals)
            val checked = homeCheck(b, locals)
            ensureActive()
            mutex.withLock {
                // Intanto il tunnel è stato spento o riacceso (l'accensione ha già letto il profilo nuovo): niente da fare.
                if (base !== old || !isUp) return@withLock
                base = b
                // Le reti sono cambiate durante la prova: l'indirizzo nuovo resta, la scelta la rifà il cambio di rete.
                if (localKey(networks.current()) != key) return@withLock
                home = checked
                val first = order(b).first()
                if (first != mode || mode == LinkMode.Lan) {
                    togglesWithoutHandshake = 0
                    log(LinkText.serverMoved(lanEndpoint))
                    reapply(exitApplied, first)
                }
            }
            // Un cambio di rete in corso si è fermato vedendo il profilo cambiato: riparte con quello nuovo.
            if (isUp && localKey(networks.current()) != chosenFor) onNetworkChanged()
        }
    }

    /**
     * La riconferma ([io.github.niko9090.marshmellovpn.core.Reconfirm]) ha salvato un profilo che cambia il tunnel: di
     * solito un altro indirizzo del telefono, dato dalla plancia del server. Con la VPN spenta l'accensione dopo legge il
     * profilo; se è giù per un problema e la si vuole accesa, si prova subito col profilo nuovo ([retryNow]). Con la VPN accesa il tunnel si rimette su col profilo nuovo nello stesso modo
     * (UDP pubblico, di casa o relay) e, se non sale, torna quello di prima (R3). L'indirizzo del server nella sua rete
     * resta quello in uso: se intanto è cambiato anche lui, dopo ci pensa [serverLanChanged] con la sua prova di casa.
     */
    fun profileChanged() {
        if (!isUp) {
            if (store.vpnWanted) retryNow(RetryCause.Changed)
            return
        }
        profileJob?.cancel()
        profileJob = scope.launch {
            var lan = ""
            mutex.withLock {
                val old = base ?: return@withLock
                if (!isUp) return@withLock
                val profile = store.profile ?: return@withLock
                val key = store.privateKey() ?: return@withLock
                if (profile.manual || !profile.isComplete(true)) return@withLock
                val next = tunnelConfig(profile.toConfig(key)).copy(lanEndpoint = old.lanEndpoint)
                if (next.validate().isNotEmpty()) return@withLock
                if (profile.lanEndpoint != old.lanEndpoint) lan = profile.lanEndpoint
                // Intanto il tunnel è stato riacceso (l'accensione ha già letto il profilo nuovo): niente da fare.
                if (next == old) return@withLock
                base = next
                // L'indirizzo del relay può venire dall'endpoint ([RelayUrl.forProfile]): se cambia, la strada si cerca di nuovo.
                val url = RelayUrl.forProfile(profile, store.serverUrl)
                if (url != relayUrl) {
                    relayUrl = url
                    relayPath = null
                }
                togglesWithoutHandshake = 0
                log(LinkText.profileChanged(profile.shortAddress))
                if (next.peerPublicKey != old.peerPublicKey || next.privateKey != old.privateKey) {
                    log(LinkText.keys(publicKeyOf(next), next.peerPublicKey))
                }
                _state.update { if (it.phase == TunnelPhase.Up) it.copy(address = profile.shortAddress) else it }
                reapply(exitApplied)
            }
            if (lan.isNotEmpty() && isUp) serverLanChanged(lan)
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

        /** Al massimo quanto si aspetta l'IPv4 del server del relay. */
        private const val RESOLVE_TIMEOUT_MS = 3_000L

        /** L'etichetta delle righe del registro (logcat). */
        private const val LOG_TAG = "marshmelloVPN"

        /** Accensione chiesta da Android (VPN sempre attiva): la gestisce l'Application. */
        fun setAlwaysOnHandler(handler: () -> Unit) {
            GoBackend.setAlwaysOnCallback { handler() }
        }
    }
}
