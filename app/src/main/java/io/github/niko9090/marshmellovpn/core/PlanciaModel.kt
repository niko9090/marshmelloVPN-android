package io.github.niko9090.marshmellovpn.core

import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.time.Duration
import java.util.Locale

/** Le regole della plancia che riguardano questo telefono e le azioni sui PC (come `PlanciaModel.cs` di Windows). */
object PlanciaModel {
    /** La riga è questo telefono: stesso indirizzo VPN del profilo. */
    fun isThisDevice(row: DashboardRow, myAddress: String): Boolean =
        myAddress.isNotEmpty() && row.address.equals(DashboardModel.stripMask(myAddress), ignoreCase = true)

    /**
     * Le righe come le si vede da qui: il telefono è «In linea · sei qui» quando la sua VPN è accesa («VPN spenta»
     * altrimenti), sempre per primo; poi i PC in linea, poi per nome.
     */
    fun withThisDevice(rows: List<DashboardRow>, myAddress: String, tunnelOn: Boolean): List<DashboardRow> =
        rows.map { r ->
            if (isThisDevice(r, myAddress)) r.copy(
                connected = tunnelOn,
                stateText = if (tunnelOn) "In linea · sei qui" else "VPN spenta",
                lastContactText = if (tunnelOn) "adesso" else r.lastContactText,
                isThisDevice = true,
            ) else r
        }.let { ordered(it) }

    /**
     * Le righe come le si vede da qui, secondo lo stato vero della VPN del telefono ([state], quello della parte alta),
     * non solo «tunnel acceso»: un tunnel acceso su un Wi-Fi che blocca WireGuard non porta da nessuna parte.
     * - Collegata: come [withThisDevice] con la VPN accesa.
     * - Altrimenti il telefono dice perché non è in linea, e i PC che il server dà in linea restano «In linea sul
     *   server» ma con [DashboardRow.reachableFromHere] false: da qui adesso non si raggiungono.
     */
    fun asSeenFromHere(rows: List<DashboardRow>, myAddress: String, state: VpnState): List<DashboardRow> {
        val here = state == VpnState.Collegata
        val mine = withThisDevice(rows, myAddress, here)
        if (here) return mine
        return mine.map { r ->
            when {
                r.isThisDevice -> r.copy(stateText = notHereText(state))
                r.connected -> r.copy(stateText = "In linea sul server · da qui non lo raggiungi", reachableFromHere = false)
                else -> r
            }
        }
    }

    /** Lo stato del telefono nella plancia quando la sua VPN non è collegata. */
    fun notHereText(state: VpnState): String = when (state) {
        VpnState.Collegata -> "In linea · sei qui"
        VpnState.Spenta -> "VPN spenta"
        VpnState.Collegamento -> "Mi collego…"
        VpnState.Scollegamento -> "Mi scollego…"
        VpnState.NonRaggiungibile, VpnState.MaiRisposto -> "Non collegato: il server non risponde"
        VpnState.Errore -> "Non collegato: errore della VPN"
    }

    /** Questo telefono prima, poi quelli in linea, poi per nome. */
    fun ordered(rows: List<DashboardRow>): List<DashboardRow> =
        rows.sortedWith(
            compareByDescending<DashboardRow> { it.isThisDevice }
                .thenByDescending { it.connected }
                .then(DashboardModel.byName),
        )

    /** Si rinomina (o si toglie) solo un PC del proprio account; con un server vecchio (senza proprietario) no. */
    fun isMine(row: DashboardRow, username: String): Boolean =
        username.isNotEmpty() && !row.owner.isNullOrEmpty() && row.owner.equals(username, ignoreCase = true)

    /** Si toglie dalla rete solo un PC del proprio account, spento e diverso da questo telefono. */
    fun canRemove(row: DashboardRow, myAddress: String, username: String): Boolean =
        isMine(row, username) && !row.connected && !isThisDevice(row, myAddress)

    /** Perché a questo PC non si può inviare un file o un testo (null = si può). */
    fun sendBlockReason(row: DashboardRow, myAddress: String, username: String): String? {
        if (isThisDevice(row, myAddress)) return "È questo telefono: scegli un PC della rete."
        val owner = row.owner
        if (owner.isNullOrEmpty())
            return "È un PC aggiunto a mano sul server: file e testi si scambiano solo con i PC del tuo account."
        if (username.isNotEmpty() && !owner.equals(username, ignoreCase = true))
            return "Questo PC è dell'account «$owner»: i file si scambiano solo fra i dispositivi dello stesso account ($username)."
        return null
    }

    /** Il messaggio per un rinomina non riuscito (codice d'errore del server). */
    fun renameError(code: String, serverMessage: String, newName: String): String = when (code) {
        "name_taken" -> "C'è già un dispositivo che si chiama «$newName» nel tuo account. Se è un PC vecchio che non usi più, toglilo prima dalla rete («Togli dalla rete…»)."
        "invalid_name" -> "Nome non valido: usa da 1 a 64 caratteri tra lettere senza accenti, cifre, spazio e . _ -"
        "not_found" -> "Questo dispositivo non è (più) nel tuo account: aggiorna l'elenco."
        else -> "Il nome non è cambiato: $serverMessage"
    }

    /** Tempo trascorso in parole: «adesso», «45 secondi fa», «3 minuti fa», «2 ore fa», «5 giorni fa». */
    fun ago(age: Duration): String = when {
        age < Duration.ofSeconds(5) -> "adesso"
        age < Duration.ofMinutes(1) -> "${age.seconds} secondi fa"
        age < Duration.ofHours(1) -> plural(age.toMinutes(), "minuto", "minuti") + " fa"
        age < Duration.ofDays(1) -> plural(age.toHours(), "ora", "ore") + " fa"
        else -> plural(age.toDays(), "giorno", "giorni") + " fa"
    }

    /** Durata breve: «40 secondi», «12 minuti», «3 ore e 5 minuti», «2 giorni e 4 ore». */
    fun duration(d: Duration): String {
        val minutes = d.toMinutes()
        val hours = d.toHours()
        val days = d.toDays()
        return when {
            d < Duration.ofMinutes(1) -> plural(maxOf(0, d.seconds), "secondo", "secondi")
            d < Duration.ofHours(1) -> plural(minutes, "minuto", "minuti")
            d < Duration.ofDays(1) -> {
                val m = minutes % 60
                if (m == 0L) plural(hours, "ora", "ore") else "${plural(hours, "ora", "ore")} e ${plural(m, "minuto", "minuti")}"
            }
            else -> {
                val h = hours % 24
                if (h == 0L) plural(days, "giorno", "giorni") else "${plural(days, "giorno", "giorni")} e ${plural(h, "ora", "ore")}"
            }
        }
    }

    private fun plural(n: Long, one: String, many: String): String = if (n == 1L) "1 $one" else "$n $many"
}

/** Un file in arrivo da un altro PC dello stesso account, in attesa di «Accetta» o «Rifiuta». */
data class IncomingFile(val id: String, val from: String, val fileName: String, val size: Long, val createdUtc: java.time.Instant?)

/** Testi italiani dello scambio di file (uguali a quelli di Windows). */
object FileModel {
    private val it = Locale.ITALY

    fun formatSize(bytes: Long): String {
        val one = DecimalFormat("0.#", DecimalFormatSymbols(it))
        val two = DecimalFormat("0.##", DecimalFormatSymbols(it))
        return when {
            bytes < 1024 -> "$bytes byte"
            bytes < 1024L * 1024 -> one.format(bytes / 1024.0) + " KB"
            bytes < 1024L * 1024 * 1024 -> one.format(bytes / 1048576.0) + " MB"
            else -> two.format(bytes / 1073741824.0) + " GB"
        }
    }

    fun sentText(to: String, fileName: String): String = "«$fileName» inviato a $to."

    fun sentManyText(to: String, count: Int): String = "$count file inviati a $to."

    /** Il testo dell'unico avviso di un file ricevuto: dove sta, e che toccando si apre. */
    fun savedText(where: String): String = "Salvato in $where. Tocca per aprirlo."

    /** Un file arrivato e salvato da solo, senza domande (come su Windows e Linux). */
    fun receivedTitle(fileName: String, from: String): String = "Ricevuto «$fileName» da $from"

    fun receivedText(from: String, where: String): String = "File ricevuto da $from: salvato in $where"

    /** Il salvataggio non è riuscito: il file resta sul server e in elenco; «Riprova» e «Rifiuta» ci sono, ma non servono. */
    fun waitingTitle(from: String): String = "File da $from non ancora salvato"

    fun waitingText(fileName: String, why: String): String = "«$fileName»: $why"

    /** Un file fermo nell'elenco: si riprova da solo, a meno che riprovare non serva ([AutoReceive.Attempt.final]). */
    fun waitingCardText(fileName: String, size: Long): String =
        "«$fileName» (${formatSize(size)}): non sono ancora riuscito a salvarlo. Riprovo da solo."

    fun rejectedText(fileName: String): String = "«$fileName» rifiutato."

    fun rejectLaterText(fileName: String): String =
        "«$fileName» rifiutato: il server non risponde, glielo ridico al prossimo giro. Intanto non lo ricevo."

    fun sendError(e: Throwable): String = when {
        e is CleartextBlockedException -> "File non inviato. " + CleartextPolicy.BLOCKED_TEXT
        e is SyncUnreachableException -> "Il server non risponde: il file non è stato inviato."
        e is SignInRequiredException -> "L'accesso all'account non è più valido: rifai l'accesso con «Accedi…»."
        e is SyncServerException && e.status == 401 -> "L'accesso all'account non è più valido: rifai l'accesso con «Accedi…»."
        e is SyncServerException && e.status == 413 -> "Il file è troppo grande per il server: non è stato inviato."
        e is SyncServerException && e.code == "device_unknown" -> DEVICE_UNKNOWN
        e is SyncServerException -> e.message ?: e.code
        e is java.io.FileNotFoundException -> "Il file scelto non esiste più."
        e is java.io.IOException || e is SecurityException -> "Non riesco a leggere il file: " + e.message
        else -> "Invio non riuscito: " + e.message
    }

    /** Il server non conosce più il telefono con il nome salvato (rinominato o tolto da un PC). */
    const val DEVICE_UNKNOWN = "Il server non conosce più questo telefono con il nome salvato (forse è stato rinominato o tolto dalla rete da un PC): aggiorna la plancia o registralo di nuovo."

    fun receiveError(e: Throwable): String = when {
        e is CleartextBlockedException -> "File non scaricato. " + CleartextPolicy.BLOCKED_TEXT
        e is SyncUnreachableException -> "Il server non risponde: il file non è stato scaricato. Riprova più tardi."
        e is SyncServerException && e.code == "not_found" -> "Il file non è più disponibile sul server."
        e is SyncServerException -> e.message ?: e.code
        e is java.io.IOException || e is SecurityException -> "Non riesco a salvare il file: " + e.message
        else -> "Download non riuscito: " + e.message
    }

    /** Nome file sicuro da scrivere: mai percorsi, caratteri riservati o nomi vuoti. */
    fun safeLocalName(name: String?): String {
        var s = (name ?: "").map { c ->
            if (c.isISOControl() || c in "/\\:*?\"<>|") '_' else c
        }.joinToString("").trim()
        if (s.length > 150) {
            // Il taglio non deve spezzare una coppia surrogata (emoji) né lasciare punto o spazio in fondo.
            var cut = 150
            if (Character.isHighSurrogate(s[cut - 1])) cut--
            s = s.substring(0, cut)
        }
        s = s.trim().trimEnd('.', ' ')
        if (s.isEmpty() || s.all { it == '.' || it == '_' }) s = "file"
        return s
    }
}

/**
 * «Invia testo»: un testo breve mandato a un altro PC dello stesso account. Viaggia come un file con un nome che finisce
 * in [SUFFIX]: marshmelloVPN e RdpManager lo mostrano con «Copia negli appunti».
 */
object VpnTextMessage {
    const val SUFFIX = ".mvpn.txt"
    const val FILE_NAME = "messaggio$SUFFIX"
    const val MAX_BYTES = 64 * 1024

    fun isTextMessage(file: IncomingFile): Boolean =
        file.fileName.endsWith(SUFFIX, ignoreCase = true) && file.size in 0..MAX_BYTES

    /** Il testo in UTF-8 senza BOM. @throws IllegalArgumentException se è vuoto o troppo lungo. */
    fun encode(text: String?): ByteArray {
        require(!text.isNullOrBlank()) { "Il testo è vuoto." }
        val bytes = text.toByteArray(Charsets.UTF_8)
        require(bytes.size <= MAX_BYTES) { "Il testo è troppo lungo (al massimo ${MAX_BYTES / 1024} KB): mandalo come file." }
        return bytes
    }

    fun decode(bytes: ByteArray): String = String(bytes, Charsets.UTF_8).trimStart('\uFEFF')

    fun byteCount(text: String): Int = text.toByteArray(Charsets.UTF_8).size

    fun title(from: String): String = "Testo da $from"

    fun sentText(to: String): String = "Testo inviato a $to: lo vedrà con «Copia negli appunti»."

    fun tooLongText(bytes: Int): String = "Troppo lungo (${bytes / 1024} KB, al massimo ${MAX_BYTES / 1024} KB): mandalo come file."
}
