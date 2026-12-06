package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.net.Proxy
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

/**
 * La prova della rete di casa (R1): `GET /health` con il nome e la porta **pubblici** del server, ma risolti all'IP
 * dell'endpoint di casa. Il certificato si controlla normalmente con il nome pubblico: solo il nostro server, lì, può
 * rispondere 200 con `"status":"ok"` e un certificato valido. In un'altra casa con la stessa 192.168.1.x non risponde
 * nessuno, la porta è chiusa o il certificato non è per il nostro nome.
 *
 * La richiesta deve uscire dal Wi-Fi o dal cavo ([check] riceve la `socketFactory` di quella rete), mai dal tunnel: con
 * l'uscita da casa accesa l'IP di casa passerebbe dal server e la prova direbbe «casa» dappertutto.
 */
object HomeProbe {
    const val CONNECT_TIMEOUT_MS = 1_500L
    const val CALL_TIMEOUT_MS = 3_000L

    /** Per le prove: certificati di un'autorità di prova. Nell'app restano quelli di sistema. */
    class Tls(val socketFactory: SSLSocketFactory, val trustManager: X509TrustManager)

    /**
     * L'indirizzo della prova: `https://nome:porta/health` dall'indirizzo del server; null se non è «https://» o se il
     * server è scritto come IP. Con un IP OkHttp non chiede il `Dns` (la prova andrebbe all'IP pubblico) e il certificato
     * non dimostra niente: si usa l'endpoint pubblico, con la rete di sicurezza dei 20 secondi.
     */
    fun healthUrl(serverUrl: String): HttpUrl? {
        val base = runCatching { ServerUrl.normalize(serverUrl) }.getOrNull()?.toHttpUrlOrNull() ?: return null
        if (base.scheme != "https" || isIpLiteral(base.host)) return null
        return base.resolve("health")
    }

    /** Un indirizzo IPv4 o IPv6 scritto come numero (HttpUrl toglie le parentesi quadre agli IPv6). */
    fun isIpLiteral(host: String): Boolean = IpText.isIpv4(host) || host.contains(':')

    /** Risposta del nostro server: 200 e `"status":"ok"`. */
    fun isHealthy(code: Int, body: String): Boolean {
        if (code != 200) return false
        val obj = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return false
        return (obj["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content == "ok"
    }

    /**
     * Prova [url] verso [lanIp] (solo IPv4, niente DNS) con [socketFactory]: vero solo se risponde il nostro server.
     * Non lancia mai: un errore qualsiasi vuol dire «non è casa».
     */
    fun check(url: HttpUrl, lanIp: String, socketFactory: SocketFactory = SocketFactory.getDefault(), tls: Tls? = null): Boolean {
        if (isIpLiteral(url.host)) return false
        val ip = IpText.parseIpv4(lanIp) ?: return false
        val address = InetAddress.getByAddress(url.host, ByteArray(4) { ip[it].toByte() })
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (hostname.equals(url.host, ignoreCase = true)) listOf(address) else throw UnknownHostException(hostname)
        }
        val builder = OkHttpClient.Builder()
            .dns(dns)
            .socketFactory(socketFactory)
            .proxy(Proxy.NO_PROXY)
            .connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))
            .connectTimeout(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .readTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .callTimeout(CALL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
        if (tls != null) builder.sslSocketFactory(tls.socketFactory, tls.trustManager)
        val client = builder.build()
        return try {
            val request = Request.Builder().url(url).header("User-Agent", SyncClient.userAgent).build()
            client.newCall(request).execute().use { response ->
                isHealthy(response.code, response.peekBody(MAX_BODY).string())
            }
        } catch (_: Exception) {
            false
        } finally {
            client.connectionPool.evictAll()
        }
    }

    private const val MAX_BODY = 4_096L
}
