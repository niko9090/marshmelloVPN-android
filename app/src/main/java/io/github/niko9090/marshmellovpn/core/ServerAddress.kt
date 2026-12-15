package io.github.niko9090.marshmellovpn.core

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import java.io.File
import java.io.FileOutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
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
 * 1. Il DNS delle reti vere del telefono ([network]: Wi-Fi, cavo o dati mobili, mai il tunnel). Un IP privato vale per
 *    questa volta (DNS interni), ma non si salva; 0.0.0.0 e 127.x valgono come «non risolto» ([usable]).
 * 2. Se la rete dice di no, o non risponde entro [headStartMs], anche il DNS-over-HTTPS ([doh], [Doh]): solo IPv4
 *    pubblici ([isPublicIpv4]). Vince il primo IPv4 buono; rete e DNS-over-HTTPS insieme al massimo [lookupMs].
 * 3. Se non risponde nessuno, l'ultimo IP buono salvato per quel nome ([memory]): solo IPv4 pubblici, aggiornato a ogni
 *    risposta pubblica, così il portale di un albergo (che risponde con un IP privato) non cancella quello buono.
 * 4. Se non c'è niente, null: chi chiama non spegne la VPN, ma resta in attesa e riprova ([RETRY_MS]).
 * Un errore in un gradino (eccezione, risposta strana, nome non valido) fa solo passare al gradino dopo. Solo IPv4, come
 * il resto della VPN. Bloccante: mai sul thread principale.
 */
class ServerAddress(
    /** Gli indirizzi di [host] dalle reti vere (vuoto se nessuna risponde). */
    private val network: (String) -> List<String>,
    /** Gli IPv4 di [host] dal DNS-over-HTTPS (vuoto se non risponde). */
    private val doh: (String) -> List<String>,
    private val memory: AddressMemory,
    /** Quanto la rete ha da sola prima che parta anche il DNS-over-HTTPS. Si cambia solo nelle prove. */
    private val headStartMs: Long = HEAD_START_MS,
    /** L'attesa più lunga per un nome, rete e DNS-over-HTTPS insieme. Si cambia solo nelle prove. */
    private val lookupMs: Long = LOOKUP_MS,
) {
    /** Le ricerche in corso per nome: chi chiede lo stesso nome intanto (relay e UDP) aspetta la stessa risposta. */
    private val running = ConcurrentHashMap<String, CompletableFuture<FoundAddress?>>()

    /**
     * L'IPv4 di [host] con la sua fonte, o null se non lo sa nessuno. Con [useNetwork] falso si salta il passo 1 (chi
     * chiama l'ha già provato). [waitMs] è quanto si può ancora aspettare (al massimo [lookupMs]): finito, l'IP salvato.
     */
    fun find(host: String, useNetwork: Boolean = true, waitMs: Long = lookupMs): FoundAddress? {
        val name = host.trim().lowercase()
        if (IpText.isIpv4(name)) return name.takeIf { usable(name, it) }?.let { FoundAddress(it, AddressSource.Network) }
        if (validName(name) && waitMs > 0) {
            val found = runCatching { shared(name, useNetwork).get(minOf(waitMs, lookupMs), TimeUnit.MILLISECONDS) }.getOrNull()
            if (found != null) return found
        }
        return runCatching { memory.get(name) }.getOrNull()?.trim()?.takeIf { isPublicIpv4(it) }?.let { FoundAddress(it, AddressSource.Saved) }
    }

    /** La ricerca di [name] già in corso, o una nuova. Alla fine salva l'IP, se è pubblico. */
    private fun shared(name: String, useNetwork: Boolean): CompletableFuture<FoundAddress?> {
        val key = (if (useNetwork) "rete " else "doh ") + name
        running[key]?.let { return it }
        val mine = CompletableFuture<FoundAddress?>()
        running.putIfAbsent(key, mine)?.let { return it }
        try {
            daemon {
                val found = runCatching { ask(name, useNetwork) }.getOrNull()
                if (found != null && isPublicIpv4(found.ip)) runCatching { memory.put(name, found.ip) }
                running.remove(key, mine)
                mine.complete(found)
            }
        } catch (e: Throwable) {
            running.remove(key, mine)
            mine.complete(null)
        }
        return mine
    }

    /**
     * La rete per prima; il DNS-over-HTTPS parte quando la rete dice di no o dopo [headStartMs] senza risposta, e da lì
     * vince il primo IPv4 buono. Al massimo [lookupMs] in tutto; le ricerche lente non si aspettano, finiscono da sole.
     */
    private fun ask(name: String, useNetwork: Boolean): FoundAddress? {
        val answers = LinkedBlockingQueue<Answer>()
        fun start(source: AddressSource) = daemon {
            val ip = runCatching {
                val list = if (source == AddressSource.Network) network(name) else doh(name)
                list.asSequence().map { it.trim() }.firstOrNull { accepted(source, name, it) }
            }.getOrNull()
            answers.put(Answer(ip?.let { FoundAddress(it, source) }))
        }
        val begin = System.nanoTime()
        val end = begin + TimeUnit.MILLISECONDS.toNanos(lookupMs)
        val dohAt = begin + TimeUnit.MILLISECONDS.toNanos(headStartMs)
        var dohStarted = !useNetwork
        var waiting = 1
        start(if (useNetwork) AddressSource.Network else AddressSource.DoH)
        while (waiting > 0) {
            val now = System.nanoTime()
            if (now >= end) return null
            if (!dohStarted && now >= dohAt) {
                dohStarted = true
                waiting++
                start(AddressSource.DoH)
                continue
            }
            val until = if (dohStarted) end else minOf(end, dohAt)
            val answer = answers.poll(until - now, TimeUnit.NANOSECONDS) ?: continue
            waiting--
            answer.found?.let { return it }
            if (!dohStarted) {
                dohStarted = true
                waiting++
                start(AddressSource.DoH)
            }
        }
        return null
    }

    private class Answer(val found: FoundAddress?)

    /** Dalla rete un IPv4 che si può usare ([usable]: anche privato); dal DNS-over-HTTPS (e salvati) solo pubblici. */
    private fun accepted(source: AddressSource, name: String, ip: String): Boolean =
        if (source == AddressSource.Network) usable(name, ip) else isPublicIpv4(ip)

    companion object {
        /** Senza indirizzo si riprova ogni 30 secondi (e a ogni cambio di rete). */
        const val RETRY_MS = 30_000L

        /** La rete risponde da sola per 2 secondi; poi parte anche il DNS-over-HTTPS. */
        const val HEAD_START_MS = 2_000L

        /**
         * L'attesa più lunga per un nome: i 2 secondi della rete da sola più i 3 del DNS-over-HTTPS. Con l'1,5 s fra lo
         * spegnimento e la riaccensione del tunnel ([LateClose.SETTLE_MS]) un cambio resta entro i 7 secondi circa.
         */
        const val LOOKUP_MS = HEAD_START_MS + Doh.TIMEOUT_MS

        /** Quanto si aspetta il DNS delle reti vere: tutta l'attesa ([LOOKUP_MS]). */
        const val NETWORK_TIMEOUT_MS = LOOKUP_MS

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
         * Un IPv4 pubblico: il solo che arriva dal DNS-over-HTTPS e che si salva. Fuori 0/8, 10/8, 100.64/10 (CGNAT),
         * 127/8, 169.254/16, 172.16/12, 192.168/16, 224/4 (multicast) e 240/4 (riservati).
         */
        fun isPublicIpv4(ip: String?): Boolean {
            val b = IpText.parseIpv4(ip) ?: return false
            return when {
                b[0] == 0 || b[0] == 10 || b[0] == 127 || b[0] >= 224 -> false
                b[0] == 100 && b[1] in 64..127 -> false
                b[0] == 169 && b[1] == 254 -> false
                b[0] == 172 && b[1] in 16..31 -> false
                b[0] == 192 && b[1] == 168 -> false
                else -> true
            }
        }

        /**
         * Un IPv4 dal DNS di una rete vera per [host] si può usare? Un IP privato sì (DNS interni); 0.0.0.0/8 (la risposta
         * dei DNS che bloccano), 127/8 (il telefono stesso, salvo per «localhost»), 224/4 e 240/4 no: valgono come
         * «non risolto», anche per il relay, che così non parte mai verso 0.0.0.0.
         */
        fun usable(host: String, ip: String?): Boolean {
            val b = IpText.parseIpv4(ip) ?: return false
            return when {
                b[0] == 0 || b[0] >= 224 -> false
                b[0] == 127 -> isLocalhost(host)
                else -> true
            }
        }

        /** Come [usable] per un indirizzo del sistema (anche IPv6: niente «::», «::1» o multicast). */
        fun usable(host: String, address: InetAddress): Boolean = when (address) {
            is Inet4Address -> usable(host, address.hostAddress)
            else -> !address.isAnyLocalAddress && !address.isMulticastAddress && (!address.isLoopbackAddress || isLocalhost(host))
        }

        private fun isLocalhost(host: String): Boolean {
            val h = host.trim().lowercase().removeSuffix(".")
            return h == "localhost" || h.endsWith(".localhost")
        }

        /** Un nome DNS scritto bene (lettere, cifre, «-» e «_», etichette di 1–63 caratteri, al massimo 253). */
        fun validName(name: String): Boolean {
            val n = name.removeSuffix(".")
            if (n.isEmpty() || n.length > 253) return false
            return n.split('.').all { label ->
                label.length in 1..63 && !label.startsWith('-') && !label.endsWith('-') &&
                    label.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
            }
        }

        /**
         * Il primo risultato non vuoto fra [tasks], fatte partire tutte insieme, entro [timeoutMs]; vuoto se nessuna
         * risponde in tempo. Un errore vale come risposta vuota. Le ricerche lente non si aspettano: finiscono da sole.
         */
        fun <T> firstOf(tasks: List<() -> List<T>>, timeoutMs: Long): List<T> {
            if (tasks.isEmpty()) return emptyList()
            val results = LinkedBlockingQueue<List<T>>()
            for (task in tasks) {
                daemon { results.put(runCatching { task() }.getOrNull().orEmpty()) }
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

        private fun daemon(work: () -> Unit) {
            Thread(work).apply { isDaemon = true }.start()
        }
    }
}

/**
 * Il DNS-over-HTTPS: Cloudflare e Google insieme, al massimo [TIMEOUT_MS], solo i record A con un IPv4 pubblico. Gli
 * indirizzi sono IP (nel loro certificato c'è l'IP), quindi per arrivarci non serve il DNS, e il certificato si controlla
 * come sempre. Niente redirect e al massimo [MAX_BYTES] di risposta.
 */
object Doh {
    const val TIMEOUT_MS = 3_000L
    const val ACCEPT = "application/dns-json"

    /** La risposta più lunga che si legge: 64 KB (una vera è di poche centinaia di byte). Più lunga vale come nessuna. */
    const val MAX_BYTES = 64L * 1024

    /** I due indirizzi da chiedere per [host]. */
    fun urls(host: String): List<String> {
        val name = URLEncoder.encode(host.trim().lowercase(), "UTF-8")
        return listOf(
            "https://1.1.1.1/dns-query?name=$name&type=A",
            "https://8.8.8.8/resolve?name=$name&type=A",
        )
    }

    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Gli IPv4 pubblici della risposta JSON (record di tipo 1); vuoto se la risposta non è buona (Status diverso da 0,
     * JSON rovinato). Un record strano (numeri come 1.5 o 1e20, campi del tipo sbagliato) si salta, gli altri restano.
     */
    fun ipv4(text: String?): List<String> {
        if (text == null) return emptyList()
        val root = runCatching { json.parseToJsonElement(text) }.getOrNull() as? JsonObject ?: return emptyList()
        if (integer(root["Status"]) != 0) return emptyList()
        val answers = root["Answer"] as? JsonArray ?: return emptyList()
        return answers.mapNotNull { a ->
            runCatching {
                val o = a as? JsonObject ?: return@runCatching null
                if (integer(o["type"]) != 1) return@runCatching null
                (o["data"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { ServerAddress.isPublicIpv4(it) }
            }.getOrNull()
        }.distinct()
    }

    /** Un intero scritto come numero; null per 1.5, 1e20, un testo o altro. */
    private fun integer(e: JsonElement?): Int? = (e as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()

    /** Il testo di [body], se non supera [MAX_BYTES]; null se è più lungo (non si legge oltre). */
    fun text(body: ResponseBody?): String? {
        if (body == null || body.contentLength() > MAX_BYTES) return null
        val source = body.source()
        if (source.request(MAX_BYTES + 1)) return null
        return source.buffer.readUtf8()
    }

    /**
     * Chiede [host] a tutti e due insieme con [client] (già legato alla rete vera; null se il telefono non ne ha): il primo
     * che risponde con un IPv4 pubblico vince. Niente redirect. [urls] si cambia solo nelle prove.
     */
    fun lookup(host: String, client: OkHttpClient?, timeoutMs: Long = TIMEOUT_MS, urls: List<String> = urls(host)): List<String> {
        val http = client ?: return emptyList()
        val bounded = http.newBuilder()
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
        return ServerAddress.firstOf(
            urls.map { url ->
                {
                    val request = Request.Builder().url(url).header("accept", ACCEPT).build()
                    bounded.newCall(request).execute().use { r -> if (r.isSuccessful) ipv4(text(r.body)) else emptyList() }
                }
            },
            timeoutMs,
        )
    }
}

/**
 * L'ultimo IP buono per ogni nome, in un file nei dati privati dell'app: una riga «nome ip». Si scrive in un file
 * temporaneo accanto e poi lo si rinomina sopra quello vero, in un colpo solo: un'interruzione a metà lascia il file di
 * prima, mai uno a metà. Solo IPv4 pubblici ([ServerAddress.isPublicIpv4]); righe rovinate o un file troppo grande valgono
 * come niente. Non lancia mai eccezioni.
 */
class FileAddressMemory(private val file: File) : AddressMemory {
    private val lock = Any()

    override fun get(host: String): String? = synchronized(lock) { read()[key(host)] }

    override fun put(host: String, ip: String) {
        val name = key(host)
        val value = ip.trim()
        if (!ServerAddress.validName(name) || !ServerAddress.isPublicIpv4(value)) return
        synchronized(lock) {
            val all = read()
            if (all[name] == value) return
            all.remove(name)
            all[name] = value
            while (all.size > MAX_NAMES) all.remove(all.keys.first())
            runCatching { write(all) }
        }
    }

    private fun key(host: String): String = host.trim().lowercase()

    private fun read(): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        runCatching {
            if (!file.isFile || file.length() > MAX_FILE_BYTES) return out
            for (line in file.readLines(Charsets.UTF_8)) {
                val parts = line.trim().split(' ')
                if (parts.size == 2 && ServerAddress.validName(parts[0]) && ServerAddress.isPublicIpv4(parts[1])) out[parts[0]] = parts[1]
            }
        }
        return out
    }

    private fun write(all: Map<String, String>) {
        val target = file.absoluteFile
        val tmp = File(target.parentFile, target.name + ".tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(all.entries.joinToString("") { "${it.key} ${it.value}\n" }.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (e: Exception) {
                // Senza lo spostamento atomico di Java: la rinomina del sistema (su Android anche lei in un colpo solo).
                if (!tmp.renameTo(target)) throw e
            }
        } finally {
            if (tmp.isFile) tmp.delete()
        }
    }

    companion object {
        /** I nomi ricordati, al massimo: i più vecchi escono. */
        const val MAX_NAMES = 32
        private const val MAX_FILE_BYTES = 64L * 1024
    }
}
