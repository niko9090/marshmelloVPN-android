package io.github.niko9090.marshmellovpn.core

/** Da dove passerebbe adesso una richiesta «http://» (senza cifratura). */
enum class CleartextRoute {
    /** Dentro il tunnel WireGuard acceso: il tunnel la cifra già. */
    Tunnel,

    /** Nella stessa rete locale (stessa /24) del Wi-Fi o del cavo del telefono: un indirizzo di casa scritto a mano. */
    Lan,

    /** Né l'una né l'altra: la richiesta non parte (token e segreto di accesso andrebbero in chiaro su reti altrui). */
    Blocked,
}

/**
 * Quando si può usare un server «http://» (N1 della revisione). Un IPv4 privato non vuol dire «casa»: il Wi-Fi di un
 * bar usa gli stessi intervalli. Quindi:
 * - con la VPN accesa, se l'indirizzo è dentro le reti del tunnel (AllowedIPs, compresa la rete della VPN);
 * - altrimenti solo se il telefono ha un IPv4 locale nella stessa /24 dell'indirizzo (server di casa scritto a mano);
 *   la rete della VPN (la /24 dell'indirizzo VPN del telefono) non vale mai come rete locale;
 * - mai verso indirizzi pubblici o nomi (si guarda solo il testo, mai il DNS).
 */
object CleartextPolicy {
    const val BLOCKED_TEXT = "Server raggiungibile solo con la VPN accesa (o, per un indirizzo di casa, dalla stessa " +
        "rete Wi-Fi): accendi la VPN oppure usa l'indirizzo «https://» del server."

    /**
     * @param tunnelNetworks le reti del tunnel acceso in CIDR (AllowedIPs, più 0.0.0.0/0 con l'uscita da casa).
     * @param vpnAddress l'indirizzo VPN del telefono (con o senza prefisso), vuoto se non c'è un profilo.
     * @param localAddresses gli IPv4 del telefono su Wi-Fi o cavo (non quelli della VPN).
     */
    fun route(
        host: String,
        tunnelUp: Boolean,
        tunnelNetworks: List<String>,
        vpnAddress: String,
        localAddresses: List<String>,
    ): CleartextRoute {
        val ip = IpText.parseIpv4(host) ?: return CleartextRoute.Blocked
        if (!ServerUrl.isPrivateIpv4(host)) return CleartextRoute.Blocked
        if (tunnelUp && tunnelNetworks.any { inCidr(ip, it) }) return CleartextRoute.Tunnel
        val vpnIp = IpText.parseIpv4(vpnAddress.substringBefore('/'))
        val inVpnNetwork = vpnIp != null && same24(ip, vpnIp)
        if (!inVpnNetwork && localAddresses.any { a -> IpText.parseIpv4(a.substringBefore('/'))?.let { same24(ip, it) } == true }) {
            return CleartextRoute.Lan
        }
        return CleartextRoute.Blocked
    }

    /** L'IPv4 [ip] sta nella rete [cidr] («10.66.0.0/24»)? Un CIDR non valido non contiene niente. */
    fun inCidr(ip: IntArray, cidr: String): Boolean {
        val c = WireGuardConfig.parseCidr(cidr) ?: return false
        val net = IpText.parseIpv4(c.ip) ?: return false
        val mask = if (c.prefix == 0) 0L else (0xFFFFFFFFL shl (32 - c.prefix)) and 0xFFFFFFFFL
        return (toLong(ip) and mask) == (toLong(net) and mask)
    }

    private fun same24(a: IntArray, b: IntArray): Boolean = a[0] == b[0] && a[1] == b[1] && a[2] == b[2]

    private fun toLong(b: IntArray): Long = (b[0].toLong() shl 24) or (b[1].toLong() shl 16) or (b[2].toLong() shl 8) or b[3].toLong()
}

/** Una richiesta «http://» fermata prima di partire: vedi [CleartextPolicy]. */
class CleartextBlockedException(val url: String) : SyncUnreachableException(CleartextPolicy.BLOCKED_TEXT)
