package io.github.niko9090.marshmellovpn.core

/** Valori fissi della VPN (rete a stella 10.66.0.0/24, server sul NAS): valori di partenza, il server può darne altri. */
object VpnDefaults {
    const val NETWORK = "10.66.0.0/24"
    const val SERVER_ADDRESS = "10.66.0.1"
    const val KEEPALIVE = 25
    const val TUNNEL_NAME = "marshmelloVPN"

    /**
     * Il keepalive con cui gira il tunnel: quello del profilo o, se è 0 (un file .conf senza la riga), [KEEPALIVE].
     * Senza keepalive un tunnel fermo non manda handshake, e la scelta del modo non saprebbe mai se il server risponde:
     * resterebbe su UDP per sempre, anche dove WireGuard è bloccato. Il profilo salvato non cambia.
     */
    fun keepalive(profileSeconds: Int): Int = if (profileSeconds > 0) profileSeconds else KEEPALIVE
}

/** Una rete IPv4 con prefisso già letta. */
data class Cidr(val ip: String, val prefix: Int)

/** Un endpoint nome-o-IP:porta già letto. */
data class Endpoint(val host: String, val port: Int)

/** Configurazione WireGuard del telefono: sezione [Interface] e un solo [Peer] (il server). */
data class WireGuardConfig(
    val privateKey: String = "",
    /** Indirizzo del telefono nel tunnel, in CIDR (per esempio 10.66.0.7/32). */
    val address: String = "",
    val dns: String = "",
    val peerPublicKey: String = "",
    val endpoint: String = "",
    /** Endpoint del server nella sua LAN (IP:porta), facoltativo: vedi [VpnEndpointChoice]. */
    val lanEndpoint: String = "",
    val allowedIPs: String = VpnDefaults.NETWORK,
    /** Indirizzo `wss://` del relay (collegamento di riserva via HTTPS), facoltativo: vedi [RelayUrl]. */
    val relay: String = "",
    val persistentKeepalive: Int = VpnDefaults.KEEPALIVE,
) {
    override fun toString(): String =
        "WireGuardConfig(address=$address, endpoint=$endpoint, lanEndpoint=$lanEndpoint, relay=$relay, allowedIPs=$allowedIPs)"

    /** Elenco dei problemi, in italiano (vuoto se la configurazione è valida). */
    fun validate(): List<String> {
        val errors = mutableListOf<String>()
        if (!WireGuardKeys.isValidKey(privateKey)) errors += "La chiave privata non è valida (32 byte in base64)."
        if (parseCidr(address) == null) errors += "L'indirizzo del telefono deve essere IPv4 con prefisso, per esempio 10.66.0.2/32."
        if (dns.isNotBlank() && !splitList(dns).all { IpText.isIp(it) }) errors += "Il DNS deve essere uno o più indirizzi IP separati da virgole."
        if (!WireGuardKeys.isValidKey(peerPublicKey)) errors += "La chiave pubblica del server non è valida (32 byte in base64)."
        if (parseEndpoint(endpoint) == null) errors += "L'endpoint deve essere nome-o-IP:porta, per esempio vpn.example.com:51820."
        if (lanEndpoint.isNotEmpty() && parseEndpoint(lanEndpoint) == null) errors += "LanEndpoint deve essere nome-o-IP:porta, per esempio 192.168.1.10:51820."
        // Una chiave Relay non valida non rende invalido il profilo: si ignora quando si sceglie l'indirizzo (RelayUrl.invalidKey).
        val allowed = splitList(allowedIPs)
        if (allowed.isEmpty() || !allowed.all { parseCidr(it) != null }) errors += "AllowedIPs deve contenere reti IPv4 con prefisso (per esempio 10.66.0.0/24)."
        if (persistentKeepalive !in 0..65535) errors += "PersistentKeepalive deve essere tra 0 e 65535."
        return errors
    }

    val isValid: Boolean get() = validate().isEmpty()

    /**
     * Testo per la libreria WireGuard (formato wg-quick): senza LanEndpoint e Relay, che la libreria non conosce. Senza
     * endpoint (il nome del server non si trova, [ServerAddress.ready]) niente riga `Endpoint`: il tunnel sale e aspetta.
     * [excludedApps]: i pacchetti delle app che restano fuori dalla VPN ([VpnBypass]); la libreria li passa ad Android
     * così come sono, quindi devono essere installati (altrimenti il tunnel non sale).
     */
    fun toWgQuick(excludedApps: List<String> = emptyList()): String = buildString {
        append("[Interface]\n")
        append("PrivateKey = ").append(privateKey).append('\n')
        append("Address = ").append(address).append('\n')
        if (dns.isNotBlank()) append("DNS = ").append(splitList(dns).joinToString(", ")).append('\n')
        if (excludedApps.isNotEmpty()) append("ExcludedApplications = ").append(excludedApps.joinToString(", ")).append('\n')
        append("\n[Peer]\n")
        append("PublicKey = ").append(peerPublicKey).append('\n')
        if (endpoint.isNotBlank()) append("Endpoint = ").append(endpoint).append('\n')
        append("AllowedIPs = ").append(splitList(allowedIPs).joinToString(", ")).append('\n')
        if (persistentKeepalive > 0) append("PersistentKeepalive = ").append(persistentKeepalive).append('\n')
    }

    companion object {
        fun splitList(text: String?): List<String> =
            (text ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }

        /** «10.66.0.2/32» → (10.66.0.2, 32); null se non è IPv4 con prefisso. */
        fun parseCidr(text: String?): Cidr? {
            if (text.isNullOrBlank()) return null
            val parts = text.trim().split('/')
            if (parts.size != 2) return null
            val ip = IpText.parseIpv4(parts[0]) ?: return null
            val p = parts[1]
            if (p.isEmpty() || p.length > 2 || !p.all { it in '0'..'9' }) return null
            val prefix = p.toInt()
            if (prefix > 32) return null
            return Cidr(IpText.format(ip), prefix)
        }

        /** «vpn.example.com:51820» → (vpn.example.com, 51820); null se non è nome-o-IP:porta. */
        fun parseEndpoint(text: String?): Endpoint? {
            if (text.isNullOrBlank()) return null
            val t = text.trim()
            val colon = t.lastIndexOf(':')
            if (colon <= 0) return null
            val host = t.substring(0, colon)
            val portText = t.substring(colon + 1)
            if (portText.isEmpty() || portText.length > 5 || !portText.all { it in '0'..'9' }) return null
            val port = portText.toInt()
            if (port !in 1..65535) return null
            if (host.startsWith('.') || !host.all { it.isLetterOrDigit() || it == '.' || it == '-' || it == '_' }) return null
            return Endpoint(host, port)
        }

        /** Un .conf con la chiave precondivisa: l'app non la usa (i profili di marshmelloVPN non ce l'hanno). */
        const val PRESHARED_KEY = "il profilo ha una PresharedKey (chiave precondivisa), che marshmelloVPN non usa: con lei " +
            "il server non risponderebbe mai. Chiedi un profilo senza PresharedKey (quelli di marshmelloVPN non ce l'hanno)."

        /**
         * Legge un .conf con un [Interface] e un [Peer] (anche le righe LanEndpoint e Relay dei profili di Windows).
         * @throws IllegalArgumentException se la struttura non torna.
         */
        fun parse(conf: String): WireGuardConfig {
            var cfg = WireGuardConfig(endpoint = "", allowedIPs = "", persistentKeepalive = 0)
            var section = ""
            var peers = 0
            for (raw in conf.split('\n')) {
                var line = raw
                val hash = line.indexOf('#')
                if (hash >= 0) line = line.substring(0, hash)
                line = line.trim()
                if (line.isEmpty()) continue
                if (line.startsWith("[")) {
                    if (!line.endsWith("]")) throw IllegalArgumentException("Sezione non valida: $line")
                    section = line.substring(1, line.length - 1).trim().lowercase()
                    if (section == "peer" && ++peers > 1) throw IllegalArgumentException("Il file ha più di un [Peer]: ne è previsto uno solo (il server).")
                    if (section != "interface" && section != "peer") throw IllegalArgumentException("Sezione sconosciuta: $line")
                    continue
                }
                val eq = line.indexOf('=')
                if (eq <= 0 || section.isEmpty()) throw IllegalArgumentException("Riga non valida: $line")
                val key = line.substring(0, eq).trim().lowercase()
                val value = line.substring(eq + 1).trim()
                cfg = when (section to key) {
                    "interface" to "privatekey" -> cfg.copy(privateKey = value)
                    "interface" to "address" -> cfg.copy(address = value)
                    "interface" to "dns" -> cfg.copy(dns = value)
                    "peer" to "publickey" -> cfg.copy(peerPublicKey = value)
                    "peer" to "endpoint" -> cfg.copy(endpoint = value)
                    "peer" to "lanendpoint" -> cfg.copy(lanEndpoint = value)
                    "peer" to "relay" -> cfg.copy(relay = value)
                    "peer" to "allowedips" -> cfg.copy(allowedIPs = value)
                    "peer" to "persistentkeepalive" -> cfg.copy(
                        persistentKeepalive = value.takeIf { v -> v.isNotEmpty() && v.all { it in '0'..'9' } && v.length <= 5 }?.toInt()
                            ?: throw IllegalArgumentException("PersistentKeepalive non valido: $value"),
                    )
                    // L'app non usa la chiave precondivisa: toglierla in silenzio vorrebbe dire un handshake che il server
                    // non chiude mai (lui la chiede, il telefono non la mette). Meglio dirlo subito, senza ripeterla.
                    "peer" to "presharedkey" -> if (value.isEmpty()) cfg else throw IllegalArgumentException(PRESHARED_KEY)
                    else -> cfg // MTU e il resto non servono
                }
            }
            if (peers == 0) throw IllegalArgumentException("Manca la sezione [Peer].")
            return cfg
        }
    }
}

/**
 * Quale endpoint usare per il server: quello pubblico, o l'indirizzo LAN del server quando il telefono è nella sua rete
 * (molti router non fanno l'hairpin NAT in UDP: dalla LAN il nome pubblico non risponde).
 */
object VpnEndpointChoice {
    /** Senza handshake dopo questo tempo dall'accensione si prova l'altro endpoint (pubblico ↔ LAN). */
    const val SWITCH_TIMEOUT_MS = 20_000L

    /**
     * Vero se uno degli indirizzi locali (IPv4 del Wi-Fi o del cavo) sta nella stessa /24 dell'IP di [lanEndpoint]. È solo
     * un indizio: la stessa 192.168.1.x c'è in tante case (R1, vedi [EndpointPolicy]).
     */
    fun onServerLan(lanEndpoint: String?, localAddresses: Collection<String>): Boolean = matchingLocal(lanEndpoint, localAddresses) != null

    /** L'indirizzo locale nella stessa /24 dell'IP di [lanEndpoint] (la rete da cui fare la prova di casa), o null. */
    fun matchingLocal(lanEndpoint: String?, localAddresses: Collection<String>): String? {
        val ep = WireGuardConfig.parseEndpoint(lanEndpoint) ?: return null
        val server = IpText.parseIpv4(ep.host) ?: return null
        return localAddresses.firstOrNull { a ->
            val b = IpText.parseIpv4(a)
            b != null && b[0] != 127 && b[0] == server[0] && b[1] == server[1] && b[2] == server[2]
        }
    }

    /** La configurazione con l'endpoint scelto (senza endpoint LAN resta il pubblico). */
    fun apply(config: WireGuardConfig, useLan: Boolean): WireGuardConfig =
        if (useLan && config.lanEndpoint.isNotEmpty()) config.copy(endpoint = config.lanEndpoint) else config
}

/** «Uscita da casa»: tutto il traffico IPv4 passa dal tunnel ed esce su Internet dalla rete del server. */
object VpnExit {
    const val ALL_TRAFFIC = "0.0.0.0/0"

    /** DNS usati con l'uscita accesa quando il profilo non ne ha. */
    const val FALLBACK_DNS = "1.1.1.1, 9.9.9.9"

    /** Prova di Internet: connessione TCP a 1.1.1.1:443 entro 5 secondi. */
    const val PROBE_HOST = "1.1.1.1"
    const val PROBE_PORT = 443
    const val PROBE_TIMEOUT_MS = 5_000

    fun hasAllTraffic(allowedIps: String?): Boolean =
        WireGuardConfig.splitList(allowedIps).any { WireGuardConfig.parseCidr(it)?.prefix == 0 }

    /** Con l'uscita accesa 0.0.0.0/0 si aggiunge alle reti del profilo e, senza DNS nel profilo, si usano 1.1.1.1 e 9.9.9.9. */
    fun apply(config: WireGuardConfig, on: Boolean): WireGuardConfig {
        if (!on) return config
        var c = config
        if (!hasAllTraffic(c.allowedIPs)) {
            val list = c.allowedIPs.trim().trimEnd(',')
            c = c.copy(allowedIPs = if (list.isEmpty()) ALL_TRAFFIC else "$list, $ALL_TRAFFIC")
        }
        if (c.dns.isBlank()) c = c.copy(dns = FALLBACK_DNS)
        return c
    }
}

/** Il profilo da dare al tunnel: endpoint scelto (o il ponte del relay) e, se richiesta, uscita da casa. */
object TunnelPlan {
    fun build(base: WireGuardConfig, useLan: Boolean, exit: Boolean): WireGuardConfig =
        VpnExit.apply(VpnEndpointChoice.apply(base, useLan), exit)

    /**
     * Col relay ([LinkMode.Relay] e [relay] non null) l'endpoint diventa il ponte locale `127.0.0.1:porta` e, se le
     * reti del tunnel contengono l'IPv4 da togliere (il server del relay o il proxy; 0.0.0.0/0: uscita da casa o un .conf
     * con tutto il traffico), ne esce come /32 ([AllowedIps.without]): altrimenti la connessione del relay entrerebbe
     * nel tunnel stesso. Senza IPv4 e con «tutto il traffico» il relay non si prova ([LinkPolicy.relayUsable]).
     */
    fun build(base: WireGuardConfig, mode: LinkMode, exit: Boolean, relay: RelayRoute?): WireGuardConfig {
        val plan = build(base, mode == LinkMode.Lan, exit)
        if (mode != LinkMode.Relay || relay == null) return plan
        val nets = relay.excludedIp?.let { AllowedIps.without(WireGuardConfig.splitList(plan.allowedIPs), it).joinToString(", ") }
        return plan.copy(endpoint = "${RelayBridge.LOCAL_HOST}:${relay.localPort}", allowedIPs = nets ?: plan.allowedIPs)
    }
}
