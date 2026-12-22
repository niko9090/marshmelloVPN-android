package io.github.niko9090.marshmellovpn.core

/**
 * L'elenco dei PC della VPN si legge solo dall'indirizzo interno del server, attraverso il tunnel collegato: da rdpm-sync
 * 1.6.0 il server lo dà solo a chi arriva da dentro la VPN; da Internet risponde con l'elenco vuoto e `vpnRequired: true`.
 * Mai dall'indirizzo pubblico, neanche come ripiego: con la VPN spenta, l'indirizzo interno che non risponde o il server
 * che non riconosce la VPN, niente elenco e al suo posto [VPN_ONLY_TEXT]. Un server vecchio (senza `vpnRequired`)
 * sull'indirizzo interno funziona come prima. L'indirizzo del server nella sua rete (`lanEndpoint`) invece si legge anche
 * da fuori: serve col tunnel giù ([ServerLan]).
 */
object PcList {
    const val VPN_ONLY_TEXT = "L'elenco dei PC si vede solo con la VPN accesa."

    /** La porta «http://» del server dentro il tunnel. */
    const val INSIDE_PORT = 8787

    /** Si chiede l'elenco solo col tunnel acceso e il server che risponde (o appena acceso, in attesa della risposta). */
    fun shouldAsk(state: VpnState): Boolean = state == VpnState.Collegata || state == VpnState.Collegamento

    /**
     * L'indirizzo interno del server: quello del file di configurazione ([configured], «urlInterno») se il suo host è un
     * IPv4 della rete della VPN; altrimenti «http://», il primo indirizzo di quella rete (il server, di solito 10.66.0.1)
     * e la porta [INSIDE_PORT]. La rete della VPN è quella di [allowedIPs] che contiene l'indirizzo del telefono
     * ([phoneAddress]); se non c'è, la sua /24. Così la richiesta passa sempre dal tunnel e il server la vede arrivare
     * dalla VPN: un indirizzo di casa (192.168.x) o pubblico non vale.
     */
    fun insideUrl(configured: String, phoneAddress: String, allowedIPs: String): String {
        val net = vpnNetwork(phoneAddress, allowedIPs)
        if (net != null && configured.isNotBlank()) {
            val url = runCatching { ServerUrl.normalize(configured) }.getOrNull()
            val host = url?.let { runCatching { java.net.URI(it).host }.getOrNull() }
            val ip = IpText.parseIpv4(host)
            if (url != null && ip != null && CleartextPolicy.inCidr(ip, net)) return url
        }
        val server = net?.let { firstHost(it) } ?: VpnDefaults.SERVER_ADDRESS
        return ServerUrl.normalize("http://$server:$INSIDE_PORT")
    }

    /**
     * L'indirizzo interno per il ripiego di accesso, file e testi quando l'indirizzo pubblico non risponde: quello salvato
     * ([configured], dal file di configurazione) com'è, oppure, se manca, quello di base dentro il tunnel ricavato da
     * [profile] ([insideUrl]). Senza profilo con un indirizzo (primo accesso) o con un profilo senza account niente
     * ripiego: non c'è un tunnel nostro. Se poi si usa lo decide sempre [SyncClient.insideUsable] (un «http://» solo dal
     * tunnel acceso).
     */
    fun insideFallback(configured: String, profile: VpnProfile?): String {
        if (configured.isNotBlank()) return configured
        if (profile == null || profile.manual || IpText.parseIpv4(DashboardModel.stripMask(profile.address)) == null) return ""
        return insideUrl("", profile.address, profile.allowedIPs)
    }

    /**
     * Il ripiego dell'accesso verso [url]: quello del file ([fromFile]) se c'è; altrimenti quello di base, ma solo se
     * [url] è lo stesso server dell'account di adesso ([currentServer]) e del suo profilo: il 10.66.0.1 del tunnel acceso
     * è di quel server, non di un altro.
     */
    fun signInFallback(fromFile: String, currentServer: String, url: String, profile: VpnProfile?): String {
        if (fromFile.isNotBlank()) return fromFile
        val same = runCatching { ServerUrl.normalize(currentServer) == ServerUrl.normalize(url) }.getOrDefault(false)
        return if (same) insideFallback("", profile) else ""
    }

    /** La rete della VPN in CIDR: la voce di [allowedIPs] (da /8 a /30) che contiene il telefono, o la sua /24. */
    fun vpnNetwork(phoneAddress: String, allowedIPs: String): String? {
        val phone = IpText.parseIpv4(DashboardModel.stripMask(phoneAddress)) ?: return null
        val fromProfile = allowedIPs.split(',').map { it.trim() }.firstOrNull { text ->
            val c = WireGuardConfig.parseCidr(text)
            c != null && c.prefix in 8..30 && CleartextPolicy.inCidr(phone, text)
        }
        return fromProfile ?: "${phone[0]}.${phone[1]}.${phone[2]}.0/24"
    }

    /** Il primo indirizzo di [cidr]: 10.66.0.0/24 → 10.66.0.1. */
    private fun firstHost(cidr: String): String? {
        val c = WireGuardConfig.parseCidr(cidr) ?: return null
        val ip = IpText.parseIpv4(c.ip) ?: return null
        val n = ((ip[0].toLong() shl 24) or (ip[1].toLong() shl 16) or (ip[2].toLong() shl 8) or ip[3].toLong())
        val mask = (0xFFFFFFFFL shl (32 - c.prefix)) and 0xFFFFFFFFL
        val first = (n and mask) + 1
        return "${(first shr 24) and 255}.${(first shr 16) and 255}.${(first shr 8) and 255}.${first and 255}"
    }

    /** Cosa dice la risposta dell'indirizzo interno. */
    sealed class Inside {
        /** L'elenco: server 1.6.0 che riconosce la VPN (`vpnRequired: false`) o server vecchio (senza il campo). */
        data class Devices(val devices: List<DashboardDevice>) : Inside()

        /** `vpnRequired: true` dall'indirizzo interno: il server non vede la richiesta arrivare dalla VPN. */
        data object NotRecognized : Inside()
    }

    fun fromInside(overview: VpnOverview): Inside =
        if (overview.vpnRequired == true) Inside.NotRecognized else Inside.Devices(overview.devices)

    /** La plancia senza elenco: il motivo e il pulsante «Collega» che c'è già sopra. */
    fun vpnOnlyView(): DashboardView = DashboardView(DashboardStatus.VpnOnly, VPN_ONLY_TEXT, emptyList())

    /**
     * La plancia quando l'elenco non c'è. Un problema dell'account (accesso da rifare) o la VPN disattivata sul server
     * contano di più ([error], dalla chiamata all'indirizzo pubblico per `lanEndpoint`), perché senza rimedio la VPN non
     * si accende; tutto il resto dice solo che l'elenco si vede con la VPN accesa.
     */
    fun withoutList(error: Throwable?): DashboardView {
        if (error != null) {
            val view = DashboardModel.fromError(error)
            if (view.status == DashboardStatus.Unauthorized || view.status == DashboardStatus.Disabled) return view
        }
        return vpnOnlyView()
    }

    /** Le righe del registro, una per cambio (non a ogni giro). */
    fun notRecognizedLine(url: String): String =
        "Elenco dei PC: il server non riconosce la VPN (dall'indirizzo interno ${url.trimEnd('/')} risponde come da " +
            "Internet, con l'elenco vuoto). Niente elenco finché non la riconosce."

    fun insideFailedLine(url: String, reason: String): String =
        "Elenco dei PC: l'indirizzo interno ${url.trimEnd('/')} non risponde ($reason). Niente elenco: mai dall'indirizzo pubblico."

    fun insideOkLine(url: String): String = "Elenco dei PC dall'indirizzo interno ${url.trimEnd('/')}, attraverso la VPN."
}
