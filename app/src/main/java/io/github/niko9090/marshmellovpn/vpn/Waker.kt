package io.github.niko9090.marshmellovpn.vpn

import io.github.niko9090.marshmellovpn.core.DashboardModel
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.KnownPeers
import io.github.niko9090.marshmellovpn.core.PeerProtocol
import io.github.niko9090.marshmellovpn.core.WakePlanner
import io.github.niko9090.marshmellovpn.core.WakeRelayCandidate
import io.github.niko9090.marshmellovpn.data.Store

/**
 * Accensione dei PC (Wake-on-LAN). Chiede «info» ai PC accesi con la VPN e si ricorda indirizzi fisici e reti; per
 * accendere un PC spento manda i pacchetti magici da sé se il telefono è nella stessa rete (stessa sottorete e stesso
 * router), altrimenti chiede a un PC acceso della sua rete di farlo.
 */
class Waker(private val store: Store, private val networks: LocalNetworks, private val tunnel: TunnelManager) {
    @Volatile private var known: KnownPeers = store.knownPeers()
    @Volatile private var lastLearn = 0L

    /** Dopo un cambio di account o un'uscita: si riparte da quello che è salvato (cioè niente). */
    fun reset() {
        known = store.knownPeers()
        lastLearn = 0
    }

    fun knows(name: String): Boolean = WakePlanner.canWake(known.find(name))

    /** Chiede «info» ai PC accesi (al massimo ogni 10 minuti per PC). Bloccante, solo con la VPN accesa. */
    fun learn(rows: List<DashboardRow>, force: Boolean = false) {
        if (!tunnel.isUp) return
        val now = System.currentTimeMillis()
        if (!force && now - lastLearn < 60_000) return
        lastLearn = now
        var changed = false
        for (row in rows) {
            if (!row.connected || row.isThisDevice) continue
            val seen = known.seenEpochMs(row.device) ?: 0
            if (!force && now - seen < LEARN_INTERVAL_MS) continue
            val address = DashboardModel.stripMask(row.address)
            val reply = runCatching { PeerClient.ask(address, PeerProtocol.info()) }.getOrNull() ?: continue
            val info = reply.info ?: continue
            if (known.remember(row.device, address, info, now)) changed = true
        }
        if (changed) store.saveKnownPeers(known)
    }

    fun rename(old: String, new: String) {
        known.rename(old, new)
        store.saveKnownPeers(known)
    }

    fun forget(name: String) {
        known.forget(name)
        store.saveKnownPeers(known)
    }

    /** Prova ad accendere [target]. Restituisce il messaggio da mostrare. Bloccante. */
    fun wake(target: DashboardRow, rows: List<DashboardRow>): String {
        val name = target.name
        val info = known.find(target.device)
        if (info == null || !WakePlanner.canWake(info)) return WakePlanner.unknownText(name)
        val exitOn = tunnel.isUp && store.exitWanted
        // Stessa rete del telefono: i pacchetti partono da qui (con l'uscita da casa finirebbero nel tunnel).
        if (!exitOn && WakePlanner.phoneOnSameNetwork(info, networks.peerNetworks())) {
            val local = networks.current().filter { it.gateway.isNotEmpty() }
            if (runCatching { PeerClient.sendMagicLocally(info.macs, local) }.getOrDefault(0) > 0) return WakePlanner.sentLocallyText(name)
        }
        if (!tunnel.isUp) return WakePlanner.VPN_OFF_TEXT
        val online = rows.filter { it.connected && !it.isThisDevice && !it.device.equals(target.device, ignoreCase = true) }
            .map { WakeRelayCandidate(it.device, DashboardModel.stripMask(it.address), known.find(it.device)) }
        val relays = WakePlanner.relays(info, online)
        if (relays.isEmpty()) return WakePlanner.noRelayText(name)
        var lastError = "nessuna risposta"
        for (relay in relays) {
            val reply = runCatching { PeerClient.ask(relay.address, PeerProtocol.wake(info.macs), timeoutMs = 2_500) }.getOrNull()
            when {
                reply == null -> lastError = "${relay.name} non risponde"
                reply.error.isNotEmpty() -> lastError = reply.error
                reply.sent > 0 -> return WakePlanner.sentText(name, relay.name)
                else -> lastError = "${relay.name} non ha mandato pacchetti"
            }
        }
        return WakePlanner.failedText(name, lastError)
    }

    private companion object {
        const val LEARN_INTERVAL_MS = 10L * 60 * 1000
    }
}
