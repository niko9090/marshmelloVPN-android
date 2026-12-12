package io.github.niko9090.marshmellovpn.core

/**
 * «Aggiorna marshmelloVPN» da un altro dispositivo dello stesso account (uguale al client Windows dalla 2.6.0). Il
 * comando viaggia come un file del trasferimento file del server con il nome [FILE_NAME]: non porta né programmi né
 * istruzioni, chiede solo di installare l'ultima versione pubblicata su GitHub, verificata con SHA256SUMS.txt come
 * l'aggiornamento normale. Alla fine chi l'ha chiesto riceve un testo con l'esito.
 */
enum class UpdatePhase(val code: String) {
    CONTROLLO("controllo"), SCARICO("scarico"), VERIFICA("verifica"), INSTALLO("installo"),
    CONFERMA("conferma"), FATTO("fatto"), GIA("gia"), ERRORE("errore"),
}

/** A che punto è l'aggiornamento di un altro dispositivo. */
data class RemoteUpdateStatus(val phase: UpdatePhase, val percent: Int, val version: String, val text: String = "")

/** Una riga della barra: [overall] da 0 a 100 (0 = aspetto la prima risposta). */
data class RemoteUpdateEntry(val name: String, val overall: Int, val line: String, val final: Boolean, val failed: Boolean)

object RemoteUpdate {
    const val FILE_NAME = "aggiorna.mvpn.cmd"
    const val MAX_BYTES = 1024L

    /** L'esito si manda solo se l'aggiornamento è di poco fa. */
    const val REPLY_MAX_AGE_MS = 2L * 60 * 60 * 1000

    fun isCommand(file: IncomingFile): Boolean = file.fileName.equals(FILE_NAME, ignoreCase = true) && file.size in 0..MAX_BYTES

    // ── avanzamento (come Windows 2.6.1): «fase|percento|versione|testo», mandato a chi ha chiesto l'aggiornamento ──

    const val STATUS_FILE_NAME = "aggiorna-stato.mvpn"

    fun isStatus(file: IncomingFile): Boolean = file.fileName.equals(STATUS_FILE_NAME, ignoreCase = true) && file.size in 0..MAX_BYTES

    fun isControl(file: IncomingFile): Boolean = isCommand(file) || isStatus(file)

    fun statusBody(phase: UpdatePhase, percent: Int, version: String, text: String = ""): ByteArray =
        listOf(phase.code, percent.coerceIn(0, 100).toString(), version, text.replace('\r', ' ').replace('\n', ' '))
            .joinToString("|").toByteArray(Charsets.UTF_8)

    fun parseStatus(body: String?): RemoteUpdateStatus? {
        if (body.isNullOrBlank()) return null
        val p = body.trim().split('|', limit = 4)
        if (p.size < 3) return null
        val phase = UpdatePhase.entries.firstOrNull { it.code == p[0].trim() } ?: return null
        val pct = p[1].trim().toIntOrNull() ?: return null
        return RemoteUpdateStatus(phase, pct.coerceIn(0, 100), p[2], if (p.size > 3) p[3] else "")
    }

    fun statusLine(s: RemoteUpdateStatus): String = when (s.phase) {
        UpdatePhase.CONTROLLO -> "Controllo l'ultima versione…"
        UpdatePhase.SCARICO -> "Scarico la ${s.version}… ${s.percent}%"
        UpdatePhase.VERIFICA -> "Verifico l'impronta della ${s.version}…"
        UpdatePhase.INSTALLO -> "Installo la ${s.version} (la VPN si ferma qualche secondo)…"
        UpdatePhase.CONFERMA -> "La ${s.version} è pronta: Android chiede un tocco sul telefono."
        UpdatePhase.FATTO -> "Fatto: gira la ${s.version}."
        UpdatePhase.GIA -> "Già aggiornata: gira la ${s.version}."
        UpdatePhase.ERRORE -> "Non riuscito" + if (s.text.isNotEmpty()) ": ${s.text}" else "."
    }

    fun overall(s: RemoteUpdateStatus): Int = when (s.phase) {
        UpdatePhase.CONTROLLO -> 2
        UpdatePhase.SCARICO -> 5 + s.percent * 80 / 100
        UpdatePhase.VERIFICA -> 88
        UpdatePhase.INSTALLO -> 93
        UpdatePhase.CONFERMA -> 95
        else -> 100
    }

    fun isFinal(p: UpdatePhase): Boolean = p == UpdatePhase.FATTO || p == UpdatePhase.GIA || p == UpdatePhase.ERRORE || p == UpdatePhase.CONFERMA

    fun worthSending(last: RemoteUpdateStatus?, now: RemoteUpdateStatus): Boolean =
        last == null || last.phase != now.phase || last.version != now.version || now.percent / 10 != last.percent / 10

    const val REQUESTED_LINE = "Richiesta inviata: aspetto che risponda (se è spento, alla prossima accensione)…"

    fun body(from: String): ByteArray = "aggiorna marshmelloVPN all'ultima versione ($from)\n".toByteArray(Charsets.UTF_8)

    const val MENU = "Aggiorna marshmelloVPN"
    const val MENU_ALL = "Aggiorna marshmelloVPN su tutti i dispositivi…"
    const val HINT = "Installa l'ultima versione senza conferme là (la sua VPN si ferma qualche secondo). Ti risponde con un messaggio."

    fun askAllText(count: Int): String =
        "Chiedo a $count dispositivi del tuo account di installare l'ultima versione di marshmelloVPN. Su ogni PC la VPN si ferma per qualche secondo; chi è spento lo farà alla prossima accensione."

    fun sentText(to: String): String = "Richiesta di aggiornamento inviata a $to: quando ha finito ti risponde con un messaggio."

    fun sentAllText(count: Int): String =
        if (count == 1) "Richiesta di aggiornamento inviata a 1 dispositivo: ti risponde con un messaggio."
        else "Richiesta di aggiornamento inviata a $count dispositivi: ognuno ti risponde con un messaggio."

    fun upToDateReply(me: String, current: String): String = "$me: marshmelloVPN è già aggiornata ($current)."

    fun updatedReply(me: String, current: String): String = "$me: marshmelloVPN aggiornata alla $current."

    fun failedReply(me: String, why: String): String = "$me: aggiornamento di marshmelloVPN non riuscito. $why"

    fun confirmReply(me: String, version: String): String =
        "$me: marshmelloVPN $version è scaricata ma Android chiede una conferma sul telefono (notifica «Aggiornamento pronto»)."

    const val PERMISSION_WHY = "Android non permette a marshmelloVPN di installare app: va consentito una volta dal telefono."
    const val CHECK_WHY = "GitHub non risponde: riprova più tardi."
}
