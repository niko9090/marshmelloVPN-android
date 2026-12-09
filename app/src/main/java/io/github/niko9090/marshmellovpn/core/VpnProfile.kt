package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/**
 * Dati della VPN di questo telefono (la chiave privata no: sta a parte, cifrata con il Keystore di Android).
 * [manual] = profilo da un .conf WireGuard, con chiave e indirizzo già decisi: non si registra sul server.
 * [relay] = la chiave `Relay` del .conf (vuota per il profilo dell'account: lì vale l'indirizzo del server, [RelayUrl]).
 */
@Serializable
data class VpnProfile(
    val deviceName: String = "",
    val address: String = "",
    val endpoint: String = "",
    val lanEndpoint: String = "",
    val serverPublicKey: String = "",
    val dns: String = "",
    val allowedIPs: String = VpnDefaults.NETWORK,
    val persistentKeepalive: Int = VpnDefaults.KEEPALIVE,
    val manual: Boolean = false,
    val relay: String = "",
) {
    /** Indirizzo VPN senza «/32» (come lo mostra la plancia). */
    val shortAddress: String get() = DashboardModel.stripMask(address)

    /** Vero se manca qualcosa per accendere il tunnel. */
    fun isComplete(hasKey: Boolean): Boolean =
        hasKey && WireGuardKeys.isValidKey(serverPublicKey) && endpoint.isNotEmpty() && WireGuardConfig.parseCidr(address) != null

    fun toConfig(privateKey: String): WireGuardConfig = WireGuardConfig(
        privateKey = privateKey,
        address = address,
        dns = dns,
        peerPublicKey = serverPublicKey,
        endpoint = endpoint,
        lanEndpoint = lanEndpoint,
        allowedIPs = allowedIPs.ifBlank { VpnDefaults.NETWORK },
        persistentKeepalive = persistentKeepalive,
        relay = relay,
    )

    /** Riporta nel profilo i dati assegnati dal server. */
    fun withGrant(grant: VpnGrant): VpnProfile = copy(
        deviceName = grant.name.ifEmpty { deviceName },
        address = grant.address,
        endpoint = grant.endpoint,
        lanEndpoint = grant.lanEndpoint,
        serverPublicKey = grant.serverPublicKey,
        dns = grant.dns,
        allowedIPs = grant.allowedIPs,
        persistentKeepalive = grant.persistentKeepalive,
        manual = false,
    )
}

/** Risposta del server a `POST /v1/vpn/devices`: tutto ciò che serve per il profilo (la chiave privata resta qui). */
data class VpnGrant(
    val name: String,
    val address: String,
    val serverPublicKey: String,
    val endpoint: String,
    val allowedIPs: String,
    val dns: String,
    val persistentKeepalive: Int,
    val lanEndpoint: String = "",
) {
    companion object {
        /** @throws IllegalArgumentException se mancano dati essenziali. */
        fun parse(json: JsonObject): VpnGrant {
            fun str(name: String): String = (json[name] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            val lan = str("lanEndpoint")
            val grant = VpnGrant(
                name = str("name"),
                address = str("address"),
                serverPublicKey = str("serverPublicKey"),
                endpoint = str("endpoint"),
                allowedIPs = str("allowedIPs").ifEmpty { VpnDefaults.NETWORK },
                dns = str("dns"),
                persistentKeepalive = (json["persistentKeepalive"] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: VpnDefaults.KEEPALIVE,
                lanEndpoint = if (WireGuardConfig.parseEndpoint(lan) != null) lan else "",
            )
            if (!WireGuardKeys.isValidKey(grant.serverPublicKey) || WireGuardConfig.parseCidr(grant.address) == null || grant.endpoint.isEmpty())
                throw IllegalArgumentException("Risposta VPN del server incompleta o non valida.")
            return grant
        }
    }
}

/** Le regole dei nomi dei dispositivi nella VPN (le stesse del server). */
object DeviceNames {
    /** Nome accettato dal server: lettere, cifre, spazio e . _ - (il resto diventa «-»), al massimo 64 caratteri. */
    fun safeName(name: String?): String {
        val s = (name ?: "").trim().map { c ->
            if ((c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '.' || c == '_' || c == '-' || c == ' ') c else '-'
        }.joinToString("")
        return if (s.isEmpty()) "PC" else s.take(64)
    }

    /**
     * Nome proposto per il telefono: il modello (per esempio «Pixel 8») ripulito con le regole dei nomi; le lettere
     * accentate perdono l'accento invece di diventare «-». Se il modello non dice niente: «Telefono».
     */
    fun phoneName(model: String?, manufacturer: String? = null): String {
        val m = (model ?: "").trim()
        val base = when {
            m.isEmpty() -> (manufacturer ?: "").trim()
            manufacturer != null && manufacturer.isNotBlank() && m.length <= 4 && !m.startsWith(manufacturer.trim(), ignoreCase = true) ->
                manufacturer.trim().replaceFirstChar { it.uppercase() } + " " + m
            else -> m
        }
        val plain = java.text.Normalizer.normalize(base, java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        val cleaned = safeName(plain).replace(Regex("-{2,}"), "-").trim('-', ' ')
        return if (cleaned.isEmpty() || cleaned == "PC") "Telefono" else cleaned
    }

    /**
     * Il primo nome libero partendo da [base]: «base» se nessuno lo usa, altrimenti «base 2», «base 3»… (al massimo 64
     * caratteri: si accorcia la base). Il confronto ignora maiuscole e minuscole.
     */
    fun freeName(base: String, taken: Collection<String>): String {
        val clean = safeName(base).trim().ifEmpty { "Telefono" }
        val used = taken.map { it.trim().lowercase() }.toSet()
        if (clean.lowercase() !in used) return clean
        var n = 2
        while (true) {
            val suffix = " $n"
            val name = clean.take(64 - suffix.length).trimEnd() + suffix
            if (name.lowercase() !in used) return name
            n++
        }
    }

    /** Da 1 a 64 caratteri tra lettere senza accenti, cifre, spazio e . _ - (senza spazi ai bordi). */
    fun isValid(name: String?): Boolean =
        name != null && name.length in 1..64 && name.trim() == name &&
            name.all { (it in 'A'..'Z') || (it in 'a'..'z') || (it in '0'..'9') || it == '.' || it == '_' || it == ' ' || it == '-' }
}
