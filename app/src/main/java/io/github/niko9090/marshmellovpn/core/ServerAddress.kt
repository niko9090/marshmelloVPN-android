package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Da dove viene l'indirizzo del server: le parole sono quelle del registro. */
enum class AddressSource(val text: String) {
    /** Il DNS di una rete vera del telefono (Wi-Fi, cavo o dati mobili), mai quello del tunnel. */
    Network("rete"),

    /** Cloudflare e Google via HTTPS, quando il DNS della rete non risponde o filtra il nome. */
    DoH("DNS-over-HTTPS"),

    /** L'ultimo IP trovato per quel nome, salvato: quando non risponde nessuno. */
    Saved("IP salvato"),
}

/** L'IPv4 trovato per un nome e la sua fonte. */
data class FoundAddress(val ip: String, val source: AddressSource)

/** L'ultimo IPv4 buono per ogni nome (in minuscolo), salvato fra un avvio e l'altro. */
interface AddressMemory {
    fun get(host: String): String?
    fun put(host: String, ip: String)
}

/**
 * L'indirizzo del server della VPN, con la stessa regola di Windows e di RdpManager. Il nome non si dà mai alla libreria
 * WireGuard, che lo cercherebbe col DNS del processo: si cerca qui e le si dà l'IP.
 * 1. Il DNS delle reti vere del telefono ([network]: Wi-Fi, cavo o dati mobili, mai il tunnel).
 * 2. Se non risponde (o filtra il nome, come certe reti aziendali), il DNS-over-HTTPS ([doh], [Doh]).
 * 3. Se non risponde nemmeno quello, l'ultimo IP buono salvato per quel nome ([memory]), aggiornato a ogni risposta.
 * 4. Se non c'è niente, null: chi chiama non spegne la VPN, ma resta in attesa e riprova ([RETRY_MS]).
 * Solo IPv4, come il resto della VPN. Bloccante: mai sul thread principale.
 */
class ServerAddress(
    /** Gli indirizzi di [host] dalle reti vere (vuoto se nessuna risponde). */
    private val network: (String) -> List<String>,
    /** Gli IPv4 di [host] dal DNS-over-HTTPS (vuoto se non risponde). */
    private val doh: (String) -> List<String>,
    private val memory: AddressMemory,
) {
    /** L'IPv4 di [host] con la sua fonte, o null se non lo sa nessuno. Con [useNetwork] falso si salta il passo 1. */
    fun find(host: String, useNetwork: Boolean = true): FoundAddress? {
        val name = host.trim().lowercase()
        if (IpText.isIpv4(name)) return FoundAddress(name, AddressSource.Network)
        if (useNetwork) firstIpv4(network, name)?.let { return remember(name, it, AddressSource.Network) }
        firstIpv4(doh, name)?.let { return remember(name, it, AddressSource.DoH) }
        return runCatching { memory.get(name) }.getOrNull()?.takeIf { IpText.isIpv4(it) }?.let { FoundAddress(it, AddressSource.Saved) }
    }

    private fun remember(name: String, ip: String, source: AddressSource): FoundAddress {
        runCatching { memory.put(name, ip) }
        return FoundAddress(ip, source)
    }

    private fun firstIpv4(lookup: (String) -> List<String>, name: String): String? =
        runCatching { lookup(name) }.getOrNull().orEmpty().firstOrNull { IpText.isIpv4(it) }

    companion object {
        /** Senza indirizzo si riprova ogni 30 secondi (e a ogni cambio di rete). */
        const val RETRY_MS = 30_000L

        /** Quanto si aspetta il DNS delle reti vere prima di passare al DNS-over-HTTPS. */
        const val NETWORK_TIMEOUT_MS = 5_000L

        /** Il nome da cercare nell'endpoint «nome:porta»; null se è già un IP (o non è valido). */
        fun nameIn(endpoint: String?): String? =
            WireGuardConfig.parseEndpoint(endpoint)?.host?.takeUnless { IpText.isIp(it) }

        /** L'endpoint «nome:porta» con l'IP al posto del nome. */
        fun withIp(endpoint: String, ip: String): String {
            val ep = WireGuardConfig.parseEndpoint(endpoint) ?: return endpoint
            return "$ip:${ep.port}"
        }

        /**
         * Il profilo da dare alla libreria per l'endpoint di [plan]: con l'IP [found] al posto del nome; senza endpoint
         * se il nome non si trova ([found] null), così il tunnel resta su in attesa e non manda niente finché l'indirizzo
         * non arriva. Un endpoint che è già un IP (o il ponte del relay) resta com'è.
         */
        fun ready(plan: WireGuardConfig, found: FoundAddress?): WireGuardConfig = when {
            nameIn(plan.endpoint) == null -> plan
            found != null -> plan.copy(endpoint = withIp(plan.endpoint, found.ip))
            else -> plan.copy(endpoint = "")
        }

        /** Senza indirizzo da [triedAt]: si riprova a [now]? Ogni [RETRY_MS]. */
        fun retryDue(triedAt: Long, now: Long): Boolean = now - triedAt >= RETRY_MS

        /**
         * Il primo risultato non vuoto fra [tasks], fatte partire tutte insieme, entro [timeoutMs]; vuoto se nessuna
         * risponde in tempo. Un errore vale come risposta vuota. Le ricerche lente non si aspettano: finiscono da sole.
         */
        fun <T> firstOf(tasks: List<() -> List<T>>, timeoutMs: Long): List<T> {
            if (tasks.isEmpty()) return emptyList()
            val results = LinkedBlockingQueue<List<T>>()
            for (task in tasks) {
                Thread {
                    results.put(runCatching { task() }.getOrNull().orEmpty())
                }.apply { isDaemon = true }.start()
            }
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            repeat(tasks.size) {
                val left = deadline - System.nanoTime()
                if (left <= 0) return emptyList()
                val got = results.poll(left, TimeUnit.NANOSECONDS) ?: return emptyList()
                if (got.isNotEmpty()) return got
            }
            return emptyList()
        }
    }
}

/**
 * Il DNS-over-HTTPS: Cloudflare e Google insieme, al massimo [TIMEOUT_MS], solo i record A. Gli indirizzi sono IP (nel
 * loro certificato c'è l'IP), quindi per arrivarci non serve il DNS, e il certificato si controlla come sempre.
 */
object Doh {
    const val TIMEOUT_MS = 3_000L
    const val ACCEPT = "application/dns-json"

    /** I due indirizzi da chiedere per [host]. */
    fun urls(host: String): List<String> {
        val name = URLEncoder.encode(host.trim().lowercase(), "UTF-8")
        return listOf(
            "https://1.1.1.1/dns-query?name=$name&type=A",
            "https://8.8.8.8/resolve?name=$name&type=A",
        )
    }

    private val json = Json { ignoreUnknownKeys = true }

    /** Gli IPv4 della risposta JSON (record di tipo 1); vuoto se la risposta non è buona (Status diverso da 0). */
    fun ipv4(text: String): List<String> = runCatching {
        val root = json.parseToJsonElement(text) as? JsonObject ?: return emptyList()
        if (root["Status"]?.jsonPrimitive?.intOrNull != 0) return emptyList()
        val answers = root["Answer"] as? JsonArray ?: return emptyList()
        answers.mapNotNull { a ->
            val o = a as? JsonObject ?: return@mapNotNull null
            if (o["type"]?.jsonPrimitive?.intOrNull != 1) return@mapNotNull null
            o["data"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { IpText.isIpv4(it) }
        }
    }.getOrDefault(emptyList())

    /**
     * Chiede [host] a tutti e due insieme con [client] (già legato alla rete vera; null se il telefono non ne ha): il primo
     * che risponde con un IPv4 vince. [urls] si cambia solo nelle prove.
     */
    fun lookup(host: String, client: OkHttpClient?, timeoutMs: Long = TIMEOUT_MS, urls: List<String> = urls(host)): List<String> {
        val http = client ?: return emptyList()
        val bounded = http.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
        return ServerAddress.firstOf(
            urls.map { url ->
                {
                    val request = Request.Builder().url(url).header("accept", ACCEPT).build()
                    bounded.newCall(request).execute().use { r -> if (r.isSuccessful) ipv4(r.body?.string().orEmpty()) else emptyList() }
                }
            },
            timeoutMs,
        )
    }
}
