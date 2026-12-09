package io.github.niko9090.marshmellovpn.core

/**
 * Il ponte locale fra WireGuard e il relay (documento «VPN via HTTPS», ponte locale): un socket UDP su 127.0.0.1 a
 * porta libera, che diventa l'endpoint del peer WireGuard. I datagrammi che WireGuard manda al ponte diventano messaggi
 * binari del WebSocket; i messaggi diventano datagrammi verso l'indirizzo da cui WireGuard ha scritto l'ultima volta.
 * Contano solo i datagrammi con l'aspetto di WireGuard ([looksLikeWireGuard]): un'altra app che scrive sulla porta non
 * dirotta le risposte.
 *
 * È un'interfaccia perché le regole di [RelaySwitch] si provano con un ponte finto; quello vero è [WebSocketRelayBridge].
 */
interface RelayBridge {
    /** Apre il socket UDP su 127.0.0.1 (una volta sola) e restituisce la sua porta. Il WebSocket non parte ancora. */
    fun open(): Int

    /** Collega il WebSocket, e lo ricollega se cade, finché non si chiude il ponte. Più chiamate valgono come una. */
    fun connect()

    /**
     * La rete è cambiata: il WebSocket di prima è probabilmente morto, ma il ping se ne accorgerebbe solo dopo 20-40 s.
     * Lo chiude e ne apre subito uno nuovo, con l'attesa azzerata. Niente se non è collegato ([connect]) o è chiuso.
     */
    fun reconnect()

    /** Chiude il WebSocket e il socket UDP; il ponte non si usa più. */
    fun close()

    /**
     * Cosa racconta il ponte (dai thread di OkHttp e del ponte). Aperture e cadute si raccontano solo all'inizio di una
     * serie: dopo una connessione inutile ([LinkPolicy.usefulConnection]) le successive tacciono finché una non serve
     * davvero, così un firewall che taglia ogni connessione non riempie il registro.
     */
    interface Listener {
        /** Il WebSocket è aperto (o, dopo una serie di connessioni inutili, ha portato il primo messaggio). */
        fun onConnected() {}

        /** Il server non ha risposto al relay (404, 400 o 426 all'upgrade, [LinkPolicy.serverWithoutRelay]): il ponte non riprova. */
        fun onUnsupported(httpCode: Int) {}

        /** Il WebSocket è caduto o non si è aperto, o un errore inatteso nel ponte: riprova da solo dopo [LinkPolicy.reconnectDelay]. */
        fun onProblem(reason: String) {}

        /** Guasto grave nel ponte (per esempio memoria finita): si è chiuso da solo e non serve più; il tentativo cade. */
        fun onBroken(reason: String) {}
    }

    companion object {
        const val LOCAL_HOST = "127.0.0.1"

        /** Un messaggio è un datagramma WireGuard da 1 a 2048 byte (il server chiude con 1009 quelli più grandi). */
        const val MAX_MESSAGE = 2048

        /** Il messaggio WireGuard più corto: un pacchetto di dati vuoto (keepalive), 16 byte di intestazione e 16 di tag. */
        const val MIN_WIREGUARD = 32

        /**
         * Il datagramma ha l'aspetto di WireGuard: almeno [MIN_WIREGUARD] byte, primo byte il tipo (1 handshake, 2
         * risposta, 3 cookie, 4 dati) e i tre byte dopo a zero.
         */
        fun looksLikeWireGuard(data: ByteArray, length: Int): Boolean =
            length >= MIN_WIREGUARD && length <= data.size && data[0] in 1..4 && data[1] == 0.toByte() && data[2] == 0.toByte() && data[3] == 0.toByte()
    }
}
