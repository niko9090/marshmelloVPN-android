package io.github.niko9090.marshmellovpn.core

/** Da dove passerebbe adesso una richiesta «http://» (senza cifratura). */
enum class CleartextRoute {
    /** Dentro il tunnel WireGuard acceso: il tunnel la cifra già. */
    Tunnel,

    /** Fuori dal tunnel: la richiesta non parte (token e segreto di accesso andrebbero in chiaro su reti altrui). */
    Blocked,
}

/**
 * Quando si può usare un server «http://» (N1 e N1-bis delle revisioni): solo dentro il tunnel acceso, cioè con la VPN
 * su e l'indirizzo dentro le reti del profilo applicato. Mai per la sola rete Wi-Fi: un IPv4 privato, e neanche la
 * stessa /24, vuol dire «casa» (192.168.1.0/24 è la rete di mezzi router di bar e alberghi). Mai verso indirizzi pubblici
 * o nomi (si guarda solo il testo, mai il DNS).
 */
object CleartextPolicy {
    const val BLOCKED_TEXT = "Server raggiungibile solo con la VPN accesa: accendi la VPN oppure usa l'indirizzo " +
        "«https://» del server."

    /**
     * @param tunnelNetworks le reti che adesso passano dal tunnel in CIDR (AllowedIPs del profilo applicato, più
     *   0.0.0.0/0 con l'uscita da casa); vuoto se il tunnel non è su o si sta riconfigurando.
     */
    fun route(host: String, tunnelUp: Boolean, tunnelNetworks: List<String>): CleartextRoute {
        val ip = IpText.parseIpv4(host) ?: return CleartextRoute.Blocked
        if (!ServerUrl.isPrivateIpv4(host)) return CleartextRoute.Blocked
        if (tunnelUp && tunnelNetworks.any { inCidr(ip, it) }) return CleartextRoute.Tunnel
        return CleartextRoute.Blocked
    }

    /** L'IPv4 [ip] sta nella rete [cidr] («10.66.0.0/24»)? Un CIDR non valido non contiene niente. */
    fun inCidr(ip: IntArray, cidr: String): Boolean {
        val c = WireGuardConfig.parseCidr(cidr) ?: return false
        val net = IpText.parseIpv4(c.ip) ?: return false
        val mask = if (c.prefix == 0) 0L else (0xFFFFFFFFL shl (32 - c.prefix)) and 0xFFFFFFFFL
        return (toLong(ip) and mask) == (toLong(net) and mask)
    }

    private fun toLong(b: IntArray): Long = (b[0].toLong() shl 24) or (b[1].toLong() shl 16) or (b[2].toLong() shl 8) or b[3].toLong()
}

/** Una richiesta «http://» fermata prima di partire: vedi [CleartextPolicy]. */
class CleartextBlockedException(val url: String) : SyncUnreachableException(CleartextPolicy.BLOCKED_TEXT)
