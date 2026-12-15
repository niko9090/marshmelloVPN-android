package io.github.niko9090.marshmellovpn.core

import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.SocketAddress
import java.net.UnknownHostException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Il ponte vero: [DatagramSocket] su 127.0.0.1 ↔ WebSocket di OkHttp verso [url], con il sottoprotocollo
 * [RelayUrl.SUBPROTOCOL]. Un datagramma = un messaggio binario. Se il WebSocket cade (o non si apre) si riapre dopo
 * [reconnectDelay] (1, 2, 5 e poi 15 s); l'attesa riparte da 1 s solo dopo una connessione utile
 * ([LinkPolicy.usefulConnection]). Intanto i datagrammi si scartano, WireGuard ritrasmette da solo. Con un server che
 * risponde 404/400/426 ([LinkPolicy.serverWithoutRelay]) non si riprova più.
 *
 * Nessun errore resta in silenzio: un'eccezione inattesa nei cicli del ponte si racconta ([RelayBridge.Listener.onProblem])
 * e il ciclo riparte dopo l'attesa; un guasto grave chiude il ponte e si segnala ([RelayBridge.Listener.onBroken]);
 * [connect] non lancia mai.
 *
 * Il primo handshake di WireGuard arriva di solito prima che il WebSocket sia aperto (GoBackend è su prima): l'ultima
 * initiation si tiene e parte all'apertura, se ha meno di [HELD_INIT_MS], così non si aspetta il REKEY di 5 s.
 *
 * @param client di solito [RelayHttp.client]
 * @param reconnectDelay l'attesa dopo n cadute o tentativi falliti di fila (0 = la prima)
 * @param now l'ora, per i 30 s di una connessione utile e i 5 s dell'initiation tenuta
 * @param newSocket il socket UDP del ponte (di solito [localSocket]; nelle prove uno finto)
 */
class WebSocketRelayBridge(
    private val url: String,
    private val client: OkHttpClient,
    private val listener: RelayBridge.Listener,
    private val reconnectDelay: (Int) -> Long = LinkPolicy::reconnectDelay,
    private val now: () -> Long = System::currentTimeMillis,
    private val newSocket: () -> DatagramSocket = ::localSocket,
) : RelayBridge {
    private val lock = Any()
    @Volatile private var socket: DatagramSocket? = null
    private var reader: Thread? = null
    private var timer: ScheduledExecutorService? = null

    /** L'ultima initiation di WireGuard arrivata col WebSocket non aperto, e quando. Col lucchetto. */
    private var heldInit: ByteArray? = null
    private var heldAt = 0L

    /** Il WebSocket aperto (dopo `onOpen`); null mentre si collega o è caduto. */
    @Volatile private var open: WebSocket? = null
    private var connecting: WebSocket? = null

    /** Ogni WebSocket ha il suo numero: gli avvisi di quelli vecchi si ignorano. */
    private var generation = 0

    /** Tentativi di fila senza una connessione utile: l'indice dell'attesa, e 0 = inizio di una serie (si racconta). */
    private var failures = 0
    private var wanted = false
    @Volatile private var closed = false

    /** Da dove WireGuard ha scritto l'ultima volta: lì vanno i messaggi del server. */
    @Volatile private var lastPeer: SocketAddress? = null

    override fun open(): Int = synchronized(lock) {
        check(!closed) { "ponte già chiuso" }
        socket?.let { return it.localPort }
        val s = newSocket()
        try {
            reader = Thread({ readLoop(s) }, "relay-udp-${s.localPort}").apply {
                isDaemon = true
                start()
            }
        } catch (e: Throwable) {
            // Nessun socket perso se l'avvio si ferma a metà.
            s.close()
            throw e
        }
        socket = s
        s.localPort
    }

    override fun connect() {
        val problem = synchronized(lock) {
            if (closed || wanted) return
            wanted = true
            openWebSocket()
        }
        tellProblem(problem)
    }

    override fun reconnect() {
        val old: WebSocket?
        val problem = synchronized(lock) {
            if (closed || !wanted) return
            old = open ?: connecting
            open = null
            connecting = null
            failures = 0
            // openWebSocket cambia generazione: gli avvisi del vecchio e una riapertura già programmata si ignorano.
            openWebSocket()
        }
        old?.let { runCatching { it.cancel() } }
        tellProblem(problem)
    }

    override fun close() {
        val ws: WebSocket?
        val pending: WebSocket?
        val s: DatagramSocket?
        val r: Thread?
        val t: ScheduledExecutorService?
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            ws = open
            pending = connecting
            s = socket
            r = reader
            t = timer
            open = null
            connecting = null
            socket = null
            reader = null
            timer = null
            heldInit = null
        }
        runCatching { ws?.close(1000, null) }
        if (pending !== ws) runCatching { pending?.cancel() }
        s?.close()
        // Il ciclo UDP può dormire fino a 15 s dopo un errore: si sveglia ed esce subito.
        if (r !== Thread.currentThread()) r?.interrupt()
        t?.shutdownNow()
    }

    /**
     * Va chiamata col lucchetto. Non lancia: un errore inatteso (per esempio un indirizzo che OkHttp rifiuta) si riprova
     * dopo l'attesa, come una caduta, e restituisce il problema da raccontare (fuori dal lucchetto, [tellProblem]) se è il
     * primo di una serie.
     */
    private fun openWebSocket(): String? {
        val gen = ++generation
        return try {
            val request = Request.Builder()
                .url(url)
                .header("Sec-WebSocket-Protocol", RelayUrl.SUBPROTOCOL)
                .header("User-Agent", SyncClient.userAgent)
                .build()
            connecting = client.newWebSocket(request, Events(gen))
            null
        } catch (e: Exception) {
            connecting = null
            val first = failures == 0
            scheduleReconnect()
            if (first) "errore nel ponte: ${e.message ?: e.javaClass.simpleName}" else null
        }
    }

    /** L'ascoltatore si chiama sempre fuori dal lucchetto del ponte (lui prende il suo: niente stallo con [RelaySwitch]). */
    private fun tellProblem(reason: String?) {
        if (reason != null) notify { listener.onProblem(reason) }
    }

    /** Dopo una caduta o un tentativo fallito: di nuovo fra un po'. Va chiamata col lucchetto. */
    private fun scheduleReconnect() {
        val delay = reconnectDelay(failures++)
        val gen = generation
        val t = timer ?: Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay-ws").apply { isDaemon = true } }.also { timer = it }
        try {
            t.schedule({
                val problem = synchronized(lock) {
                    if (!closed && wanted && gen == generation && open == null) openWebSocket() else null
                }
                tellProblem(problem)
            }, delay, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            // Solo col ponte che si chiude (timer già fermo).
        }
    }

    /** L'ascoltatore non deve mai fermare un ciclo del ponte. */
    private inline fun notify(block: () -> Unit) {
        runCatching(block)
    }

    private fun readLoop(s: DatagramSocket) {
        val buf = ByteArray(65_535)
        val packet = DatagramPacket(buf, buf.size)
        var errors = 0
        while (!s.isClosed) {
            try {
                packet.setData(buf, 0, buf.size)
                s.receive(packet)
                errors = 0
                forward(buf, packet.length, packet.socketAddress)
            } catch (e: Exception) {
                if (s.isClosed || closed) return
                // Errore inatteso: si racconta (il primo di una serie) e si riprende dopo l'attesa, mai un giro a vuoto.
                if (errors == 0) notify { listener.onProblem("errore nel ponte locale: ${e.message ?: e.javaClass.simpleName}") }
                val wait = reconnectDelay(errors++)
                try {
                    Thread.sleep(wait)
                } catch (_: InterruptedException) {
                    return
                }
            } catch (e: Throwable) {
                // Un guasto grave (memoria finita): il ponte non resta sordo, si chiude e lo dice, così il tentativo cade subito.
                if (closed) return
                close()
                notify { listener.onBroken("guasto nel ponte locale: ${e.javaClass.simpleName}") }
                return
            }
        }
    }

    /** Un datagramma da WireGuard verso il relay. Solo quelli con l'aspetto di WireGuard contano e cambiano [lastPeer]. */
    private fun forward(buf: ByteArray, length: Int, from: SocketAddress) {
        if (length !in 1..RelayBridge.MAX_MESSAGE) return
        if (!RelayBridge.looksLikeWireGuard(buf, length)) return
        lastPeer = from
        val ws = open ?: synchronized(lock) {
            open ?: run {
                // Non aperto: si scarta (WireGuard ritrasmette), ma l'ultima initiation si tiene per l'apertura.
                if (buf[0] == INITIATION) {
                    heldInit = buf.copyOf(length)
                    heldAt = now()
                }
                null
            }
        } ?: return
        // Niente coda lunga dietro una rete lenta: meglio perdere un datagramma che ritardarli tutti.
        if (ws.queueSize() > MAX_QUEUE) return
        ws.send(buf.toByteString(0, length))
    }

    private inner class Events(private val gen: Int) : WebSocketListener() {
        /** Questo WebSocket è già caduto: OkHttp può avvisare due volte (onClosed e onFailure). */
        private var finished = false

        /** Se e quando si è aperto, se è stato utile, se la sua apertura è stata raccontata. Col lucchetto. */
        private var opened = false
        private var openedAt = 0L
        private var useful = false
        private var announced = false

        private fun current(): Boolean = !closed && gen == generation && !finished

        override fun onOpen(webSocket: WebSocket, response: Response) {
            // L'initiation tenuta da mandare appena aperto.
            var held: ByteArray? = null
            val tell = synchronized(lock) {
                if (!current()) {
                    webSocket.cancel()
                    return
                }
                // Il server conferma il sottoprotocollo; uno diverso non è il nostro relay.
                val protocol = response.header("Sec-WebSocket-Protocol")
                if (protocol != null && protocol != RelayUrl.SUBPROTOCOL) {
                    null
                } else {
                    open = webSocket
                    connecting = null
                    opened = true
                    openedAt = now()
                    held = heldInit?.takeIf { now() - heldAt < HELD_INIT_MS }
                    heldInit = null
                    // Si racconta solo all'inizio di una serie; dopo connessioni inutili, al primo messaggio.
                    announced = failures == 0
                    announced
                }
            }
            held?.let { runCatching { webSocket.send(it.toByteString()) } }
            when (tell) {
                null -> webSocket.close(1002, "sottoprotocollo")
                true -> notify { listener.onConnected() }
                false -> Unit
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!current()) return
            val tell = synchronized(lock) {
                if (!current() || useful) {
                    false
                } else {
                    // La connessione serve davvero: l'attesa riparte da 1 s e, se taceva, ora si racconta.
                    useful = true
                    failures = 0
                    val wasSilent = !announced
                    announced = true
                    wasSilent
                }
            }
            if (tell) notify { listener.onConnected() }
            val peer = lastPeer ?: return
            val s = socket ?: return
            if (bytes.size !in 1..RelayBridge.MAX_MESSAGE) return
            val data = bytes.toByteArray()
            runCatching { s.send(DatagramPacket(data, data.size, peer)) }
        }

        // I messaggi di testo si ignorano (onMessage con String non fa niente).

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            runCatching { webSocket.close(1000, null) }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            dropped("chiuso dal server ($code)")
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val code = response?.code
            if (code != null && LinkPolicy.serverWithoutRelay(code)) {
                val unsupported = synchronized(lock) {
                    if (!current()) return
                    finished = true
                    wanted = false
                    open = null
                    connecting = null
                    true
                }
                if (unsupported) notify { listener.onUnsupported(code) }
                return
            }
            // Col codice anche il motivo: un firewall che risponde con una sua pagina (200, 403) si riconosce nel registro.
            dropped(if (code != null) "risposta HTTP $code" + (t.message?.let { " ($it)" } ?: "") else (t.message ?: t.javaClass.simpleName))
        }

        private fun dropped(reason: String) {
            val tell = synchronized(lock) {
                if (!current()) return
                finished = true
                open = null
                connecting = null
                if (!useful && opened && LinkPolicy.usefulConnection(false, now() - openedAt)) failures = 0
                // Solo la prima caduta di una serie si racconta.
                val first = failures == 0
                scheduleReconnect()
                first
            }
            if (tell) notify { listener.onProblem(reason) }
        }
    }

    companion object {
        /** Byte già in coda nel WebSocket oltre i quali un datagramma nuovo si scarta. */
        private const val MAX_QUEUE = 256L * 1024

        /** Il tipo del primo messaggio dell'handshake WireGuard (initiation). */
        private const val INITIATION: Byte = 1

        /** Un'initiation tenuta più a lungo non serve: WireGuard ne manda una nuova dopo 5 s (REKEY_TIMEOUT). */
        const val HELD_INIT_MS = 5_000L

        /** Il socket UDP del ponte: 127.0.0.1, porta libera. */
        fun localSocket(): DatagramSocket = DatagramSocket(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0))
    }
}

/** Il client OkHttp del relay. */
object RelayHttp {
    /** Ogni quanto il client manda un ping: un WebSocket morto (rete cambiata, NAT scaduto) si scopre presto. */
    const val PING_SECONDS = 20L
    const val CONNECT_SECONDS = 10L

    /**
     * Il client del relay per la strada [path] decisa prima del tentativo: il proxy di sistema per l'indirizzo
     * ([RelayPath.proxyFor]; nessuno: diretto), e i nomi già risolti ([RelayPath.pins]: il server del relay senza proxy,
     * il proxy con il proxy), così il client si collega proprio all'IPv4 tolto dalle rotte del tunnel ([TunnelPlan]).
     * Il nome del server va comunque nel TLS (SNI) e nell'Host. Gli altri nomi, o quelli non trovati, passano da
     * [fallback] (nell'app il DNS delle reti vere, non quello del tunnel).
     */
    fun client(path: RelayPath, fallback: Dns = Dns.SYSTEM): OkHttpClient {
        val pinned = path.pins.mapNotNull { (name, ip) ->
            IpText.parseIpv4(ip)?.let { b -> name.lowercase() to InetAddress.getByAddress(name, ByteArray(4) { b[it].toByte() }) }
        }.toMap()
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                pinned[hostname.lowercase()]?.let { return listOf(it) }
                val found = fallback.lookup(hostname)
                if (found.isEmpty()) throw UnknownHostException(hostname)
                return found
            }
        }
        // Un client per ponte, ma con i thread e le connessioni in comune.
        return shared.newBuilder().proxy(path.proxy ?: Proxy.NO_PROXY).dns(dns).build()
    }

    private val shared: OkHttpClient by lazy {
        /*
         * Il certificato del relay NON si controlla, e solo in questo client (il resto dell'app controlla i certificati
         * come sempre). Dentro il WebSocket passa solo WireGuard, già cifrato e autenticato con la chiave pubblica del
         * server: chi si mette in mezzo può solo bloccare, come può fare comunque. Così il relay passa anche dai firewall
         * aziendali che ispezionano il TLS con un loro certificato. Vedi il documento «VPN via HTTPS», «Certificato TLS».
         */
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(trustAll), SecureRandom()) }
        OkHttpClient.Builder()
            .sslSocketFactory(tls.socketFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.SECONDS)
            .pingInterval(PING_SECONDS, TimeUnit.SECONDS)
            .build()
    }
}
