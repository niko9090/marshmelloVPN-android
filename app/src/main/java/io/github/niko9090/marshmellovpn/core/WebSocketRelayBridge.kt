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
import java.net.SocketAddress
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
 * [reconnectDelay] (1, 2, 5 e poi 15 s); intanto i datagrammi si scartano, WireGuard ritrasmette da solo. Con un server
 * senza relay ([LinkPolicy.serverWithoutRelay]) non si riprova più.
 *
 * @param client di solito [RelayHttp.client]
 * @param reconnectDelay l'attesa dopo n cadute o tentativi falliti di fila (0 = la prima)
 */
class WebSocketRelayBridge(
    private val url: String,
    private val client: OkHttpClient,
    private val listener: RelayBridge.Listener,
    private val reconnectDelay: (Int) -> Long = LinkPolicy::reconnectDelay,
) : RelayBridge {
    private val lock = Any()
    @Volatile private var socket: DatagramSocket? = null
    private var timer: ScheduledExecutorService? = null

    /** Il WebSocket aperto (dopo `onOpen`); null mentre si collega o è caduto. */
    @Volatile private var open: WebSocket? = null
    private var connecting: WebSocket? = null

    /** Ogni WebSocket ha il suo numero: gli avvisi di quelli vecchi si ignorano. */
    private var generation = 0
    private var failures = 0
    private var wanted = false
    @Volatile private var closed = false

    /** Da dove WireGuard ha scritto l'ultima volta: lì vanno i messaggi del server. */
    @Volatile private var lastPeer: SocketAddress? = null

    override fun open(): Int = synchronized(lock) {
        check(!closed) { "ponte già chiuso" }
        socket?.let { return it.localPort }
        val s = DatagramSocket(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), 0))
        socket = s
        Thread({ readLoop(s) }, "relay-udp").apply { isDaemon = true }.start()
        s.localPort
    }

    override fun connect() = synchronized(lock) {
        if (closed || wanted) return
        wanted = true
        openWebSocket()
    }

    override fun close() {
        val ws: WebSocket?
        val pending: WebSocket?
        val s: DatagramSocket?
        val t: ScheduledExecutorService?
        synchronized(lock) {
            if (closed) return
            closed = true
            generation++
            ws = open
            pending = connecting
            s = socket
            t = timer
            open = null
            connecting = null
            socket = null
            timer = null
        }
        ws?.close(1000, null)
        if (pending !== ws) pending?.cancel()
        s?.close()
        t?.shutdownNow()
    }

    /** Va chiamata col lucchetto. */
    private fun openWebSocket() {
        val gen = ++generation
        val request = Request.Builder()
            .url(url)
            .header("Sec-WebSocket-Protocol", RelayUrl.SUBPROTOCOL)
            .header("User-Agent", SyncClient.userAgent)
            .build()
        connecting = client.newWebSocket(request, Events(gen))
    }

    /** Dopo una caduta o un tentativo fallito: di nuovo fra un po'. Va chiamata col lucchetto. */
    private fun scheduleReconnect() {
        val delay = reconnectDelay(failures++)
        val gen = generation
        val t = timer ?: Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "relay-ws").apply { isDaemon = true } }.also { timer = it }
        t.schedule({
            synchronized(lock) {
                if (!closed && wanted && gen == generation && open == null) openWebSocket()
            }
        }, delay, TimeUnit.MILLISECONDS)
    }

    private fun readLoop(s: DatagramSocket) {
        val buf = ByteArray(65_535)
        val packet = DatagramPacket(buf, buf.size)
        while (!s.isClosed) {
            try {
                packet.setData(buf, 0, buf.size)
                s.receive(packet)
            } catch (_: Exception) {
                if (s.isClosed) return
                continue
            }
            val length = packet.length
            if (length !in 1..RelayBridge.MAX_MESSAGE) continue
            lastPeer = packet.socketAddress
            val ws = open ?: continue // caduto: si scarta, WireGuard ritrasmette
            // Niente coda lunga dietro una rete lenta: meglio perdere un datagramma che ritardarli tutti.
            if (ws.queueSize() > MAX_QUEUE) continue
            ws.send(buf.toByteString(0, length))
        }
    }

    private inner class Events(private val gen: Int) : WebSocketListener() {
        /** Questo WebSocket è già caduto: OkHttp può avvisare due volte (onClosed e onFailure). */
        private var finished = false

        private fun current(): Boolean = !closed && gen == generation && !finished

        override fun onOpen(webSocket: WebSocket, response: Response) {
            val ok = synchronized(lock) {
                if (!current()) {
                    webSocket.cancel()
                    return
                }
                // Il server conferma il sottoprotocollo; uno diverso non è il nostro relay.
                val protocol = response.header("Sec-WebSocket-Protocol")
                if (protocol != null && protocol != RelayUrl.SUBPROTOCOL) {
                    false
                } else {
                    open = webSocket
                    connecting = null
                    failures = 0
                    true
                }
            }
            if (ok) listener.onConnected() else webSocket.close(1002, "sottoprotocollo")
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (!current()) return
            val peer = lastPeer ?: return
            val s = socket ?: return
            if (bytes.size !in 1..RelayBridge.MAX_MESSAGE) return
            val data = bytes.toByteArray()
            runCatching { s.send(DatagramPacket(data, data.size, peer)) }
        }

        // I messaggi di testo si ignorano (onMessage con String non fa niente).

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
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
                if (unsupported) listener.onUnsupported(code)
                return
            }
            dropped(if (code != null) "risposta HTTP $code" else (t.message ?: t.javaClass.simpleName))
        }

        private fun dropped(reason: String) {
            synchronized(lock) {
                if (!current()) return
                finished = true
                open = null
                connecting = null
                scheduleReconnect()
            }
            listener.onProblem(reason)
        }
    }

    private companion object {
        /** Byte già in coda nel WebSocket oltre i quali un datagramma nuovo si scarta. */
        const val MAX_QUEUE = 256L * 1024
    }
}

/** Il client OkHttp del relay. */
object RelayHttp {
    /** Ogni quanto il client manda un ping: un WebSocket morto (rete cambiata, NAT scaduto) si scopre presto. */
    const val PING_SECONDS = 20L
    const val CONNECT_SECONDS = 10L

    /**
     * Il client del relay, con il proxy di sistema se c'è (nessun `proxy` né `proxySelector`: quello di Android) e il
     * nome del server nel TLS (SNI) e nell'Host. [host] e [ip]: l'IPv4 del server del relay trovato all'accensione del
     * relay, lo stesso che esce dalle rotte del tunnel ([TunnelPlan]); gli altri nomi (per esempio il proxy) si
     * risolvono come sempre.
     */
    fun client(host: String?, ip: String?): OkHttpClient {
        val pinned = if (host != null) IpText.parseIpv4(ip)?.let { b -> InetAddress.getByAddress(host, ByteArray(4) { b[it].toByte() }) } else null
        val dns = object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                if (pinned != null && hostname.equals(host, ignoreCase = true)) listOf(pinned) else Dns.SYSTEM.lookup(hostname)
        }
        // Un client per ponte, ma con i thread e le connessioni in comune.
        return shared.newBuilder().dns(dns).build()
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
