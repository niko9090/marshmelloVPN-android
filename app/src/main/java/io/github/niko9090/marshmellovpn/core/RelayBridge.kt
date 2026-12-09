package io.github.niko9090.marshmellovpn.core

/**
 * Il ponte locale fra WireGuard e il relay (documento «VPN via HTTPS», ponte locale): un socket UDP su 127.0.0.1 a
 * porta libera, che diventa l'endpoint del peer WireGuard. I datagrammi che WireGuard manda al ponte diventano messaggi
 * binari del WebSocket; i messaggi diventano datagrammi verso l'indirizzo da cui WireGuard ha scritto l'ultima volta.
 *
 * È un'interfaccia perché le regole di [RelaySwitch] si provano con un ponte finto; quello vero è [WebSocketRelayBridge].
 */
interface RelayBridge {
    /** Apre il socket UDP su 127.0.0.1 (una volta sola) e restituisce la sua porta. Il WebSocket non parte ancora. */
    fun open(): Int

    /** Collega il WebSocket, e lo ricollega se cade, finché non si chiude il ponte. Più chiamate valgono come una. */
    fun connect()

    /** Chiude il WebSocket e il socket UDP; il ponte non si usa più. */
    fun close()

    /** Cosa racconta il ponte (dai thread di OkHttp). */
    interface Listener {
        /** Il WebSocket è aperto: da qui i datagrammi passano. */
        fun onConnected() {}

        /** Il server non ha il relay (404, 400 o 426 all'upgrade, [LinkPolicy.serverWithoutRelay]): il ponte non riprova. */
        fun onUnsupported(httpCode: Int) {}

        /** Il WebSocket è caduto o non si è aperto: il ponte riprova da solo dopo [LinkPolicy.reconnectDelay]. */
        fun onProblem(reason: String) {}
    }

    companion object {
        const val LOCAL_HOST = "127.0.0.1"

        /** Un messaggio è un datagramma WireGuard da 1 a 2048 byte (il server chiude con 1009 quelli più grandi). */
        const val MAX_MESSAGE = 2048
    }
}
