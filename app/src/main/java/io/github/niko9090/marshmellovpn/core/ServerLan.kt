package io.github.niko9090.marshmellovpn.core

/**
 * L'indirizzo del server nella sua rete (IP:porta) come lo pubblica adesso in `GET /v1/vpn/overview` (`lanEndpoint`,
 * rdpm-sync 1.3.1 o più recente). Vale più di quello ricevuto alla registrazione: se il server trasloca su un'altra
 * macchina della stessa rete, il telefono lo segue da solo, senza registrarsi di nuovo.
 * Un valore sbagliato qui non fa danni: WireGuard riconosce il server dalla chiave, l'endpoint di casa si usa solo dopo
 * la prova di [HomeProbe] e, se a quell'indirizzo non risponde nessuno, si passa all'endpoint pubblico come sempre.
 */
object ServerLan {
    /**
     * L'indirizzo ripulito (`192.168.1.10:51820`), o vuoto se non è un IPv4 scritto con i quattro numeri e la porta
     * (niente nomi, niente `127.x`, niente `0.0.0.0`, niente zeri davanti).
     */
    fun normalize(text: String?): String {
        val ep = WireGuardConfig.parseEndpoint(text) ?: return ""
        val parts = ep.host.split('.')
        if (parts.size != 4) return ""
        val numbers = ArrayList<Int>(4)
        for (p in parts) {
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return ""
            if (p.length > 1 && p[0] == '0') return ""
            val n = p.toInt()
            if (n > 255) return ""
            numbers += n
        }
        if (numbers[0] == 127 || numbers.all { it == 0 }) return ""
        return numbers.joinToString(".") + ":" + ep.port
    }

    /**
     * Il profilo con l'indirizzo che il server pubblica adesso, o null se non c'è niente da cambiare: il server non lo
     * pubblica (o non è valido), è già quello, oppure il profilo viene da un `.conf` importato a mano.
     */
    fun follow(profile: VpnProfile, published: String?): VpnProfile? {
        val lan = normalize(published)
        if (lan.isEmpty() || profile.manual || profile.lanEndpoint == lan) return null
        return profile.copy(lanEndpoint = lan)
    }
}
