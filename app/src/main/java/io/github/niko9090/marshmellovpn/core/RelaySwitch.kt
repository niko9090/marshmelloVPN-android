package io.github.niko9090.marshmellovpn.core

/**
 * Il relay di una sessione dell'app (una per processo, come [io.github.niko9090.marshmellovpn.vpn.TunnelManager]):
 * apre il ponte prima del profilo col relay, fa partire il WebSocket quando il profilo è su, chiude il ponte quando si
 * torna all'UDP e si ricorda se il server non ha risposto al relay (404/400/426): allora non si prova per un po' (un'ora
 * con «sempre via HTTPS», 2 minuti in automatico) o fino al cambio di rete, perché può essere stato un proxy aziendale
 * (documento «VPN via HTTPS», «Server senza relay»).
 *
 * Segue le regole dei cambi di profilo della 1.0.2 (R3): se il profilo nuovo non sale, torna quello di prima, e con lui
 * il suo ponte ([rollback]). Va usato col lucchetto dei cambi di profilo; gli avvisi del ponte arrivano dai thread di
 * OkHttp.
 *
 * @param newBridge crea un ponte per l'indirizzo e la strada del client (nell'app [WebSocketRelayBridge])
 * @param log una riga del registro
 * @param onServerWithoutRelay il server ha risposto 404/400/426 (il codice) al relay in uso: si passa al prossimo modo
 * @param onBroken il ponte in uso si è guastato e chiuso ([RelayBridge.Listener.onBroken]): il tentativo è fallito
 * @param now l'ora, per l'attesa dopo «server senza relay»
 * @param retryMs quanto si aspetta dopo «server senza relay» ([LinkPolicy.relayRetryMs]: un'ora con «sempre via
 *   HTTPS», 2 minuti in automatico)
 */
class RelaySwitch(
    private val newBridge: (url: String, path: RelayPath, listener: RelayBridge.Listener) -> RelayBridge,
    private val log: (String) -> Unit,
    private val onServerWithoutRelay: (httpCode: Int) -> Unit,
    private val onBroken: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val retryMs: () -> Long = { LinkPolicy.RELAY_RETRY_MS },
) {
    private val lock = Any()

    /** Il ponte del profilo applicato (null senza relay) e quello pronto per il profilo che si sta mettendo su. */
    private var current: Slot? = null
    private var staged: Slot? = null

    /** Quando il server ha risposto 404/400/426, e con che codice (null: mai, o dimenticato al cambio di rete). */
    @Volatile private var unsupportedAt: Long? = null
    @Volatile private var lastCode: Int? = null

    private class Slot(val url: String, val path: RelayPath, val events: Events) {
        lateinit var bridge: RelayBridge
    }

    /** Il relay si può provare: il server non ha risposto 404/400/426, o è passato [retryMs] ([LinkPolicy.relayAvailable]). */
    val available: Boolean get() = LinkPolicy.relayAvailable(unsupportedAt, now(), retryMs())

    /** Il codice dell'ultima risposta 404/400/426, finché vale ([available] falso). */
    val unsupportedCode: Int? get() = if (available) null else lastCode

    /**
     * Le reti locali sono cambiate: un proxy aziendale che rispondeva 404/400/426 può non esserci più, si riprova. Col
     * relay in uso il WebSocket di prima è probabilmente morto (dal Wi-Fi al 5G): si riapre subito
     * ([RelayBridge.reconnect]), senza aspettare che il ping se ne accorga.
     */
    fun networkChanged() {
        unsupportedAt = null
        val bridge = synchronized(lock) { current?.bridge }
        bridge?.let { runCatching { it.reconnect() } }
    }

    /** Il profilo applicato passa dal ponte. */
    val inUse: Boolean get() = synchronized(lock) { current != null }

    /**
     * Prima di applicare un profilo col relay: il ponte per [url] e [path] (quello di adesso se sono gli stessi) e la
     * sua porta su 127.0.0.1. Il WebSocket parte solo con [commit]. Se il ponte nuovo non si apre si chiude subito e
     * l'eccezione esce (il tentativo non riesce, [rollback] non trova niente).
     */
    fun prepare(url: String, path: RelayPath): Int = synchronized(lock) {
        staged?.let { if (it !== current) runCatching { it.bridge.close() } }
        staged = null
        val inUse = current
        val slot = if (inUse != null && inUse.url == url && inUse.path == path) inUse else {
            val events = Events()
            Slot(url, path, events).also {
                it.bridge = newBridge(url, path, events)
                events.slot = it
            }
        }
        val port = try {
            slot.bridge.open()
        } catch (e: Exception) {
            if (slot !== current) runCatching { slot.bridge.close() }
            throw e
        }
        staged = slot
        port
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
        toClose.forEach { runCatching { it.close() } }
        toConnect?.connect()
    }

    /** Il profilo nuovo non è salito ed è tornato quello di prima: il ponte preparato si chiude, quello in uso resta. */
    fun rollback() {
        val toClose = synchronized(lock) {
            val next = staged
            staged = null
            next?.takeIf { it !== current }?.bridge
        }
        toClose?.let { runCatching { it.close() } }
    }

    /** La VPN è spenta (o caduta): si chiude tutto. Il ricordo del server senza relay resta per la sessione. */
    fun stop() {
        val toClose = synchronized(lock) {
            val list = listOfNotNull(current?.bridge, staged?.bridge).distinct()
            current = null
            staged = null
            list
        }
        toClose.forEach { runCatching { it.close() } }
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

        override fun onBroken(reason: String) {
            val bridge = synchronized(lock) {
                if (current !== slot) return
                current = null
                slot.bridge
            }
            runCatching { bridge.close() }
            log("Collegamento via HTTPS guasto: $reason")
            onBroken()
        }

        override fun onUnsupported(httpCode: Int) {
            val bridge = synchronized(lock) {
                if (current !== slot) return
                unsupportedAt = now()
                lastCode = httpCode
                current = null
                slot.bridge
            }
            runCatching { bridge.close() }
            log(LinkText.noRelay(httpCode))
            onServerWithoutRelay(httpCode)
        }
    }
}
