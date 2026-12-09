package io.github.niko9090.marshmellovpn.core

/**
 * Il relay di una sessione dell'app (una per processo, come [io.github.niko9090.marshmellovpn.vpn.TunnelManager]):
 * apre il ponte prima del profilo col relay, fa partire il WebSocket quando il profilo è su, chiude il ponte quando si
 * torna all'UDP e si ricorda se il server non ha il relay: allora per il resto della sessione non si prova più
 * (documento «VPN via HTTPS», «Server senza relay»).
 *
 * Segue le regole dei cambi di profilo della 1.0.2 (R3): se il profilo nuovo non sale, torna quello di prima, e con lui
 * il suo ponte ([rollback]). Va usato col lucchetto dei cambi di profilo; gli avvisi del ponte arrivano dai thread di
 * OkHttp.
 *
 * @param newBridge crea un ponte per l'indirizzo e l'IPv4 del server del relay (nell'app [WebSocketRelayBridge])
 * @param log una riga del registro
 * @param onServerWithoutRelay il server ha detto di non avere il relay: si passa al prossimo modo
 */
class RelaySwitch(
    private val newBridge: (url: String, serverIp: String?, listener: RelayBridge.Listener) -> RelayBridge,
    private val log: (String) -> Unit,
    private val onServerWithoutRelay: () -> Unit,
) {
    private val lock = Any()

    /** Il ponte del profilo applicato (null senza relay) e quello pronto per il profilo che si sta mettendo su. */
    private var current: Slot? = null
    private var staged: Slot? = null

    @Volatile private var unsupported = false

    private class Slot(val url: String, val ip: String?, val events: Events) {
        lateinit var bridge: RelayBridge
    }

    /** Il relay si può provare: il server non ha detto di non averlo. */
    val available: Boolean get() = !unsupported

    /** Il profilo applicato passa dal ponte. */
    val inUse: Boolean get() = synchronized(lock) { current != null }

    /**
     * Prima di applicare un profilo col relay: il ponte per [url] e [serverIp] (quello di adesso se è lo stesso) e la
     * sua porta su 127.0.0.1. Il WebSocket parte solo con [commit].
     */
    fun prepare(url: String, serverIp: String?): Int = synchronized(lock) {
        staged?.let { if (it !== current) it.bridge.close() }
        val now = current
        val slot = if (now != null && now.url == url && now.ip == serverIp) now else {
            val events = Events()
            Slot(url, serverIp, events).also {
                it.bridge = newBridge(url, serverIp, events)
                events.slot = it
            }
        }
        staged = slot
        slot.bridge.open()
    }

    /**
     * Il profilo nuovo è su. Col relay ([relayApplied]) il ponte preparato diventa quello in uso e il WebSocket parte (il
     * ponte di prima, se era un altro, si chiude); senza relay si chiude tutto.
     */
    fun commit(relayApplied: Boolean) {
        val toClose = mutableListOf<RelayBridge>()
        val toConnect: RelayBridge?
        synchronized(lock) {
            val next = staged
            staged = null
            if (relayApplied && next != null) {
                current?.let { if (it !== next) toClose += it.bridge }
                current = next
                toConnect = next.bridge
            } else {
                current?.let { toClose += it.bridge }
                if (next != null && next !== current) toClose += next.bridge
                current = null
                toConnect = null
            }
        }
        toClose.forEach { it.close() }
        toConnect?.connect()
    }

    /** Il profilo nuovo non è salito ed è tornato quello di prima: il ponte preparato si chiude, quello in uso resta. */
    fun rollback() {
        val toClose = synchronized(lock) {
            val next = staged
            staged = null
            next?.takeIf { it !== current }?.bridge
        }
        toClose?.close()
    }

    /** La VPN è spenta (o caduta): si chiude tutto. Il ricordo del server senza relay resta per la sessione. */
    fun stop() {
        val toClose = synchronized(lock) {
            val list = listOfNotNull(current?.bridge, staged?.bridge).distinct()
            current = null
            staged = null
            list
        }
        toClose.forEach { it.close() }
    }

    private inner class Events : RelayBridge.Listener {
        lateinit var slot: Slot

        private fun inUse(): Boolean = synchronized(lock) { current === slot }

        override fun onConnected() {
            if (inUse()) log("Collegamento via HTTPS aperto (${slot.url})")
        }

        override fun onProblem(reason: String) {
            if (inUse()) log("Collegamento via HTTPS non riuscito: $reason")
        }

        override fun onUnsupported(httpCode: Int) {
            val bridge = synchronized(lock) {
                if (current !== slot) return
                unsupported = true
                current = null
                slot.bridge
            }
            bridge.close()
            log(LinkText.NO_RELAY)
            onServerWithoutRelay()
        }
    }
}
