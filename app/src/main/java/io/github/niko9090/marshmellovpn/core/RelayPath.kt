package io.github.niko9090.marshmellovpn.core

import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.URI

/**
 * La strada del client del relay, decisa prima di ogni tentativo col relay (documento «VPN via HTTPS», «Certificato
 * TLS» e «Tutto il traffico nel tunnel»).
 *
 * @param proxy il proxy di sistema per l'indirizzo del relay ([proxyFor]); null: diretto
 * @param pins i nomi già risolti (in minuscolo) all'IPv4 con cui collegarsi: il server del relay senza proxy, il proxy
 *   con il proxy (allora il nome del server lo risolve il proxy)
 * @param excludedIp l'IPv4 da togliere dalle rotte del tunnel con «tutto il traffico»: quello a cui si collega davvero
 *   il client (server del relay o proxy); null se non si è trovato
 */
data class RelayPath(
    val proxy: Proxy? = null,
    val pins: Map<String, String> = emptyMap(),
    val excludedIp: String? = null,
) {
    companion object {
        /**
         * Il proxy che il sistema userebbe per [url], come lo chiede OkHttp (wss diventa https); null se diretto o se il
         * selettore non risponde.
         */
        fun proxyFor(url: String, selector: ProxySelector?): Proxy? {
            if (selector == null) return null
            val uri = runCatching { URI(url.trim().replaceFirst(Regex("^wss://", RegexOption.IGNORE_CASE), "https://")) }.getOrNull()
                ?: return null
            if (uri.scheme == null || uri.host.isNullOrEmpty()) return null
            val first = runCatching { selector.select(uri) }.getOrNull()?.firstOrNull() ?: return null
            return first.takeIf { it.type() != Proxy.Type.DIRECT && it.address() is InetSocketAddress }
        }

        /** Il nome da cercare per [url] con [proxy]: il proxy se c'è, se no il server del relay; null se è già un IPv4. */
        fun hostToResolve(url: String, proxy: Proxy?): String? =
            host(url, proxy)?.takeIf { !IpText.isIpv4(it) }?.lowercase()

        private fun host(url: String, proxy: Proxy?): String? =
            (if (proxy != null) (proxy.address() as? InetSocketAddress)?.hostString else RelayUrl.host(url))?.takeIf { it.isNotEmpty() }

        /**
         * La strada per [url] con [proxy]. Senza proxy si risolve il nome del server del relay, con il proxy solo quello
         * del proxy ([hostToResolve]). [resolve] dà un IPv4 o null (nell'app: il DNS delle reti vere, al massimo 3 s); un
         * IPv4 scritto come numero non si cerca. Se non si trova, il client prova comunque col nome.
         */
        fun plan(url: String, proxy: Proxy?, resolve: (String) -> String?): RelayPath {
            val host = host(url, proxy) ?: return RelayPath(proxy = proxy)
            if (IpText.isIpv4(host)) return RelayPath(proxy = proxy, excludedIp = host)
            // 0.0.0.0 e 127.x valgono come «non trovato» ([ServerAddress.usable]): il ponte non parte mai lì.
            val ip = runCatching { resolve(host) }.getOrNull()?.takeIf { IpText.isIpv4(it) && ServerAddress.usable(host, it) }
                ?: return RelayPath(proxy = proxy)
            return RelayPath(proxy = proxy, pins = mapOf(host.lowercase() to ip), excludedIp = ip)
        }
    }
}
