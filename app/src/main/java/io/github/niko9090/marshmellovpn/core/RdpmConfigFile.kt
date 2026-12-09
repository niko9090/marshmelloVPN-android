package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

/** Il file di configurazione non è valido: [errors] elenca tutti i problemi, in italiano. */
class ConfigFileException(val errors: List<String>) : IllegalArgumentException(
    if (errors.size == 1) errors[0] else errors.mapIndexed { i, e -> "${i + 1}) $e" }.joinToString(" "),
)

/** Parte VPN del file di configurazione. */
data class RdpmConfigVpn(
    val endpoint: String = "",
    val serverPublicKey: String = "",
    val network: String = VpnDefaults.NETWORK,
    val allowedIPs: String = "",
    val dns: String = "",
    val keepalive: Int = VpnDefaults.KEEPALIVE,
    /** Vero: la chiave privata nasce sul telefono e al server va solo la pubblica. */
    val requestKeyFromServer: Boolean = false,
    val address: String = "",
    /** Presente solo se il file era un .conf WireGuard. */
    val privateKey: String = "",
    /** Endpoint del server nella sua LAN: solo dai .conf che lo hanno (profili di Windows). */
    val lanEndpoint: String = "",
    /** Indirizzo del relay (chiave `Relay`): solo dai .conf che lo hanno. */
    val relay: String = "",
) {
    val effectiveAllowedIPs: String get() = allowedIPs.ifEmpty { network }

    override fun toString(): String = "RdpmConfigVpn(endpoint=$endpoint, requestKeyFromServer=$requestKeyFromServer, address=$address)"
}

/**
 * File di configurazione `.rdpmconfig` (JSON leggibile, commenti e virgole finali ammessi) preparato da chi gestisce il
 * server; accetta anche un normale .conf WireGuard. Le chiavi che cominciano con «_» sono commenti. Contiene segreti.
 */
data class RdpmConfigFile(
    val serverUrl: String = "",
    val serverUrlInside: String = "",
    val registrationCode: String = "",
    val username: String = "",
    val password: String = "",
    val vpn: RdpmConfigVpn? = null,
    val fromWireGuardConf: Boolean = false,
) {
    val hasSecrets: Boolean get() = password.isNotEmpty() || (vpn?.privateKey?.isNotEmpty() == true) || registrationCode.isNotEmpty()

    val hasAccount: Boolean get() = username.isNotEmpty() && password.isNotEmpty()

    /** Indirizzi da provare per il server: il pubblico, poi quello interno. */
    fun serverCandidates(): List<String> = buildList {
        if (serverUrl.isNotEmpty()) add(serverUrl)
        if (serverUrlInside.isNotEmpty() && serverUrlInside != serverUrl) add(serverUrlInside)
    }

    override fun toString(): String = "RdpmConfigFile(serverUrl=$serverUrl, username=$username, vpn=$vpn)"

    companion object {
        const val EXTENSION = ".rdpmconfig"
        const val FORMAT_NAME = "rdpmconfig"
        const val CURRENT_VERSION = 1

        @OptIn(ExperimentalSerializationApi::class)
        private val json = Json {
            allowComments = true
            allowTrailingComma = true
            isLenient = false
        }

        /** @throws ConfigFileException se il testo non è un file di configurazione valido. */
        fun parse(text: String?): RdpmConfigFile {
            val t = (text ?: "").trimStart('\uFEFF').trim()
            if (t.isEmpty()) throw ConfigFileException(listOf("Il file è vuoto."))
            return if (t.startsWith("{")) parseJson(t) else parseWireGuard(t)
        }

        private fun parseJson(text: String): RdpmConfigFile {
            val root: JsonElement = try {
                json.parseToJsonElement(text)
            } catch (e: SerializationException) {
                throw ConfigFileException(listOf("Il file non è un JSON valido (${e.message?.lineSequence()?.firstOrNull() ?: "errore di lettura"}). Chiedi di nuovo il file a chi gestisce il server."))
            } catch (e: IllegalArgumentException) {
                throw ConfigFileException(listOf("Il file non è un JSON valido. Chiedi di nuovo il file a chi gestisce il server."))
            }
            if (root !is JsonObject) throw ConfigFileException(listOf("Il file di configurazione deve contenere un oggetto JSON."))
            val errors = mutableListOf<String>()

            val fmt = str(root, "formato")
            if (fmt.isNotEmpty() && !fmt.equals(FORMAT_NAME, ignoreCase = true))
                errors += "Il campo «formato» vale «$fmt» ma deve essere «$FORMAT_NAME»: non è un file di configurazione di marshmelloVPN."
            root["versione"]?.let { ver ->
                val v = (ver as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                if (v == null || v < 1) errors += "Il campo «versione» deve essere un numero intero (1)."
                else if (v > CURRENT_VERSION)
                    errors += "Il file è della versione $v, più nuova di quelle che questa app conosce ($CURRENT_VERSION): aggiorna marshmelloVPN."
            }

            val server = obj(root, "server", errors)
            val account = obj(root, "account", errors)
            val vpnEl = obj(root, "vpn", errors)

            val url = serverAddress(server, "url", "server.url", errors)
            val inside = serverAddress(server, "urlInterno", "server.urlInterno", errors)
            val code = str(server, "codiceRegistrazione")
            val user = str(account, "utente")
            val pass = (account?.get("password") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: ""
            if (user.isEmpty() != pass.isEmpty())
                errors += "Nella sezione «account» servono sia «utente» sia «password» (o nessuno dei due)."

            val vpn = vpnEl?.let { readVpn(it, errors) }
            if (url.isEmpty() && inside.isEmpty() && vpn == null)
                errors += "Il file non contiene niente di utile: mancano l'indirizzo del server («server.url») e i dati della VPN («vpn»)."
            if (vpn?.requestKeyFromServer == true && url.isEmpty() && inside.isEmpty())
                errors += "Con «richiediChiaveAlServer» serve l'indirizzo del server («server.url»)."

            if (errors.isNotEmpty()) throw ConfigFileException(errors)
            return RdpmConfigFile(
                serverUrl = url, serverUrlInside = inside, registrationCode = code,
                username = user, password = pass, vpn = vpn,
            )
        }

        private fun readVpn(el: JsonObject, errors: MutableList<String>): RdpmConfigVpn {
            val endpoint = str(el, "endpoint")
            val key = str(el, "chiavePubblicaServer")
            var net = str(el, "rete")
            val allowed = str(el, "allowedIPs")
            val dns = str(el, "dns")
            val address = str(el, "indirizzo")
            var auto = false
            el["richiediChiaveAlServer"]?.let { r ->
                val b = (r as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
                if (b == null) errors += "«vpn.richiediChiaveAlServer» deve essere true o false." else auto = b
            }
            var keepalive = VpnDefaults.KEEPALIVE
            el["keepalive"]?.let { k ->
                val v = (k as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull
                if (v == null || v !in 0..65535) errors += "«vpn.keepalive» deve essere un numero di secondi tra 0 e 65535 (di solito 25)."
                else keepalive = v
            }

            if (endpoint.isEmpty())
                errors += "Manca «vpn.endpoint» (indirizzo pubblico del server WireGuard, per esempio vpn.example.com:51820)."
            else if (WireGuardConfig.parseEndpoint(endpoint) == null)
                errors += "«vpn.endpoint» (\"$endpoint\") deve essere nome-o-IP:porta, per esempio vpn.example.com:51820."
            if (key.isEmpty())
                errors += "Manca «vpn.chiavePubblicaServer» (la chiave pubblica del server WireGuard, 44 caratteri)."
            else if (!WireGuardKeys.isValidKey(key))
                errors += "«vpn.chiavePubblicaServer» non è una chiave WireGuard valida (32 byte in base64, 44 caratteri che finiscono con «=»)."
            if (net.isEmpty()) net = VpnDefaults.NETWORK
            else if (WireGuardConfig.parseCidr(net) == null)
                errors += "«vpn.rete» (\"$net\") deve essere una rete IPv4 con prefisso, per esempio 10.66.0.0/24."
            if (allowed.isNotEmpty() && !cidrList(allowed))
                errors += "«vpn.allowedIPs» (\"$allowed\") deve contenere reti IPv4 con prefisso separate da virgole, per esempio 10.66.0.0/24."
            if (dns.isNotEmpty() && !WireGuardConfig.splitList(dns).all { IpText.isIp(it) })
                errors += "«vpn.dns» deve essere uno o più indirizzi IP separati da virgole."
            if (address.isNotEmpty() && WireGuardConfig.parseCidr(address) == null)
                errors += "«vpn.indirizzo» (\"$address\") deve essere IPv4 con prefisso, per esempio 10.66.0.2/32."
            return RdpmConfigVpn(
                endpoint = endpoint, serverPublicKey = key, network = net, allowedIPs = allowed, dns = dns,
                keepalive = keepalive, requestKeyFromServer = auto, address = address,
            )
        }

        private fun cidrList(text: String): Boolean {
            val parts = WireGuardConfig.splitList(text)
            return parts.isNotEmpty() && parts.all { WireGuardConfig.parseCidr(it) != null }
        }

        private fun serverAddress(parent: JsonObject?, name: String, label: String, errors: MutableList<String>): String {
            val raw = str(parent, name)
            if (raw.isEmpty()) return ""
            return try {
                ServerUrl.normalize(raw)
            } catch (_: IllegalArgumentException) {
                errors += "«$label» (\"$raw\") non è un indirizzo valido: scrivi per esempio https://vpn.example.com:8443."
                ""
            }
        }

        private fun str(el: JsonObject?, name: String): String =
            (el?.get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim() ?: ""

        private fun obj(root: JsonObject, name: String, errors: MutableList<String>): JsonObject? {
            val v = root[name] ?: return null
            if (v is JsonNull) return null
            if (v !is JsonObject) {
                errors += "«$name» deve essere un oggetto JSON ({ ... })."
                return null
            }
            return v
        }

        private fun parseWireGuard(text: String): RdpmConfigFile {
            if (!text.contains("[Interface]", ignoreCase = true))
                throw ConfigFileException(listOf("Il file non è né un file di configurazione marshmelloVPN (.rdpmconfig, JSON) né un .conf WireGuard."))
            val wg = try {
                WireGuardConfig.parse(text)
            } catch (e: IllegalArgumentException) {
                throw ConfigFileException(listOf("Il file .conf di WireGuard non è leggibile: " + e.message))
            }
            val problems = wg.validate()
            if (problems.isNotEmpty()) throw ConfigFileException(problems)
            return RdpmConfigFile(
                fromWireGuardConf = true,
                vpn = RdpmConfigVpn(
                    endpoint = wg.endpoint, serverPublicKey = wg.peerPublicKey, network = VpnDefaults.NETWORK,
                    allowedIPs = wg.allowedIPs, dns = wg.dns, keepalive = wg.persistentKeepalive,
                    address = wg.address, privateKey = wg.privateKey, requestKeyFromServer = false,
                    lanEndpoint = wg.lanEndpoint, relay = wg.relay,
                ),
            )
        }
    }
}
