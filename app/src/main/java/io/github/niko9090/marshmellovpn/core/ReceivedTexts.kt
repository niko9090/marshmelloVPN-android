package io.github.niko9090.marshmellovpn.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * «Messaggi ricevuti»: i testi arrivati dagli altri dispositivi stanno in una chat, uno sotto l'altro, e ci restano
 * finché non li si toglie (come su Windows): gli ultimi [MAX], al massimo per [MAX_AGE_DAYS] giorni.
 */
object ReceivedTexts {
    const val MAX = 50
    const val MAX_AGE_DAYS = 30L

    const val TITLE = "Messaggi ricevuti"
    const val MENU = "Messaggi ricevuti…"
    const val EMPTY_TEXT = "Ancora nessun messaggio. I testi che ti mandano i PC compaiono qui e ci restano finché non li togli."
    const val HINT = "Tieni premuto su un testo per sceglierne solo una parte."
    const val COPIED_TEXT = "Testo copiato negli appunti."
    const val CLEAR_TITLE = "Svuota i messaggi"
    const val CLEAR_TEXT = "Tolgo da questo telefono tutti i messaggi ricevuti?"

    private val time = DateTimeFormatter.ofPattern("HH:mm", Locale.ITALY)
    private val dayAndTime = DateTimeFormatter.ofPattern("d/M HH:mm", Locale.ITALY)

    /** Toglie i messaggi più vecchi di [MAX_AGE_DAYS] giorni e tiene gli ultimi [MAX]: l'ordine resta quello di arrivo. */
    fun <T> trim(list: List<T>, nowMs: Long, receivedMs: (T) -> Long): List<T> {
        val oldest = nowMs - MAX_AGE_DAYS * 24 * 60 * 60 * 1000
        return list.filter { receivedMs(it) >= oldest }.takeLast(MAX)
    }

    /** «S25 di nik · 21:35» per i messaggi di oggi, «S25 di nik · 11/12 21:35» per quelli degli altri giorni. */
    fun header(from: String, receivedMs: Long, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val at = Instant.ofEpochMilli(receivedMs).atZone(zone)
        val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
        return from + " · " + (if (at.toLocalDate() == today) time else dayAndTime).format(at)
    }

    fun count(n: Int): String = if (n == 1) "1 messaggio" else "$n messaggi"

    /** Quanti messaggi sono arrivati dopo l'ultima volta che la chat è stata aperta. */
    fun newCount(n: Int): String = if (n == 1) "1 messaggio nuovo" else "$n messaggi nuovi"

    /** Con la tastiera aperta la chat non si apre da sola (si sta scrivendo altro): lo dice una riga in basso. */
    fun arrivedText(from: String): String = "Testo da $from: lo trovi in «$TITLE»."
}
