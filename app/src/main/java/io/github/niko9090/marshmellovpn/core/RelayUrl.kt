package io.github.niko9090.marshmellovpn.core

import java.net.Inet4Address
import java.net.InetAddress
import java.net.URI
import java.net.URISyntaxException

/**
 * L'indirizzo del relay: il collegamento di riserva via HTTPS (documento «VPN via HTTPS», protocollo relay versione 1).
 * Quando WireGuard in UDP non riceve risposta (un firewall che lo riconosce dal contenuto e lo blocca), gli stessi
 * pacchetti passano dentro un WebSocket verso il server di sincronizzazione, che li consegna a WireGuard.
 *
 * L'indirizzo è il primo di questi che si applica:
 * 1. la chiave `Relay = wss://…` nella sezione `[Peer]` del profilo (come `LanEndpoint`);
 * 2. l'indirizzo `https://` del server dell'account, con lo stesso nome e la stessa porta: il percorso diventa
 *    [PATH] (sostituito, non aggiunto);
 * 3. il nome dell'endpoint pubblico con la porta fissa del server, [SERVER_PORT] (Caddyfile).
 */
object RelayUrl {
    const val PATH = "/v1/vpn/relay"
    const val SERVER_PORT = 8443

    /** Il sottoprotocollo WebSocket della versione 1 (`Sec-WebSocket-Protocol`). */
    const val SUBPROTOCOL = "marshmellovpn-relay.1"

    /** Regola 1: la chiave `Relay`, così com'è (schema e nome in minuscolo, senza «:443»); null se non è `wss://nome…`. */
    fun parse(text: String?): String? {
        val t = (text ?: "").trim()
        if (t.isEmpty()) return null
        val uri = uri(t) ?: return null
        if (!uri.scheme.equals("wss", ignoreCase = true)) return null
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        if (uri.port != -1 && uri.port !in 1..65535) return null
        val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
        val path = uri.rawPath.orEmpty()
        val query = uri.rawQuery?.let { "?$it" } ?: ""
        return "wss://${host.lowercase()}$port$path$query"
    }

    /** Regola 2: dall'indirizzo `https://` del server dell'account; null se non è https (il ripiego http vale solo nel tunnel). */
    fun fromServerUrl(serverUrl: String?): String? {
        val normalized = runCatching { ServerUrl.normalize(serverUrl) }.getOrNull() ?: return null
        if (!normalized.startsWith("https://")) return null
        val uri = uri(normalized) ?: return null
        val host = uri.host?.takeIf { it.isNotEmpty() } ?: return null
        val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
        return "wss://$host$port$PATH"
    }

    /** Regola 3: dal nome (o IP) dell'endpoint pubblico, con la porta fissa del server. */
    fun fromEndpoint(endpoint: String?): String? {
        val ep = WireGuardConfig.parseEndpoint(endpoint) ?: return null
        return "wss://${ep.host.lowercase()}:$SERVER_PORT$PATH"
    }

    /**
     * La chiave `Relay` c'è ma non è un indirizzo valido: si ignora (si scrive una volta nel registro) e vale la regola
     * dopo. Non rende mai invalido il profilo e non impedisce l'UDP.
     */
    fun invalidKey(text: String?): Boolean = !text.isNullOrBlank() && parse(text) == null

    /** La prima regola che si applica; una chiave `Relay` non valida non ferma le altre. */
    fun choose(relayKey: String?, accountServerUrl: String?, endpoint: String?): String? =
        parse(relayKey) ?: fromServerUrl(accountServerUrl) ?: fromEndpoint(endpoint)

    /**
     * L'indirizzo per il profilo del telefono. L'indirizzo del server dell'account vale solo per il profilo che il server
     * ha dato (un .conf importato può essere di un altro server): per un .conf vale la chiave `Relay` o la regola 3.
     */
    fun forProfile(profile: VpnProfile, accountServerUrl: String?): String? =
        choose(profile.relay, if (profile.manual) null else accountServerUrl, profile.endpoint)

    /**
     * L'IPv4 del server del relay, trovato all'accensione del relay: con «tutto il traffico» esce dalle rotte del tunnel
     * ([TunnelPlan]) e il client del relay si collega proprio lì ([RelayHttp]). Prova le ricerche in ordine (nell'app
     * prima le reti vere, mai il tunnel, poi il DNS di sistema); una che non riesce o non ha IPv4 non ferma le altre.
     * Un IPv4 scritto come numero non si cerca.
     */
    fun firstIpv4(host: String, lookups: List<(String) -> List<InetAddress>>): String? {
        if (IpText.isIpv4(host)) return host
        for (lookup in lookups) {
            val found = runCatching { lookup(host) }.getOrNull()?.firstOrNull { it is Inet4Address }?.hostAddress
            if (found != null && IpText.isIpv4(found)) return found
        }
        return null
    }

    /** Il nome (o l'IP) del server del relay, per trovarne l'IPv4. */
    fun host(url: String?): String? = uri((url ?: "").trim())?.host?.takeIf { it.isNotEmpty() }

    private fun uri(text: String): URI? = try {
        URI(text)
    } catch (_: URISyntaxException) {
        null
    }
}
