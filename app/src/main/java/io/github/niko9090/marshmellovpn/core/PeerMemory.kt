package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.TreeMap

/** Ciò che si sa di un PC per accenderlo quando è spento. */
@Serializable
data class KnownPeer(val address: String, val info: PeerInfo, val seenEpochMs: Long)

/**
 * Ciò che il telefono sa degli altri PC della VPN (indirizzi fisici e reti), imparato con «info» quando sono accesi.
 * I nomi non badano alle maiuscole. Si salva come JSON ([toJson] / [fromJson]).
 */
class KnownPeers(initial: Map<String, KnownPeer> = emptyMap()) {
    private val peers = TreeMap<String, KnownPeer>(String.CASE_INSENSITIVE_ORDER).apply { putAll(initial) }

    fun find(name: String): PeerInfo? = synchronized(peers) { peers[name]?.info }

    fun seenEpochMs(name: String): Long? = synchronized(peers) { peers[name]?.seenEpochMs }

    /** Aggiorna ciò che si sa di un PC; true se è cambiato qualcosa di utile (indirizzi fisici, reti o indirizzo). */
    fun remember(name: String, address: String, info: PeerInfo, nowEpochMs: Long): Boolean = synchronized(peers) {
        val clean = info.copy(
            name = name,
            macs = info.macs.mapNotNull { PeerProtocol.normalizeMac(it) }.distinct().take(PeerProtocol.MAX_MACS),
            networks = info.networks.filter { it.id.length in 1..120 }.take(16),
        )
        val old = peers[name]
        val changed = old == null || old.address != address || old.info.macs != clean.macs || old.info.networks != clean.networks
        peers[name] = KnownPeer(address, clean, nowEpochMs)
        changed
    }

    /** Un PC rinominato: ciò che si sapeva passa al nome nuovo. */
    fun rename(old: String, new: String) = synchronized(peers) {
        peers.remove(old)?.let { peers[new] = it.copy(info = it.info.copy(name = new)) }
    }

    fun forget(name: String) = synchronized(peers) { peers.remove(name) }

    fun toJson(): String = synchronized(peers) { json.encodeToString(serializer, peers.toMap()) }

    companion object {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val serializer = MapSerializer(String.serializer(), KnownPeer.serializer())

        /** Da JSON salvato; un testo rovinato dà un elenco vuoto (si reimpara alla prossima occhiata). */
        fun fromJson(text: String?): KnownPeers = try {
            if (text.isNullOrBlank()) KnownPeers() else KnownPeers(json.decodeFromString(serializer, text))
        } catch (_: Exception) {
            KnownPeers()
        }
    }
}

/** Un PC seguito che si è acceso ([online]) o spento. */
data class PresenceChange(val name: String, val online: Boolean)

/**
 * «Avvisami quando si accende o si spegne»: confronta l'elenco dei PC con quello precedente e dice quali PC seguiti sono
 * cambiati. La prima occhiata non avvisa (non si sa com'era prima).
 */
class PresenceWatcher {
    private var last: Map<String, Boolean>? = null

    @Synchronized
    fun update(devices: List<Pair<String, Boolean>>, followed: Set<String>): List<PresenceChange> {
        val now = TreeMap<String, Boolean>(String.CASE_INSENSITIVE_ORDER)
        for ((name, online) in devices) now[name] = (now[name] ?: false) || online
        val before = last
        last = now
        if (before == null) return emptyList()
        val beforeCi = TreeMap<String, Boolean>(String.CASE_INSENSITIVE_ORDER).apply { putAll(before) }
        return followed.sortedWith(String.CASE_INSENSITIVE_ORDER).mapNotNull { name ->
            val was = beforeCi[name] ?: false
            val isOn = now[name] ?: false
            if (was != isOn) PresenceChange(name, isOn) else null
        }
    }

    companion object {
        /** Titolo e testo dell'avviso. */
        fun notification(changes: List<PresenceChange>): Pair<String, String> {
            if (changes.size == 1) {
                val c = changes[0]
                return if (c.online) "${c.name} è in linea" to "Si è appena collegato alla VPN."
                else "${c.name} non è più in linea" to "Si è scollegato dalla VPN (spento, senza rete o VPN chiusa)."
            }
            val on = changes.filter { it.online }.map { it.name }
            val off = changes.filter { !it.online }.map { it.name }
            val parts = buildList {
                if (on.isNotEmpty()) add("In linea: " + on.joinToString(", "))
                if (off.isNotEmpty()) add("Non più in linea: " + off.joinToString(", "))
            }
            return "${changes.size} PC sono cambiati" to parts.joinToString("\n")
        }
    }
}

/** I PC per cui avvisare: un insieme di nomi che non bada alle maiuscole. */
class FollowList(names: Collection<String> = emptyList()) {
    private val set = java.util.TreeSet(String.CASE_INSENSITIVE_ORDER).apply {
        names.map { it.trim() }.filter { it.length in 1..200 }.forEach { add(it) }
    }

    val names: Set<String> get() = synchronized(set) { set.toSortedSet(String.CASE_INSENSITIVE_ORDER) }

    fun contains(name: String): Boolean = synchronized(set) { set.contains(name) }

    /** Accende o spegne l'avviso; true se è cambiato qualcosa. */
    fun set(name: String, follow: Boolean): Boolean = synchronized(set) { if (follow) set.add(name) else set.remove(name) }

    /** Un PC rinominato: l'avviso segue il nome nuovo. */
    fun rename(old: String, new: String): Boolean = synchronized(set) {
        if (set.remove(old)) {
            set.add(new)
            true
        } else false
    }

    fun toLines(): String = synchronized(set) { set.joinToString("\n") }

    companion object {
        fun fromLines(text: String?): FollowList = FollowList((text ?: "").lines())
    }
}
