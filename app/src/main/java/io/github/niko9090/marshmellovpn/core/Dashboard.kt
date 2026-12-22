package io.github.niko9090.marshmellovpn.core

import java.text.Collator
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Un PC della VPN come lo dà `GET /v1/vpn/overview` (gli stessi dati della pagina web /vpn del server). */
data class DashboardDevice(
    val name: String,
    val address: String,
    val connected: Boolean,
    val lastContact: Instant?,
    val deviceId: String? = null,
    val owner: String? = null,
)

/** [VpnOnly]: l'elenco dei PC si vede solo con la VPN accesa ([PcList]). */
enum class DashboardStatus { NotSignedIn, Ok, Empty, Unauthorized, Unreachable, Disabled, Error, VpnOnly }

/**
 * Una riga della plancia, già in testo italiano. [deviceName] è il nome del PC nella VPN (serve per inviargli file),
 * [name] quello mostrato.
 */
data class DashboardRow(
    val name: String,
    val address: String,
    val connected: Boolean,
    val stateText: String,
    val lastContactText: String,
    val deviceName: String = "",
    val owner: String? = null,
    val isThisDevice: Boolean = false,
    /**
     * Da questo telefono si arriva al PC adesso: false quando il server lo dà in linea ma la VPN del telefono non è
     * collegata (spenta, o accesa ma senza risposta dal server, per esempio su un Wi-Fi che la blocca).
     */
    val reachableFromHere: Boolean = true,
) {
    val device: String get() = deviceName.ifEmpty { name }
}

/** Cosa mostra la plancia: stato, messaggio (vuoto se va tutto bene) e righe. */
data class DashboardView(val status: DashboardStatus, val message: String, val rows: List<DashboardRow>)

/** Le regole della plancia dei PC che non dipendono dallo schermo (si provano da sole sulla JVM). */
object DashboardModel {
    const val REFRESH_SECONDS = 30

    private val collator: Collator = Collator.getInstance(Locale.ITALIAN).apply { strength = Collator.SECONDARY }

    /** Per nome come lo legge una persona: maiuscole e minuscole uguali. */
    val byName: Comparator<DashboardRow> = Comparator { a, b -> collator.compare(a.name, b.name) }

    fun notSignedIn(): DashboardView = DashboardView(
        DashboardStatus.NotSignedIn,
        "Per vedere i PC di marshmelloVPN serve l'accesso all'account: premi «Accedi…».",
        emptyList(),
    )

    fun fromDevices(devices: List<DashboardDevice>, now: Instant, zone: ZoneId = ZoneId.systemDefault()): DashboardView {
        val rows = devices.map { d ->
            DashboardRow(
                name = d.name,
                address = stripMask(d.address),
                connected = d.connected,
                stateText = if (d.connected) "In linea" else "Non in linea",
                lastContactText = lastContactText(d.lastContact, now, zone),
                deviceName = d.name,
                owner = d.owner,
            )
        }.sortedWith(compareByDescending<DashboardRow> { it.connected }.then(byName))
        return if (rows.isEmpty())
            DashboardView(DashboardStatus.Empty, "Nessun PC registrato in marshmelloVPN.", rows)
        else
            DashboardView(DashboardStatus.Ok, "", rows)
    }

    /**
     * Riepilogo in cima alla plancia: «6 di 9 PC in linea». Con la VPN del telefono non collegata ([connectedHere]
     * false) lo dice: i PC sono in linea sul server, ma da qui non si raggiungono.
     */
    fun summary(rows: List<DashboardRow>, connectedHere: Boolean = true): String {
        if (rows.isEmpty()) return ""
        val base = "${rows.count { it.connected }} di ${rows.size} PC in linea"
        return if (connectedHere) base else "$base sul server · tu non sei collegato"
    }

    /** Filtro della ricerca: nome mostrato, nome del PC, indirizzo o proprietario. */
    fun matches(row: DashboardRow, query: String?): Boolean {
        if (query.isNullOrBlank()) return true
        val q = query.trim()
        return row.name.contains(q, ignoreCase = true) ||
            row.deviceName.contains(q, ignoreCase = true) ||
            row.address.contains(q, ignoreCase = true) ||
            (row.owner?.contains(q, ignoreCase = true) ?: false)
    }

    fun fromError(e: Throwable): DashboardView = when {
        e is CleartextBlockedException -> fail(DashboardStatus.Unreachable, CleartextPolicy.BLOCKED_TEXT)
        e is SyncUnreachableException && e.serverDown -> fail(DashboardStatus.Unreachable,
            "Il server di sincronizzazione è spento o si sta riavviando. Riprova tra poco.")
        e is SyncUnreachableException -> fail(DashboardStatus.Unreachable,
            "Il server non risponde. Controlla la connessione e tira giù l'elenco per aggiornarlo.")
        e is SignInRequiredException -> fail(DashboardStatus.Unauthorized,
            e.message ?: "L'accesso all'account non è più valido: rifai l'accesso con «Accedi…».")
        e is SyncServerException && e.status == 401 -> fail(DashboardStatus.Unauthorized,
            "L'accesso all'account non è più valido: rifai l'accesso con «Accedi…».")
        e is SyncServerException && e.code == "vpn_disabled" -> fail(DashboardStatus.Disabled,
            "La VPN automatica non è attiva su questo server.")
        e is SyncServerException -> fail(DashboardStatus.Error, "Il server ha risposto con un errore: " + e.message)
        else -> fail(DashboardStatus.Error, "Non riesco a leggere i PC di marshmelloVPN: " + (e.message ?: e.toString()))
    }

    private fun fail(status: DashboardStatus, message: String) = DashboardView(status, message, emptyList())

    fun stripMask(address: String): String {
        val slash = address.indexOf('/')
        return (if (slash < 0) address else address.substring(0, slash)).trim()
    }

    private val dateFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")

    fun lastContactText(last: Instant?, now: Instant, zone: ZoneId = ZoneId.systemDefault()): String {
        if (last == null) return "mai"
        val age = Duration.between(last, now)
        return when {
            age < Duration.ofMinutes(1) -> "adesso"
            age < Duration.ofHours(1) -> "${age.toMinutes()} min fa"
            age < Duration.ofHours(24) -> "${age.toHours()} h fa"
            else -> dateFormat.format(last.atZone(zone))
        }
    }
}
