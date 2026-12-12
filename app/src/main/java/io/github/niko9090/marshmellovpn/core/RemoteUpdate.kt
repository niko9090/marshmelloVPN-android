package io.github.niko9090.marshmellovpn.core

/**
 * «Aggiorna marshmelloVPN» da un altro dispositivo dello stesso account (uguale al client Windows dalla 2.6.0). Il
 * comando viaggia come un file del trasferimento file del server con il nome [FILE_NAME]: non porta né programmi né
 * istruzioni, chiede solo di installare l'ultima versione pubblicata su GitHub, verificata con SHA256SUMS.txt come
 * l'aggiornamento normale. Alla fine chi l'ha chiesto riceve un testo con l'esito.
 */
object RemoteUpdate {
    const val FILE_NAME = "aggiorna.mvpn.cmd"
    const val MAX_BYTES = 1024L

    /** L'esito si manda solo se l'aggiornamento è di poco fa. */
    const val REPLY_MAX_AGE_MS = 2L * 60 * 60 * 1000

    fun isCommand(file: IncomingFile): Boolean = file.fileName.equals(FILE_NAME, ignoreCase = true) && file.size in 0..MAX_BYTES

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
