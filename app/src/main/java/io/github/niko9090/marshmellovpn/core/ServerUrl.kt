package io.github.niko9090.marshmellovpn.core

import java.net.URI
import java.net.URISyntaxException

/** Indirizzo del server scritto a mano reso buono, come `SyncHttp.NormalizeUrl` di Windows. */
object ServerUrl {
    private const val INVALID = "L'indirizzo del server non è valido (esempio: https://vpn.example.com:8443)."

    /**
     * Senza schema aggiunge «https://» (solo per IP e nomi di rete locale «http://»), «http://» verso le porte HTTPS
     * (443, 8443) diventa «https://», toglie le barre finali e un «/api» o «/v1» in fondo. Finisce sempre con «/».
     * @throws IllegalArgumentException se non è un indirizzo.
     */
    fun normalize(url: String?): String {
        var text = (url ?: "").trim()
        require(text.isNotEmpty()) { "Indica l'indirizzo del server." }
        if (!text.contains("://")) text = (if (isLocalHostText(text)) "http://" else "https://") + text
        val uri = try {
            URI(text)
        } catch (e: URISyntaxException) {
            throw IllegalArgumentException(INVALID)
        }
        val original = uri.scheme?.lowercase()
        val host = uri.host
        if ((original != "http" && original != "https") || host.isNullOrEmpty()) throw IllegalArgumentException(INVALID)
        val port = if (uri.port == -1) (if (original == "https") 443 else 80) else uri.port
        val scheme = if (original == "http" && (port == 443 || port == 8443)) "https" else original
        var path = (uri.rawPath ?: "").trimEnd('/')
        for (suffix in listOf("/api", "/v1")) {
            if (path.endsWith(suffix, ignoreCase = true)) path = path.dropLast(suffix.length).trimEnd('/')
        }
        val defaultPort = if (scheme == "https") 443 else 80
        val portText = if (port == defaultPort) "" else ":$port"
        return "$scheme://${host.lowercase()}$portText$path/"
    }

    /**
     * Il traffico in chiaro (http://) si accetta solo verso gli IPv4 privati della rete di casa o della VPN
     * (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16): restituisce il motivo se [url] (già normalizzato) non va bene.
     */
    fun cleartextProblem(url: String): String? {
        val uri = try {
            URI(url)
        } catch (_: URISyntaxException) {
            return INVALID
        }
        if (!uri.scheme.equals("http", ignoreCase = true)) return null
        val host = uri.host ?: return INVALID
        if (isPrivateIpv4(host)) return null
        return "Per sicurezza «http://» (senza cifratura) si usa solo con gli indirizzi IP della rete di casa o della VPN " +
            "(10.x.x.x, 172.16–31.x.x, 192.168.x.x). Per «$host» scrivi l'indirizzo con «https://»."
    }

    /** Accesso, registrazione e nuovo accesso vogliono l'indirizzo pubblico «https://» (N1-bis). */
    const val HTTPS_NEEDED = "Usa l'indirizzo https del server: quello http funziona solo con la VPN accesa."

    /** Normalizza e pretende «https://». @throws IllegalArgumentException con [HTTPS_NEEDED]. */
    fun requireHttps(url: String?): String {
        val normalized = normalize(url)
        if (!normalized.startsWith("https://")) throw IllegalArgumentException(HTTPS_NEEDED)
        return normalized
    }

    /** Normalizza e controlla la regola del traffico in chiaro. @throws IllegalArgumentException con il motivo. */
    fun requireAllowed(url: String?): String {
        val normalized = normalize(url)
        cleartextProblem(normalized)?.let { throw IllegalArgumentException(it) }
        return normalized
    }

    /** 10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16. */
    fun isPrivateIpv4(host: String): Boolean {
        val b = IpText.parseIpv4(host) ?: return false
        return b[0] == 10 || (b[0] == 172 && b[1] in 16..31) || (b[0] == 192 && b[1] == 168)
    }

    /** Vero se è un indirizzo valido (senza eccezioni). */
    fun isValid(url: String?): Boolean = runCatching { normalize(url) }.isSuccess

    private fun isLocalHostText(text: String): Boolean {
        var host = text.split('/', limit = 2)[0]
        if (host.startsWith("[")) return true
        host = host.split(':', limit = 2)[0]
        return IpText.isIpv4(host) || !host.contains('.') || host.endsWith(".local", ignoreCase = true)
    }

    /** Messaggio chiaro per un 400 senza il formato del server (di solito risponde il proxy, non rdpm-sync). */
    fun badRequestMessage(body: String): String =
        if (body.contains("HTTP request to an HTTPS server", ignoreCase = true))
            "L'indirizzo usa «http://» ma il server vuole una connessione protetta: scrivi «https://» davanti (esempio: https://vpn.example.com:8443)."
        else
            "Il server ha rifiutato la richiesta (errore 400): controlla l'indirizzo (senza «/api» o altro in fondo) e che l'app sia aggiornata."
}

/** Indirizzi IP in testo, senza chiedere niente al DNS. */
object IpText {
    /** Quattro numeri da 0 a 255 separati da punti. */
    fun isIpv4(text: String?): Boolean = parseIpv4(text) != null

    fun parseIpv4(text: String?): IntArray? {
        val parts = (text ?: "").trim().split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0 until 4) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
            // Niente zeri iniziali: «010» per qualcuno è ottale (8), quindi «010.0.0.1» non è 10.0.0.1.
            if (p.length > 1 && p[0] == '0') return null
            val n = p.toInt()
            if (n > 255) return null
            out[i] = n
        }
        return out
    }

    /** IPv4 o IPv6 scritto come numero (per il DNS del tunnel). */
    fun isIp(text: String?): Boolean {
        val t = (text ?: "").trim()
        if (isIpv4(t)) return true
        return t.contains(':') && t.length <= 45 && t.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
    }

    fun format(b: IntArray): String = b.joinToString(".")
}
