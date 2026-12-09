package io.github.niko9090.marshmellovpn.core

/** Come arrivano i pacchetti WireGuard al server: UDP verso l'endpoint pubblico, UDP verso quello di casa, o via HTTPS. */
enum class LinkMode {
    /** WireGuard in UDP verso l'endpoint pubblico (`Endpoint`). */
    Public,

    /** WireGuard in UDP verso l'endpoint di casa (`LanEndpoint`), solo con la casa dimostrata o la stessa barra 24. */
    Lan,

    /** Il relay: i datagrammi WireGuard dentro un WebSocket su HTTPS, attraverso il ponte locale su 127.0.0.1. */
    Relay,
}

/**
 * Il relay in uso per il profilo da dare a GoBackend: la porta del ponte locale (l'endpoint del peer diventa
 * `127.0.0.1:porta`) e l'IPv4 del server del relay, che con «tutto il traffico» esce dalle rotte del tunnel (null se
 * non si è trovato: allora le rotte restano quelle).
 */
data class RelayRoute(val localPort: Int, val serverIp: String?)

/**
 * L'ordine dei tentativi e la rete di sicurezza col collegamento di riserva via HTTPS (documento «VPN via HTTPS», regole
 * comuni a Windows e Android). Funzioni pure: le prove girano sulla JVM.
 *
 * - Fuori dalla rete del server: pubblico UDP → relay → casa UDP (solo con la stessa barra 24, regola della 1.0.2) → di
 *   nuovo dall'inizio. Dentro (casa dimostrata con [HomeProbe]): casa → pubblico → relay → di nuovo dall'inizio.
 * - Ogni tentativo senza handshake dura 20 s in UDP e 30 s col relay; dopo tre cambi a vuoto uno ogni 2 minuti
 *   (niente altalena per sempre, M-1.0.2-c).
 * - Il primo handshake rende «conosciuto» il modo: si resta lì finché la rete non cambia o il server non risponde da
 *   5 minuti; allora si sceglie di nuovo dall'inizio.
 * - Senza relay (server vecchio, vedi [serverWithoutRelay]) l'ordine resta quello della 1.0.2.
 */
object LinkPolicy {
    /** Un tentativo in UDP senza handshake (`SwitchTimeout`). */
    const val UDP_TIMEOUT_MS = VpnEndpointChoice.SWITCH_TIMEOUT_MS

    /** Un tentativo col relay senza handshake: c'è anche da aprire la connessione TLS e il WebSocket. */
    const val RELAY_TIMEOUT_MS = 30_000L

    /** Modo conosciuto ma nessun handshake da così tanto: il tunnel non risponde più (come «Server non raggiungibile»). */
    const val SILENCE_MS = 300_000L

    /** Col relay in uso, quanto devono restare diverse le reti locali prima di riprovare l'UDP (`NetworkChangeDelay`). */
    const val NETWORK_CHANGE_DELAY_MS = 6_000L

    /** Senza relay, quanto si lascia assestare la rete dopo un callback (come nella 1.0.2). */
    const val NETWORK_SETTLE_MS = 2_000L

    /** Riapertura del WebSocket caduto: dopo 1, 2, 5 e poi 15 secondi al massimo. */
    private val RECONNECT_MS = longArrayOf(1_000, 2_000, 5_000, 15_000)

    /**
     * L'ordine dei tentativi.
     *
     * @param inside casa dimostrata ([EndpointPolicy.choose]): si parte dall'endpoint di casa
     * @param hasLan il profilo ha `LanEndpoint`
     * @param lanHint uno degli indirizzi locali è nella stessa barra 24 dell'endpoint di casa
     * @param relay il relay si può provare (indirizzo noto e server che non ha detto di non averlo)
     * @param alwaysRelay «Collegamento: sempre via HTTPS»: solo il relay, se si può
     */
    fun order(inside: Boolean, hasLan: Boolean, lanHint: Boolean, relay: Boolean, alwaysRelay: Boolean): List<LinkMode> {
        if (alwaysRelay && relay) return listOf(LinkMode.Relay)
        return buildList {
            if (inside && hasLan) {
                add(LinkMode.Lan)
                add(LinkMode.Public)
                if (relay) add(LinkMode.Relay)
            } else {
                add(LinkMode.Public)
                if (relay) add(LinkMode.Relay)
                if (hasLan && lanHint) add(LinkMode.Lan)
            }
        }
    }

    /** Il tentativo dopo [current]; dopo l'ultimo di nuovo il primo, e il primo anche se [current] non c'è più. */
    fun next(current: LinkMode, order: List<LinkMode>): LinkMode {
        val i = order.indexOf(current)
        return if (i < 0) order.first() else order[(i + 1) % order.size]
    }

    /**
     * Il server ha appena detto di non avere il relay mentre era in uso: il tentativo che nell'ordine veniva dopo il relay
     * ([withRelay]), se c'è ancora in quello senza ([withoutRelay]); altrimenti il primo di quello senza.
     */
    fun afterRelayGone(withRelay: List<LinkMode>, withoutRelay: List<LinkMode>): LinkMode =
        next(LinkMode.Relay, withRelay).takeIf { it != LinkMode.Relay && it in withoutRelay } ?: withoutRelay.first()

    /** Quanto dura un tentativo senza handshake, dopo [togglesWithoutHandshake] cambi di fila senza risposta. */
    fun attemptTimeout(mode: LinkMode, togglesWithoutHandshake: Int): Long = when {
        togglesWithoutHandshake >= EndpointPolicy.FAST_TOGGLES -> EndpointPolicy.SLOW_TOGGLE_MS
        mode == LinkMode.Relay -> RELAY_TIMEOUT_MS
        else -> UDP_TIMEOUT_MS
    }

    /**
     * Rete di sicurezza: nessun handshake con il modo in uso entro il suo tempo, quindi si passa a [next]. Senza
     * keepalive l'handshake non arriva da solo e il silenzio non vuol dire niente; con un solo modo possibile non c'è
     * dove andare (il relay da solo si ricollega da sé).
     */
    fun shouldAdvance(
        mode: LinkMode,
        order: List<LinkMode>,
        handshakeSeen: Boolean,
        sinceAppliedMs: Long,
        keepalive: Boolean,
        togglesWithoutHandshake: Int,
    ): Boolean = !handshakeSeen && keepalive && order != listOf(mode) && sinceAppliedMs >= attemptTimeout(mode, togglesWithoutHandshake)

    /**
     * Il modo era conosciuto (c'è stato un handshake dopo l'ultimo cambio) ma il server non risponde da 5 minuti: si
     * sceglie di nuovo dall'inizio. Con il keepalive WireGuard rinnova l'handshake ogni 2 minuti circa.
     */
    fun shouldStartOver(handshakeSeen: Boolean, sinceHandshakeMs: Long?, keepalive: Boolean): Boolean =
        handshakeSeen && keepalive && sinceHandshakeMs != null && sinceHandshakeMs >= SILENCE_MS

    /** Quanto aspettare dopo un cambio delle reti locali prima di decidere: col relay in uso [NETWORK_CHANGE_DELAY_MS]. */
    fun networkDelay(mode: LinkMode): Long = if (mode == LinkMode.Relay) NETWORK_CHANGE_DELAY_MS else NETWORK_SETTLE_MS

    /**
     * Reti locali cambiate davvero: si sceglie di nuovo dall'inizio e il primo modo si rimette su, anche se è quello di
     * adesso, perché solo un handshake nuovo dice se la rete nuova lo lascia passare (per esempio dal 5G al Wi-Fi di
     * un'azienda che blocca WireGuard). Il relay con «sempre via HTTPS» resta: il ponte si ricollega da solo.
     */
    fun restartsAfterNetworkChange(current: LinkMode, first: LinkMode): Boolean = !(current == LinkMode.Relay && first == LinkMode.Relay)

    /**
     * Il server non ha il relay: 404, oppure 400 o 426 all'upgrade. Per il resto della sessione dell'app il relay non si
     * prova più. Gli altri codici (429 occupato, 503 VPN spenta, 502 di Caddy) e gli errori di rete o TLS sono tentativi
     * falliti come gli altri.
     */
    fun serverWithoutRelay(httpCode: Int): Boolean = httpCode == 404 || httpCode == 400 || httpCode == 426

    /** L'attesa prima di riaprire il WebSocket dopo [failures] cadute o tentativi falliti di fila (0 = la prima). */
    fun reconnectDelay(failures: Int): Long = RECONNECT_MS[failures.coerceIn(0, RECONNECT_MS.size - 1)]
}

/** Le reti del tunnel senza un indirizzo (il server del relay con «tutto il traffico»). */
object AllowedIps {
    /**
     * [cidrs] senza [ip]: ogni rete che lo contiene diventa il suo complemento (per 0.0.0.0/0 sono 32 reti), le altre
     * restano. GoBackend ricava le rotte da `AllowedIPs`: così la connessione del relay non entra nel tunnel stesso.
     * Se [ip] non è un IPv4 non cambia niente.
     */
    fun without(cidrs: List<String>, ip: String): List<String> {
        val target = IpText.parseIpv4(ip)?.let { toLong(it) } ?: return cidrs
        val out = mutableListOf<String>()
        for (text in cidrs) {
            val cidr = WireGuardConfig.parseCidr(text)
            if (cidr == null || !contains(cidr, target)) {
                out += text
                continue
            }
            // Per ogni bit dopo il prefisso: la metà che non contiene [ip].
            for (prefix in cidr.prefix + 1..32) {
                val bit = 1L shl (32 - prefix)
                val sibling = (target xor bit) and mask(prefix)
                out += "${format(sibling)}/$prefix"
            }
        }
        return out
    }

    private fun contains(cidr: Cidr, ip: Long): Boolean {
        val m = mask(cidr.prefix)
        return (toLong(IpText.parseIpv4(cidr.ip)!!) and m) == (ip and m)
    }

    private fun mask(prefix: Int): Long = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

    private fun toLong(b: IntArray): Long = b.fold(0L) { acc, x -> (acc shl 8) or x.toLong() }

    private fun format(v: Long): String = "${(v shr 24) and 255}.${(v shr 16) and 255}.${(v shr 8) and 255}.${v and 255}"
}

/** Le righe del registro sul collegamento (logcat, etichetta «marshmelloVPN»). */
object LinkText {
    const val NO_RELAY = "Il server non ha il collegamento via HTTPS: aggiornalo."
    const val SILENCE = "Il server non risponde da 5 minuti: scelgo di nuovo il collegamento dall'inizio."
    const val NETWORK_CHANGED = "La rete è cambiata: scelgo di nuovo il collegamento dall'inizio."

    /** Il modo in uso, al primo handshake. */
    fun up(mode: LinkMode, alwaysRelay: Boolean): String = when (mode) {
        LinkMode.Public -> "Tunnel acceso (UDP, endpoint pubblico)"
        LinkMode.Lan -> "Tunnel acceso (UDP, endpoint di casa)"
        LinkMode.Relay ->
            if (alwaysRelay) "Tunnel acceso (via HTTPS: «sempre via HTTPS» nelle impostazioni)"
            else "Tunnel acceso (via HTTPS: la rete blocca WireGuard)"
    }

    /** Un tentativo che comincia. */
    fun trying(mode: LinkMode, relayUrl: String?): String = when (mode) {
        LinkMode.Public -> "Provo WireGuard in UDP (endpoint pubblico)"
        LinkMode.Lan -> "Provo WireGuard in UDP (endpoint di casa)"
        LinkMode.Relay -> "Provo via HTTPS ($relayUrl)"
    }
}
