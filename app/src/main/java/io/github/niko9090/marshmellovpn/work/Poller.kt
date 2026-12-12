package io.github.niko9090.marshmellovpn.work

import android.os.SystemClock
import io.github.niko9090.marshmellovpn.core.AccountSession
import io.github.niko9090.marshmellovpn.core.DashboardModel
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.PlanciaModel
import io.github.niko9090.marshmellovpn.core.DashboardStatus
import io.github.niko9090.marshmellovpn.core.DashboardView
import io.github.niko9090.marshmellovpn.core.PollSchedule
import io.github.niko9090.marshmellovpn.core.PresenceWatcher
import io.github.niko9090.marshmellovpn.core.ServerLan
import io.github.niko9090.marshmellovpn.core.SignInRequiredException
import io.github.niko9090.marshmellovpn.core.SyncServerException
import io.github.niko9090.marshmellovpn.core.TunnelPhase
import io.github.niko9090.marshmellovpn.core.VpnProfile
import io.github.niko9090.marshmellovpn.core.WireGuardKeys
import io.github.niko9090.marshmellovpn.data.Store
import io.github.niko9090.marshmellovpn.vpn.TunnelManager
import io.github.niko9090.marshmellovpn.vpn.Waker
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.Instant

/**
 * Il giro finché il processo è vivo: elenco dei PC per la plancia, avvisi dei PC seguiti, file e testi in arrivo, e (con
 * la VPN accesa) le domande «info» ai PC per poterli accendere. I tempi li decide [PollSchedule]: con l'app davanti gli
 * arrivi ogni 5 secondi e l'elenco ogni 30; con l'app dietro gli arrivi ogni 30 secondi e l'elenco ogni 2 minuti.
 */
class Poller(
    private val store: Store,
    private val session: AccountSession,
    private val tunnel: TunnelManager,
    private val transfers: Transfers,
    private val waker: Waker,
    private val notifications: Notifications,
) {
    private val _view = MutableStateFlow(DashboardView(DashboardStatus.Ok, "", emptyList()))
    val view: StateFlow<DashboardView> = _view.asStateFlow()

    private val _refreshing = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = _refreshing.asStateFlow()

    /** Il telefono non è più registrato nell'account (tolto dalla rete da un PC): serve «Registra di nuovo». */
    private val _phoneRemoved = MutableStateFlow(false)
    val phoneRemoved: StateFlow<Boolean> = _phoneRemoved.asStateFlow()

    /** Avvisi da mostrare una volta (per esempio «il telefono è stato rinominato da un PC»). */
    private val _notices = MutableSharedFlow<String>(extraBufferCapacity = 4)
    val notices: SharedFlow<String> = _notices.asSharedFlow()

    private val presence = PresenceWatcher()
    private val poke = Channel<Unit>(Channel.CONFLATED)

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while (isActive) {
                tick()
                withTimeoutOrNull(PollSchedule.waitMs(foreground)) { poke.receive() }
            }
        }
    }

    /** L'app è davanti: giri più fitti (vedi [PollSchedule]). I file e i testi in arrivo si guardano a ogni giro. */
    @Volatile var foreground = false

    @Volatile private var overviewNow = true
    private var lastOverviewMs: Long? = null

    /** Aggiorna subito (pulsante «Aggiorna», ritorno all'app, dopo un'azione). */
    fun refreshNow() {
        overviewNow = true
        poke.trySend(Unit)
    }

    private fun tick() {
        val profile = store.profile
        if (!store.signedIn || profile == null || profile.manual) {
            _view.value = DashboardModel.notSignedIn()
            return
        }
        if (store.needsSignIn) {
            val reason = store.signInReason.ifEmpty { "Il server ha rifiutato la password salvata: accedi di nuovo." }
            _view.value = DashboardView(DashboardStatus.Unauthorized, reason, emptyList())
            return
        }
        var learnFrom: List<DashboardRow>? = null
        var suspicious = false
        val nowMs = SystemClock.elapsedRealtime()
        val overviewDue = PollSchedule.overviewDue(foreground, overviewNow, lastOverviewMs, nowMs)
        if (overviewDue) {
            overviewNow = false
            lastOverviewMs = nowMs
        }
        if (overviewDue) try {
            _refreshing.value = true
            val overview = session.call { c, t -> c.overviewWithLan(t) }
            val view = DashboardModel.fromDevices(overview.devices, Instant.now())
            _view.value = view
            runCatching { followServerLan(profile, overview.lanEndpoint) }
            followAlerts(view)
            learnFrom = PlanciaModel.withThisDevice(view.rows, profile.address, tunnelOn = true)
            // La riga del telefono manca, è di un altro account o ha un altro nome: forse un PC l'ha rinominato o tolto.
            val me = view.rows.firstOrNull { PlanciaModel.isThisDevice(it, profile.address) }
            val owner = me?.owner
            suspicious = me == null || me.device != profile.deviceName ||
                (!owner.isNullOrEmpty() && !owner.equals(store.username, ignoreCase = true))
        } catch (e: SignInRequiredException) {
            _view.value = DashboardModel.fromError(e)
            notifications.signInNeeded(e.message)
            // Niente altri tentativi di accesso in questo giro (il server conterebbe le password sbagliate).
            return
        } catch (e: Exception) {
            val error = DashboardModel.fromError(e)
            // Se avevo già un elenco lo tengo, con il messaggio dell'errore sopra.
            _view.value = error.copy(rows = _view.value.rows.takeIf { error.status == DashboardStatus.Unreachable } ?: emptyList())
        } finally {
            _refreshing.value = false
        }
        try {
            transfers.check()
        } catch (e: SignInRequiredException) {
            notifications.signInNeeded(e.message)
            return
        } catch (e: SyncServerException) {
            // Il server non conosce più il nome salvato: si controlla subito che fine ha fatto il telefono.
            if (e.code == "device_unknown") suspicious = true
        } catch (_: Exception) {
        }
        if (suspicious || _phoneRemoved.value) runCatching { checkPhone(profile) }
        val rows = learnFrom
        if (rows != null && tunnel.state.value.phase == TunnelPhase.Up) runCatching { waker.learn(rows) }
    }

    /**
     * Cerca il telefono fra i dispositivi dell'account per chiave pubblica (il nome e l'indirizzo possono cambiare):
     * rinominato da un PC → si prende il nome nuovo; non c'è più → scheda «Registra di nuovo».
     */
    private fun checkPhone(profile: VpnProfile) {
        val key = currentKey() ?: return
        val devices = session.call { c, t -> c.listDevices(t) }
        // Durante la chiamata l'utente può aver confermato un'importazione o cambiato account: si rilegge il profilo e si
        // tocca solo se è ancora lo stesso telefono (stesso indirizzo e stessa chiave), altrimenti si lascia perdere.
        val current = store.profile ?: return
        if (current.address != profile.address || current.manual || currentKey() != key) return
        val me = devices.firstOrNull { it.publicKey == key }
        if (me == null) {
            _phoneRemoved.value = true
            return
        }
        _phoneRemoved.value = false
        if (me.name != current.deviceName) {
            store.profile = current.copy(deviceName = me.name)
            _notices.tryEmit("Un PC ha rinominato il telefono: ora si chiama «${me.name}».")
        }
    }

    /**
     * Il server pubblica nell'elenco dei PC l'indirizzo che ha adesso nella sua rete ([ServerLan]): se è diverso da quello
     * salvato alla registrazione (il server ha traslocato su un'altra macchina) si salva nel profilo e, con la VPN accesa,
     * il tunnel lo segue. Si tocca solo se il profilo è ancora quello di questo giro (stesso telefono, stesso indirizzo).
     */
    private fun followServerLan(profile: VpnProfile, published: String) {
        if (published.isEmpty()) return
        val current = store.profile ?: return
        if (current.address != profile.address) return
        val next = ServerLan.follow(current, published) ?: return
        store.profile = next
        tunnel.serverLanChanged(next.lanEndpoint)
    }

    private fun currentKey(): String? =
        store.privateKey()?.let { runCatching { WireGuardKeys.publicKeyFromPrivate(it) }.getOrNull() }

    /** Dopo «Registra di nuovo» o un cambio di account. */
    fun phoneRegistered() {
        _phoneRemoved.value = false
        refreshNow()
    }

    private fun followAlerts(view: DashboardView) {
        val followed = store.followList().names
        val changes = presence.update(view.rows.map { it.device to it.connected }, followed)
        if (changes.isNotEmpty()) {
            val (title, text) = PresenceWatcher.notification(changes)
            notifications.presence(title, text)
        }
    }

    fun clear() {
        _phoneRemoved.value = false
        _view.value = DashboardModel.notSignedIn()
    }
}
