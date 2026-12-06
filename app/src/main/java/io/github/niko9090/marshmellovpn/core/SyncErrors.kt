package io.github.niko9090.marshmellovpn.core

/** Il server ha risposto con un errore del contratto: decide sempre [code], mai il testo. */
class SyncServerException(
    val status: Int,
    val code: String,
    message: String,
    val retryAfterSeconds: Int? = null,
) : Exception(message)

/**
 * Il server non risponde (rete assente, indirizzo sbagliato, tempo scaduto), oppure il proxy davanti al server risponde
 * ma il servizio dietro è spento (502/504: [serverDown]).
 */
open class SyncUnreachableException(
    message: String,
    cause: Throwable? = null,
    val serverDown: Boolean = false,
) : Exception(message, cause) {
    /**
     * La richiesta non è arrivata al server (fermata prima, nome sconosciuto, connessione rifiutata o mai aperta): si
     * può riprovare da un altro indirizzo senza rischiare di fare due volte la stessa cosa.
     */
    fun nothingSent(): Boolean {
        val c = cause
        return this is CleartextBlockedException || c is java.net.UnknownHostException || c is java.net.ConnectException ||
            c is java.net.NoRouteToHostException || (c is java.net.SocketTimeoutException && c.message?.contains("connect", ignoreCase = true) == true)
    }
}

/** Serve di nuovo l'accesso: la password salvata non è più accettata (`invalid_credentials`) o non c'è. */
class SignInRequiredException(message: String) : Exception(message)

/** Messaggi comuni per gli errori del server. */
object SyncErrorText {
    const val SERVER_DOWN = "Il server di sincronizzazione è spento o si sta riavviando"
    const val UNREACHABLE = "Il server di sincronizzazione non è raggiungibile."
    const val NO_ANSWER = "Il server di sincronizzazione non risponde."
    const val INVALID_RESPONSE = "Risposta del server non valida."

    /** Spiegazione breve per una riga di stato («Accesso non riuscito: …»). */
    fun explain(e: Throwable): String = when {
        e is CleartextBlockedException -> CleartextPolicy.BLOCKED_TEXT.replaceFirstChar { it.lowercase() }
        e is SyncUnreachableException && e.serverDown -> "il server è spento o si sta riavviando, riprova fra qualche minuto."
        e is SyncUnreachableException -> "il server non risponde (controlla la connessione a Internet)."
        e is SyncServerException && e.code == "invalid_credentials" -> "utente o password sbagliati."
        e is SyncServerException && e.code == "password_changed" -> "la password dell'account è cambiata: accedi con quella nuova."
        e is SyncServerException && e.code == "invalid_registration_code" ->
            "il codice di registrazione non è accettato dal server: controlla di averlo scritto bene."
        e is SyncServerException && e.code == "account_exists" ->
            "esiste già un account con questo nome: se è tuo, usa «Accedi»."
        e is SyncServerException && e.code == "registration_disabled" ->
            "la registrazione dall'app non è attiva su questo server: chiedi un account a chi lo gestisce."
        e is SyncServerException && e.code == "too_many_attempts" ->
            "troppi tentativi sbagliati: riprova " + (e.retryAfterSeconds?.let { "fra $it secondi." } ?: "più tardi.")
        e is SyncServerException && e.code == "vpn_disabled" -> "la VPN automatica non è attiva su questo server."
        e is SyncServerException && e.code == "too_many_devices" -> e.message ?: "hai già troppi dispositivi nella VPN."
        e is SignInRequiredException -> e.message ?: "serve di nuovo l'accesso all'account."
        else -> e.message ?: e.toString()
    }
}
