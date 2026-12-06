package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.UUID

/** Una rete locale di un PC: la riconosce il router (lo stesso router = la stessa rete). */
@Serializable
data class PeerNetwork(
    /** «router:AA-BB-…» (indirizzo fisico del router) o, se non si sa, «rete:192.168.1.0/24@192.168.1.1». */
    val id: String = "",
    val subnet: String = "",
    val gateway: String = "",
)

/** Ciò che un PC dice di sé agli altri: come svegliarlo e in quali reti locali si trova. */
@Serializable
data class PeerInfo(
    val name: String = "",
    val macs: List<String> = emptyList(),
    val networks: List<PeerNetwork> = emptyList(),
)

/**
 * Messaggi fra i dispositivi di marshmelloVPN (UDP [PeerProtocol.PORT] sugli indirizzi VPN): «info» (chi sei, in che rete
 * sei, come ti accendo) e «accendi» (manda il pacchetto magico nella tua rete). JSON come `JsonSerializerDefaults.Web` di
 * .NET: nomi camelCase, i null non si scrivono.
 */
data class PeerMessage(
    val v: Int = PeerProtocol.VERSION,
    val op: String = "",
    val id: String = "",
    val macs: List<String>? = null,
    val info: PeerInfo? = null,
    val sent: Int = 0,
    val error: String = "",
)

object PeerProtocol {
    const val PORT = 51830
    const val VERSION = 1
    const val MAX_DATAGRAM = 4096
    const val MAX_MACS = 8
    const val OP_INFO = "info"
    const val OP_WAKE = "accendi"

    private val json = Json { encodeDefaults = true }

    /** Il messaggio in byte UTF-8, campi nell'ordine di .NET (v, op, id, macs, info, sent, error). */
    fun encode(message: PeerMessage): ByteArray {
        val obj = buildJsonObject {
            put("v", message.v)
            put("op", message.op)
            put("id", message.id)
            message.macs?.let { macs -> put("macs", buildJsonArray { macs.forEach { add(JsonPrimitive(it)) } }) }
            message.info?.let { put("info", json.encodeToJsonElement(PeerInfo.serializer(), it)) }
            put("sent", message.sent)
            put("error", message.error)
        }
        val bytes = obj.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size <= MAX_DATAGRAM) { "Messaggio troppo lungo." }
        return bytes
    }

    /** Null se il pacchetto non è un messaggio valido (troppo lungo, rovinato, versione diversa, numero mancante). */
    fun decode(data: ByteArray, length: Int = data.size): PeerMessage? {
        if (length <= 0 || length > MAX_DATAGRAM) return null
        return try {
            val root = Json.parseToJsonElement(String(data, 0, length, Charsets.UTF_8)) as? JsonObject ?: return null
            val v = root.ci("v")?.asInt() ?: return null
            val op = root.ci("op")?.asString() ?: return null
            val id = root.ci("id")?.asString() ?: return null
            if (v != VERSION || id.length !in 1..64 || (op != OP_INFO && op != OP_WAKE)) return null
            PeerMessage(
                v = v,
                op = op,
                id = id,
                macs = (root.ci("macs") as? JsonArray)?.mapNotNull { it.asString() },
                info = (root.ci("info") as? JsonObject)?.let { decodeInfo(it) },
                sent = root.ci("sent")?.asInt() ?: 0,
                error = root.ci("error")?.asString() ?: "",
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeInfo(o: JsonObject): PeerInfo = PeerInfo(
        name = o.ci("name")?.asString() ?: "",
        macs = (o.ci("macs") as? JsonArray)?.mapNotNull { it.asString() } ?: emptyList(),
        networks = (o.ci("networks") as? JsonArray)?.mapNotNull { n ->
            (n as? JsonObject)?.let {
                PeerNetwork(
                    id = it.ci("id")?.asString() ?: "",
                    subnet = it.ci("subnet")?.asString() ?: "",
                    gateway = it.ci("gateway")?.asString() ?: "",
                )
            }
        } ?: emptyList(),
    )

    /** Come .NET con `PropertyNameCaseInsensitive`: prima il nome esatto, poi senza badare alle maiuscole. */
    private fun JsonObject.ci(name: String): JsonElement? =
        (this[name] ?: entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value)?.takeIf { it !is JsonNull }

    private fun JsonElement.asString(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.content

    /** Numero intero, anche scritto come testo (`AllowReadingFromString` di .NET). */
    private fun JsonElement.asInt(): Int? = (this as? JsonPrimitive)?.content?.toIntOrNull()

    fun newId(): String = UUID.randomUUID().toString().replace("-", "")

    fun info(): PeerMessage = PeerMessage(op = OP_INFO, id = newId())

    fun wake(macs: List<String>): PeerMessage = PeerMessage(op = OP_WAKE, id = newId(), macs = macs)

    /**
     * Indirizzo fisico in forma «AA-BB-CC-DD-EE-FF» (accetta anche «:», «.», spazi o niente separatori); null se non è
     * valido per il risveglio (tutto zero, broadcast o multicast).
     */
    fun normalizeMac(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val hex = text.filter { it.isHex() }
        val rest = text.filter { !it.isHex() }
        if (hex.length != 12 || rest.any { it != '-' && it != ':' && it != ' ' && it != '.' }) return null
        val bytes = ByteArray(6) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        if (bytes.all { it == 0.toByte() } || bytes.all { it == 0xFF.toByte() } || (bytes[0].toInt() and 1) == 1) return null
        return bytes.joinToString("-") { "%02X".format(it.toInt() and 0xFF) }
    }

    private fun Char.isHex(): Boolean = this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

    /** Il «pacchetto magico» del Wake-on-LAN: 6 byte 0xFF e poi 16 volte l'indirizzo fisico (102 byte). */
    fun magicPacket(mac: String): ByteArray {
        val normalized = normalizeMac(mac) ?: throw IllegalArgumentException("Indirizzo fisico non valido.")
        val m = normalized.split('-').map { it.toInt(16).toByte() }
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (i in 0 until 16) for (j in 0 until 6) packet[6 + i * 6 + j] = m[j]
        return packet
    }

    /** L'indirizzo broadcast di una rete (192.168.1.255 per 192.168.1.x/24). */
    fun broadcast(address: String, prefix: Int): String {
        val b = IpText.parseIpv4(address) ?: throw IllegalArgumentException("Indirizzo non valido.")
        for (i in 0 until 4) {
            val bits = (prefix - i * 8).coerceIn(0, 8)
            b[i] = b[i] or (0xFF shr bits)
        }
        return IpText.format(b)
    }

    /** La rete di un indirizzo (192.168.1.0 per 192.168.1.7/24). */
    fun network(address: String, prefix: Int): String {
        val b = IpText.parseIpv4(address) ?: throw IllegalArgumentException("Indirizzo non valido.")
        for (i in 0 until 4) {
            val bits = (prefix - i * 8).coerceIn(0, 8)
            b[i] = b[i] and ((0xFF shl (8 - bits)) and 0xFF)
        }
        return IpText.format(b)
    }

    /** Identificativo di una rete: il router per indirizzo fisico se si sa, altrimenti rete e router per indirizzo IP. */
    fun networkId(subnet: String, gateway: String, gatewayMac: String?): String =
        normalizeMac(gatewayMac)?.let { "router:$it" } ?: "rete:$subnet@$gateway"
}

/** Un PC della VPN acceso, con ciò che si sa di lui (null se non ha risposto). */
data class WakeRelayCandidate(val name: String, val address: String, val info: PeerInfo?)

/** Chi può accendere un PC spento: un PC acceso della VPN che si trova nella sua stessa rete locale. */
object WakePlanner {
    /** Le reti in comune fra due PC (per identificativo del router). */
    fun sameNetwork(a: PeerInfo, b: PeerInfo): Boolean =
        a.networks.any { x -> x.id.isNotEmpty() && b.networks.any { y -> x.id.equals(y.id, ignoreCase = true) } }

    /**
     * Il telefono è nella stessa rete del PC: stessa sottorete e stesso router (per indirizzo IP: Android non dice
     * l'indirizzo fisico del router alle app).
     */
    fun phoneOnSameNetwork(target: PeerInfo, phoneNetworks: List<PeerNetwork>): Boolean =
        target.networks.any { t ->
            phoneNetworks.any { p ->
                (t.subnet.isNotEmpty() && t.gateway.isNotEmpty() && t.subnet == p.subnet && t.gateway == p.gateway) ||
                    (t.id.isNotEmpty() && t.id.equals(p.id, ignoreCase = true))
            }
        }

    /** I PC accesi nella stessa rete del PC da accendere (prima quelli con la rete riconosciuta dal router). */
    fun relays(target: PeerInfo, online: List<WakeRelayCandidate>): List<WakeRelayCandidate> =
        online.filter { c -> c.info != null && !c.info.name.equals(target.name, ignoreCase = true) && sameNetwork(target, c.info) }
            .sortedWith(
                compareByDescending<WakeRelayCandidate> { c ->
                    c.info!!.networks.any { n -> n.id.startsWith("router:") && target.networks.any { it.id == n.id } }
                }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name },
            )

    /** Si può provare ad accenderlo: si conosce almeno un indirizzo fisico. */
    fun canWake(target: PeerInfo?): Boolean = target != null && target.macs.isNotEmpty()

    fun noRelayText(name: String): String =
        "Nessun PC acceso con marshmelloVPN si trova nella stessa rete di $name: per accenderlo da lontano serve un PC già acceso lì (anche un altro PC dell'ufficio o di casa)."

    fun unknownText(name: String): String =
        "Non so ancora come accendere $name: marshmelloVPN lo impara la prima volta che lo vede acceso con la VPN collegata."

    fun sentText(name: String, relay: String): String =
        "Ho chiesto a $relay di accendere $name. Se il PC ha il Wake-on-LAN attivo (nel BIOS e nella scheda di rete), tra un minuto o due compare in linea."

    fun sentLocallyText(name: String): String =
        "Pacchetto di accensione mandato a $name da questo telefono (siete nella stessa rete). Se ha il Wake-on-LAN attivo, tra un minuto o due compare in linea."

    fun failedText(name: String, lastError: String): String = "Non sono riuscito a far accendere $name ($lastError)."

    const val VPN_OFF_TEXT = "Per accendere un PC da lontano serve la VPN collegata: premi «Collega» e riprova."
}
