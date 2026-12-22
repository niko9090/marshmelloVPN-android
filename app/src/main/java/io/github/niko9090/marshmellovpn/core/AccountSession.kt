package io.github.niko9090.marshmellovpn.core

/** L'account salvato sul telefono, come lo vede la sessione (la password e il token sono cifrati altrove). */
interface AccountVault {
    /** L'indirizzo principale del server (quello pubblico «https://» quando c'è). */
    val serverUrl: String

    /** L'indirizzo «http://» del server dentro il tunnel: solo ripiego, con la VPN accesa, se il principale non risponde. */
    val serverUrlInside: String get() = ""

    /**
     * L'indirizzo interno da usare davvero per il ripiego: [serverUrlInside] o, se manca (accesso senza file), quello di
     * base dentro il tunnel ([PcList.insideFallback]).
     */
    val insideFallback: String get() = serverUrlInside
    val username: String

    /** La password in chiaro (null se manca o non si decifra più). */
    fun password(): String?

    /** Il token salvato (null se non c'è). */
    fun token(): String?

    fun saveToken(token: String?)
}

/**
 * Le chiamate al server con il token dell'account: si usa quello salvato e, su `401 unauthorized`, si rifà l'accesso con
 * la password salvata e si riprova UNA volta. Se il server rifiuta la password (`invalid_credentials`) ci si ferma:
 * [SignInRequiredException], e [onSignInRequired] avvisa chi deve chiedere di nuovo l'accesso. Un solo nuovo accesso
 * anche con più chiamate insieme. Bloccante: si usa fuori dal thread principale.
 */
class AccountSession(
    private val vault: AccountVault,
    private val deviceLabel: () -> String,
    private val iterations: Int = SyncCrypto.ITERATIONS,
    private val clientFactory: (String) -> SyncClient = { SyncClient(it) },
    /** Il server non accetta più la password salvata: riceve il motivo in italiano. */
    private val onSignInRequired: (String) -> Unit = {},
) {
    private val lock = Any()
    private var cachedClient: SyncClient? = null
    private var cachedInside: SyncClient? = null
    @Volatile private var insideWorkedAt = 0L
    private var cachedAuth: Pair<String, String>? = null // (utente+password) → segreto di accesso
    /** Quanti nuovi accessi sono finiti, riusciti o no (vedi [renew]). */
    @Volatile private var renewals = 0L
    /**
     * L'errore dell'ultimo nuovo accesso, se non è riuscito, e da dove si chiedeva ([renew] `via`: null per il server
     * principale). Null se è riuscito.
     */
    private var renewFailure: Pair<Exception, String?>? = null

    fun client(): SyncClient = synchronized(lock) {
        val url = ServerUrl.normalize(vault.serverUrl)
        cachedClient?.takeIf { it.baseUrl == url } ?: clientFactory(url).also { cachedClient = it }
    }

    /**
     * Il client dell'indirizzo interno ([AccountVault.insideFallback]: quello salvato o, senza file, quello di base nel
     * tunnel): solo se c'è, è diverso dal principale e adesso una richiesta può partire (per un «http://»: tunnel acceso e
     * indirizzo dentro le sue reti, vedi [CleartextPolicy]).
     */
    fun insideClient(): SyncClient? = synchronized(lock) {
        val url = vault.insideFallback.takeIf { it.isNotBlank() }?.let { runCatching { ServerUrl.normalize(it) }.getOrNull() }
            ?: return null
        if (url == runCatching { ServerUrl.normalize(vault.serverUrl) }.getOrNull()) return null
        if (!SyncClient.insideUsable(url)) return null
        cachedInside?.takeIf { it.baseUrl == url } ?: clientFactory(url).also { cachedInside = it }
    }

    /**
     * Esegue [call] con il token; su 401 un nuovo accesso e un secondo tentativo. Se il server principale non risponde
     * (per esempio da casa, senza «hairpin NAT») e la VPN è accesa, la stessa chiamata passa dall'indirizzo interno.
     */
    fun <T> call(call: (client: SyncClient, token: String) -> T): T {
        // Se da poco il principale non rispondeva e l'interno sì, si parte dall'interno (niente attese a ogni chiamata).
        val preferred = insideClient()
        if (preferred != null && System.currentTimeMillis() - insideWorkedAt < PREFER_INSIDE_MS) {
            try {
                return callWith(preferred, call)
            } catch (e: SyncUnreachableException) {
                if (!e.nothingSent()) throw e
                insideWorkedAt = 0L
            }
        }
        return try {
            callWith(client(), call)
        } catch (e: SyncUnreachableException) {
            // Solo se la richiesta non è partita: un invio a metà non si ripete altrove (il file arriverebbe due volte).
            if (!e.nothingSent()) throw e
            val inside = insideClient() ?: throw e
            callWith(inside, call).also { insideWorkedAt = System.currentTimeMillis() }
        }
    }

    /**
     * Come [call], ma sempre e solo con [client], anche per il nuovo accesso su 401 (un solo secondo tentativo), e senza
     * ripiego sull'indirizzo interno. Per la riconferma, che passa dalla rete vera, fuori dal tunnel ([Reconfirm]).
     */
    fun <T> callVia(client: SyncClient, call: (client: SyncClient, token: String) -> T): T = callWith(client, call)

    private fun <T> callWith(client: SyncClient, call: (client: SyncClient, token: String) -> T): T {
        val token = vault.token() ?: renew(null, client)
        return try {
            call(client, token)
        } catch (e: SyncServerException) {
            if (e.status != 401) throw e
            val fresh = renew(token, client)
            call(client, fresh)
        }
    }

    /**
     * Nuovo accesso, uno solo anche con più chiamate insieme (per esempio i pezzi di un file in parallelo, che trovano
     * la sessione scaduta nello stesso momento): chi aspettava in fila usa il token appena preso. Se quell'accesso non è
     * riuscito, chi aspettava riceve lo stesso errore, senza un altro tentativo: con la password rifiutata il server conta
     * ogni accesso sbagliato, e 5 in 15 minuti bloccano il telefono anche quando poi si accede con quella giusta.
     */
    fun renew(expired: String?, via: SyncClient? = null): String {
        // Letto prima di mettersi in fila: se mentre si aspetta finisce un accesso, il suo esito vale anche qui.
        val seen = renewals
        return synchronized(lock) {
            vault.token()?.let { if (it != expired) return it }
            val from = via?.baseUrl
            renewFailure?.let { (error, url) -> if (renewals != seen && url == from) throw error }
            try {
                login(via).also { renewFailure = null }
            } catch (e: Exception) {
                renewFailure = e to from
                throw e
            } finally {
                renewals++
            }
        }
    }

    /** L'accesso vero e proprio, con la password salvata. Si chiama solo da [renew], con [lock] preso. */
    private fun login(via: SyncClient?): String {
        val password = vault.password()
        if (password.isNullOrEmpty() || vault.username.isEmpty()) {
            val why = "La password dell'account salvata sul telefono non si legge più: rifai l'accesso."
            onSignInRequired(why)
            throw SignInRequiredException(why)
        }
        val client = via ?: client()
        // Il nuovo accesso manda il segreto di accesso: con un «http://» solo dentro il tunnel. Fuori non parte niente e
        // non si chiede neanche la password (partirebbe in chiaro anche quella).
        if (client.route() != CleartextRoute.Tunnel) throw CleartextBlockedException(client.baseUrl)
        val token = try {
            client.login(vault.username, authSecret(vault.username, password), deviceLabel())
        } catch (e: SyncServerException) {
            // Password sbagliata o cambiata (anche dal web): niente altri tentativi automatici, si chiede all'utente.
            val why = when (e.code) {
                "invalid_credentials" -> "Il server non accetta più la password salvata: rifai l'accesso."
                "password_changed" -> PASSWORD_CHANGED
                else -> null
            }
            if (why != null) {
                vault.saveToken(null)
                onSignInRequired(why)
                throw SignInRequiredException(why)
            }
            throw e
        }
        vault.saveToken(token)
        return token
    }

    /** Il segreto di accesso, ricordato in memoria per non rifare il calcolo a ogni nuovo accesso. */
    fun authSecret(username: String, password: String): String = synchronized(lock) {
        val id = SyncCrypto.normalizeUser(username) + "\u0000" + password
        cachedAuth?.takeIf { it.first == id }?.second
            ?: SyncCrypto.authSecret(username, password, iterations).also { cachedAuth = id to it }
    }

    companion object {
        /** Per quanto si continua a usare l'indirizzo interno dopo che il principale non ha risposto. */
        const val PREFER_INSIDE_MS = 5 * 60_000L
        const val PASSWORD_CHANGED = "La password dell'account è cambiata: accedi con quella nuova."
    }

    /** Dimentica il segreto in memoria (cambio account, uscita). */
    fun forget() = synchronized(lock) {
        cachedAuth = null
        renewFailure = null
        cachedClient = null
        cachedInside = null
        insideWorkedAt = 0L
    }
}
