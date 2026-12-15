package io.github.niko9090.marshmellovpn.core

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Il registro dell'app che l'utente può condividere («Condividi registro» nel menu): le righe sul collegamento (tunnel,
 * relay, riconferma del profilo), con data e ora. Senza adb l'utente non sa leggere il logcat, e senza queste righe non
 * si capisce perché il telefono non si collega (per esempio al lavoro).
 *
 * Tiene le ultime [maxLines] righe anche dopo un riavvio dell'app, in [file] (cartella privata; null: solo in memoria).
 * Mai segreti: ogni riga passa da [clean], che toglie chiavi e token se uno ci finisse per errore. Si può usare da più
 * thread; ogni riga si scrive subito (poche decine di byte).
 */
class LogBook(
    private val file: File?,
    private val maxLines: Int = MAX_LINES,
    private val clock: () -> Long = System::currentTimeMillis,
    zone: ZoneId = ZoneId.systemDefault(),
) {
    private val lock = Any()
    private val format = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(zone)

    /** Le righe in memoria (lette dal file alla prima richiesta) e quante ce ne sono nel file. Col lucchetto. */
    private var lines: ArrayDeque<String>? = null
    private var inFile = 0

    /** Una riga nuova, con data e ora; su una riga sola e senza segreti. */
    fun add(text: String) {
        val line = format.format(Instant.ofEpochMilli(clock())) + " " + clean(text).replace('\r', ' ').replace('\n', ' ')
        synchronized(lock) {
            val all = loaded()
            all.addLast(line)
            while (all.size > maxLines) all.removeFirst()
            save(line, all)
        }
    }

    /** Le righe tenute, dalla più vecchia. */
    fun lines(): List<String> = synchronized(lock) { loaded().toList() }

    /**
     * Il testo da condividere: il titolo, [header] (versione, telefono, stato di adesso), le righe dell'app e infine
     * [system], le righe di WireGuard dal registro di Android. Tutto passa da [clean].
     */
    fun report(header: List<String>, system: List<String>): String = buildString {
        append(TITLE).append('\n')
        header.forEach { append(clean(it)).append('\n') }
        append('\n').append(APP_SECTION).append('\n')
        // Non lines() da solo: dentro buildString sarebbe quella del testo che si sta scrivendo.
        val mine = this@LogBook.lines()
        if (mine.isEmpty()) append(EMPTY).append('\n') else mine.forEach { append(it).append('\n') }
        append('\n').append(SYSTEM_SECTION).append('\n')
        if (system.isEmpty()) append(EMPTY).append('\n') else system.forEach { append(clean(it)).append('\n') }
    }

    private fun loaded(): ArrayDeque<String> {
        lines?.let { return it }
        val all = ArrayDeque<String>()
        val read = file?.let { f -> runCatching { if (f.isFile) f.readLines(Charsets.UTF_8) else emptyList() }.getOrDefault(emptyList()) }.orEmpty()
        read.takeLast(maxLines).forEach { all.addLast(it) }
        inFile = read.size
        lines = all
        return all
    }

    /** Aggiunge [line] al file; quando il file ha il doppio delle righe tenute lo riscrive con quelle sole. */
    private fun save(line: String, all: ArrayDeque<String>) {
        val f = file ?: return
        runCatching {
            if (inFile + 1 > maxLines * 2) {
                f.writeText(all.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
                inFile = all.size
            } else {
                f.appendText(line + "\n", Charsets.UTF_8)
                inFile++
            }
        }
    }

    companion object {
        const val MAX_LINES = 1_000
        const val TITLE = "Registro di marshmelloVPN"
        const val APP_SECTION = "== Righe dell'app =="
        const val SYSTEM_SECTION = "== WireGuard (registro di Android) =="
        private const val EMPTY = "(nessuna riga)"
        private const val HIDDEN = "[nascosto]"

        /**
         * Chiavi WireGuard (44 caratteri base64), token e ogni altra sequenza lunga di caratteri base64 o base64url
         * (32 o più) diventano [HIDDEN]. Indirizzi, URL e testi restano come sono.
         */
        private val SECRET = Regex("[A-Za-z0-9+/_\\-]{32,}={0,2}")

        fun clean(text: String): String = SECRET.replace(text, HIDDEN)
    }
}
