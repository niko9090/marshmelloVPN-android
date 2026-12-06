package io.github.niko9090.marshmellovpn.core

/** L'account salvato sul telefono, come lo vede la sessione (la password e il token sono cifrati altrove). */
interface AccountVault {
    val serverUrl: String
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
    private var cachedAuth: Pair<String, String>? = null // (utente+password) → segreto di accesso

    fun client(): SyncClient = synchronized(lock) {
        val url = ServerUrl.normalize(vault.serverUrl)
        cachedClient?.takeIf { it.baseUrl == url } ?: clientFactory(url).also { cachedClient = it }
    }

    /** Esegue [call] con il token; su 401 un nuovo accesso e un secondo tentativo. */
    fun <T> call(call: (client: SyncClient, token: String) -> T): T {
        val client = client()
        val token = vault.token() ?: renew(null)
        return try {
            call(client, token)
        } catch (e: SyncServerException) {
            if (e.status != 401) throw e
            val fresh = renew(token)
            call(client, fresh)
        }
    }

    /** Nuovo accesso (uno solo anche con più chiamate insieme: chi arriva dopo usa il token appena preso). */
    fun renew(expired: String?): String = synchronized(lock) {
        vault.token()?.let { if (it != expired) return it }
        val password = vault.password()
        if (password.isNullOrEmpty() || vault.username.isEmpty()) {
            val why = "La password dell'account salvata sul telefono non si legge più: rifai l'accesso."
            onSignInRequired(why)
            throw SignInRequiredException(why)
        }
        val token = try {
            client().login(vault.username, authSecret(vault.username, password), deviceLabel())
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
        token
    }

    /** Il segreto di accesso, ricordato in memoria per non rifare il calcolo a ogni nuovo accesso. */
    fun authSecret(username: String, password: String): String = synchronized(lock) {
        val id = SyncCrypto.normalizeUser(username) + "\u0000" + password
        cachedAuth?.takeIf { it.first == id }?.second
            ?: SyncCrypto.authSecret(username, password, iterations).also { cachedAuth = id to it }
    }

    companion object {
        const val PASSWORD_CHANGED = "La password dell'account è cambiata: accedi con quella nuova."
    }

    /** Dimentica il segreto in memoria (cambio account, uscita). */
    fun forget() = synchronized(lock) {
        cachedAuth = null
        cachedClient = null
    }
}
