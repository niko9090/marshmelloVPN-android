package io.github.niko9090.marshmellovpn.core

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Come arrivano i pacchetti WireGuard al server: UDP verso l'endpoint pubblico, UDP verso quello di casa, o via HTTPS. */
enum class LinkMode {
    /** WireGuard in UDP verso l'endpoint pubblico (`Endpoint`). */
    Public,

    /** WireGuard in UDP verso l'endpoint di casa (`LanEndpoint`), solo con la casa dimostrata o la stessa barra 24. */
    Lan,

    /** Il relay: i datagrammi WireGuard dentro un WebSocket su HTTPS, attraverso il ponte locale su 127.0.0.1. */
    Relay,
}

/**
 * Il relay in uso per il profilo da dare a GoBackend: la porta del ponte locale (l'endpoint del peer diventa
 * `127.0.0.1:porta`) e l'IPv4 da togliere dalle rotte del tunnel ([RelayPath.excludedIp]: il server del relay, o il
 * proxy se si passa da un proxy). Null se non si è trovato: allora le rotte restano quelle, ma con «tutto il traffico»
 * il relay non si prova ([LinkPolicy.relayUsable]).
 */
data class RelayRoute(val localPort: Int, val excludedIp: String?)

/**
 * L'ordine dei tentativi e la rete di sicurezza col collegamento di riserva via HTTPS (documento «VPN via HTTPS», regole
 * comuni a Windows e Android). Funzioni pure: le prove girano sulla JVM.
 *
 * - Fuori dalla rete del server: pubblico UDP → relay → casa UDP (solo con la stessa barra 24, regola della 1.0.2) → di
 *   nuovo dall'inizio. Dentro (casa dimostrata con [HomeProbe]): casa → pubblico → relay → di nuovo dall'inizio.
 * - Ogni tentativo senza handshake dura 20 s in UDP e 30 s col relay; dopo tre cambi a vuoto uno ogni 2 minuti
 *   (niente altalena per sempre, M-1.0.2-c).
 * - Il primo handshake rende «conosciuto» il modo: si resta lì finché la rete non cambia o il server non risponde da
 *   5 minuti; allora si sceglie di nuovo dall'inizio.
 * - Senza relay (server vecchio, vedi [serverWithoutRelay]) l'ordine resta quello della 1.0.2.
 * - Con le reti locali cambiate si ricomincia dal primo modo e il profilo si rimette su, anche nello stesso modo in UDP
 *   ([reapplyAfterNetworkChange]).
 */
object LinkPolicy {
    /** Un tentativo in UDP senza handshake (`SwitchTimeout`). */
    const val UDP_TIMEOUT_MS = VpnEndpointChoice.SWITCH_TIMEOUT_MS

    /** Un tentativo col relay senza handshake: c'è anche da aprire la connessione TLS e il WebSocket. */
    const val RELAY_TIMEOUT_MS = 30_000L

    /** Modo conosciuto ma nessun handshake da così tanto: il tunnel non risponde più (come «Server non raggiungibile»). */
    const val SILENCE_MS = 300_000L

    /** Quanto devono restare diverse le reti locali prima di scegliere di nuovo (`NetworkChangeDelay`), con ogni modo. */
    const val NETWORK_CHANGE_DELAY_MS = 6_000L

    /** Riapertura del WebSocket caduto: dopo 1, 2, 5 e poi 15 secondi al massimo. */
    private val RECONNECT_MS = longArrayOf(1_000, 2_000, 5_000, 15_000)

    /** Una connessione del ponte aperta almeno così a lungo è stata utile anche senza messaggi. */
    const val USEFUL_OPEN_MS = 30_000L

    /**
     * Dopo «server senza relay» (forse un proxy aziendale) con «sempre via HTTPS» si riprova dopo un'ora, o al cambio di
     * rete: lì il relay si riprende anche con l'UDP che funziona, e ogni prova spegne e riaccende il tunnel.
     */
    const val RELAY_RETRY_MS = 3_600_000L

    /**
     * La stessa attesa in automatico: 2 minuti. Lì il relay si prova solo quando WireGuard in UDP non risponde, cioè con
     * la VPN che comunque non va; restare un'ora solo in UDP dopo un 400 (un proxy, un server che si riavvia) voleva dire
     * un'ora senza VPN, e con un solo modo nell'ordine nessun cambio possibile.
     */
    const val RELAY_RETRY_AUTOMATIC_MS = EndpointPolicy.SLOW_TOGGLE_MS

    /** Ogni controllo delle statistiche parte almeno così dopo la scadenza del tentativo, per essere già oltre. */
    const val DEADLINE_SLACK_MS = 50L

    /**
     * L'ordine dei tentativi.
     *
     * @param inside casa dimostrata ([EndpointPolicy.choose]): si parte dall'endpoint di casa
     * @param hasLan il profilo ha `LanEndpoint`
     * @param lanHint l'endpoint di casa come ultimo tentativo ([EndpointPolicy.lanAsLastResort]): stessa barra 24 e casa
     *   non smentita dalla prova
     * @param relay il relay si può provare (indirizzo noto e server che non ha detto di non averlo)
     * @param alwaysRelay «Collegamento: sempre via HTTPS»: solo il relay, se si può
     */
    fun order(
        inside: Boolean,
        hasLan: Boolean,
        lanHint: Boolean,
        relay: Boolean,
        alwaysRelay: Boolean,
        udpFragile: Boolean = false,
    ): List<LinkMode> {
        if (alwaysRelay && relay) return listOf(LinkMode.Relay)
        // Rete dove l'UDP pubblico si aggancia e poi si zittisce ([udpSilenced]): si parte dal relay, poi il resto.
        if (udpFragile && relay && !inside) return buildList {
            add(LinkMode.Relay)
            add(LinkMode.Public)
            if (hasLan && lanHint) add(LinkMode.Lan)
        }
        return buildList {
            if (inside && hasLan) {
                add(LinkMode.Lan)
                add(LinkMode.Public)
                if (relay) add(LinkMode.Relay)
            } else {
                add(LinkMode.Public)
                if (relay) add(LinkMode.Relay)
                if (hasLan && lanHint) add(LinkMode.Lan)
            }
        }
    }

    /** Il tentativo dopo [current]; dopo l'ultimo di nuovo il primo, e il primo anche se [current] non c'è più. */
    fun next(current: LinkMode, order: List<LinkMode>): LinkMode {
        val i = order.indexOf(current)
        return if (i < 0) order.first() else order[(i + 1) % order.size]
    }

    /**
     * Il server ha appena detto di non avere il relay mentre era in uso: il tentativo che nell'ordine veniva dopo il relay
     * ([withRelay]), se c'è ancora in quello senza ([withoutRelay]); altrimenti il primo di quello senza.
     */
    fun afterRelayGone(withRelay: List<LinkMode>, withoutRelay: List<LinkMode>): LinkMode =
        next(LinkMode.Relay, withRelay).takeIf { it != LinkMode.Relay && it in withoutRelay } ?: withoutRelay.first()

    /** Quanto dura un tentativo senza handshake, dopo [togglesWithoutHandshake] cambi di fila senza risposta. */
    fun attemptTimeout(mode: LinkMode, togglesWithoutHandshake: Int): Long = when {
        togglesWithoutHandshake >= EndpointPolicy.FAST_TOGGLES -> EndpointPolicy.SLOW_TOGGLE_MS
        mode == LinkMode.Relay -> RELAY_TIMEOUT_MS
        else -> UDP_TIMEOUT_MS
    }

    /**
     * Rete di sicurezza: nessun handshake con il modo in uso entro il suo tempo, quindi si passa a [next]. Senza
     * keepalive l'handshake non arriva da solo e il silenzio non vuol dire niente; con un solo modo possibile non c'è
     * dove andare (il relay da solo si ricollega da sé).
     */
    fun shouldAdvance(
        mode: LinkMode,
        order: List<LinkMode>,
        handshakeSeen: Boolean,
        sinceAppliedMs: Long,
        keepalive: Boolean,
        togglesWithoutHandshake: Int,
    ): Boolean = !handshakeSeen && keepalive && order != listOf(mode) && sinceAppliedMs >= attemptTimeout(mode, togglesWithoutHandshake)

    /**
     * Il modo era conosciuto (c'è stato un handshake dopo l'ultimo cambio) ma il server non risponde da 5 minuti: si
     * sceglie di nuovo dall'inizio. Con il keepalive WireGuard rinnova l'handshake ogni 2 minuti circa.
     */
    fun shouldStartOver(handshakeSeen: Boolean, sinceHandshakeMs: Long?, keepalive: Boolean): Boolean =
        handshakeSeen && keepalive && sinceHandshakeMs != null && sinceHandshakeMs >= SILENCE_MS

    /**
     * Quanto si ricorda una rete dove l'UDP pubblico «si aggancia e poi si zittisce» ([udpSilenced]): su quella rete si
     * parte dal relay per 12 ore (una giornata di lavoro), poi si riprova l'UDP.
     */
    const val FRAGILE_MS = 12 * 3_600_000L

    /**
     * Il server non risponde da 5 minuti ([shouldStartOver]) mentre si era in UDP pubblico, dopo un handshake riuscito:
     * è il segno di una rete (il Wi-Fi di un'azienda) che lascia passare l'handshake di WireGuard e poi lo blocca. Lì
     * ricominciare dall'UDP vuol dire un altro handshake e altri 5 minuti muti, per sempre, senza mai arrivare al relay
     * (registro del 16-22/12 sul Wi-Fi del lavoro). Solo con una rete locale (Wi-Fi o cavo: [hasLocalNetwork]): sui
     * dati mobili un silenzio è di solito il campo che manca.
     */
    fun udpSilenced(startOver: Boolean, current: LinkMode, hasLocalNetwork: Boolean): Boolean =
        startOver && current == LinkMode.Public && hasLocalNetwork

    /** La rete segnata da [udpSilenced] alle [markedAt] vale ancora adesso ([now]). */
    fun stillFragile(markedAt: Long?, now: Long): Boolean = markedAt != null && now - markedAt < FRAGILE_MS

    /** Quanto aspettare dopo un cambio delle reti locali prima di decidere: [NETWORK_CHANGE_DELAY_MS] con qualsiasi modo. */
    @Suppress("UNUSED_PARAMETER")
    fun networkDelay(mode: LinkMode): Long = NETWORK_CHANGE_DELAY_MS

    /**
     * Reti locali cambiate davvero: si ricomincia dal primo modo ([first]) e il profilo si rimette su (1,5 s di VPN
     * spenta, come nella 1.0.2), anche se è lo stesso modo UDP già in uso. Solo un handshake nuovo dice se la rete nuova
     * lascia passare WireGuard: dal 5G al Wi-Fi di un'azienda che lo blocca, senza rimettere su il profilo nessun
     * handshake parte prima del rinnovo e il blocco si scoprirebbe solo dopo i 5 minuti; così invece l'handshake non
     * arriva entro 20 s e si passa al relay. Relay → relay («sempre via HTTPS»): il ponte si ricollega da solo, salvo
     * [relayPathChanged] (un proxy o un IPv4 diversi sulla rete nuova: cambiano le rotte o il ponte).
     */
    fun reapplyAfterNetworkChange(current: LinkMode, first: LinkMode, relayPathChanged: Boolean): Boolean =
        !(current == LinkMode.Relay && first == LinkMode.Relay && !relayPathChanged)

    /**
     * Il server non ha risposto al relay: 404, oppure 400 o 426 all'upgrade. Può essere un server vecchio o un proxy
     * aziendale: il relay non si prova per un po' o fino al cambio di rete ([relayAvailable]). Gli altri codici (429
     * occupato, 503 VPN spenta, 502 di Caddy) e gli errori di rete o TLS sono tentativi falliti come gli altri.
     */
    fun serverWithoutRelay(httpCode: Int): Boolean = httpCode == 404 || httpCode == 400 || httpCode == 426

    /**
     * Il relay si può provare: il server non ha risposto 404/400/426 ([unsupportedAt]), o è passato [retryMs] (2 minuti, o
     * un'ora con «sempre via HTTPS» e l'UDP che risponde: [relayRetryMs]).
     */
    fun relayAvailable(unsupportedAt: Long?, now: Long, retryMs: Long = RELAY_RETRY_MS): Boolean =
        unsupportedAt == null || now - unsupportedAt >= retryMs

    /**
     * Quanto resta escluso il relay dopo un 404/400/426. Un'ora ([RELAY_RETRY_MS]) solo con «sempre via HTTPS» e il tunnel
     * UDP che risponde ([udpAnswers]): lì ogni prova spegnerebbe un tunnel che va. Altrimenti 2 minuti
     * ([RELAY_RETRY_AUTOMATIC_MS]): in automatico, o con «sempre via HTTPS» e l'UDP muto (come al lavoro), la VPN di fatto
     * è giù e restare un'ora senza relay vuol dire un'ora senza VPN. Uguale su Windows.
     */
    fun relayRetryMs(alwaysRelay: Boolean, udpAnswers: Boolean): Long =
        if (alwaysRelay && udpAnswers) RELAY_RETRY_MS else RELAY_RETRY_AUTOMATIC_MS

    /**
     * Il tunnel UDP risponde: il modo in uso non è il relay, c'è stato un handshake dopo l'ultimo cambio ([handshakeSeen])
     * ed è di meno di [SILENCE_MS] fa ([sinceHandshakeMs]).
     */
    fun udpAnswers(mode: LinkMode, handshakeSeen: Boolean, sinceHandshakeMs: Long?): Boolean =
        mode != LinkMode.Relay && handshakeSeen && sinceHandshakeMs != null && sinceHandshakeMs < SILENCE_MS

    /**
     * Fra quanto guardare di nuovo le statistiche: il passo normale [intervalMs] (2 s con l'app davanti, 15 s dietro), ma
     * non oltre la scadenza del tentativo in corso senza handshake ([untilDeadlineMs], null se non c'è). Così il cambio di
     * modo parte allo scadere dei 20 s (30 col relay) anche con l'app dietro, e non al giro dopo (30 s, o 45). Una
     * scadenza già passata (un solo modo, niente da cambiare) non accorcia niente.
     */
    fun pollDelay(intervalMs: Long, untilDeadlineMs: Long?): Long =
        if (untilDeadlineMs == null || untilDeadlineMs <= 0) intervalMs else minOf(untilDeadlineMs + DEADLINE_SLACK_MS, intervalMs)

    /**
     * Il 404/400/426 era arrivato su altre reti locali ([refusedOn], chiave delle reti come nella 1.0.2): si dimentica
     * anche se il cambio di rete è avvenuto con la VPN spenta o in errore (si controlla all'accensione).
     */
    fun forgetRefusal(refusedOn: String?, currentNetworks: String): Boolean = refusedOn != null && refusedOn != currentNetworks

    /**
     * «Sempre via HTTPS» col relay di nuovo disponibile (per esempio dopo l'ora di esclusione) ma in UDP, anche con un
     * handshake: si torna al relay. Al più un tentativo ogni [EndpointPolicy.SLOW_TOGGLE_MS] dall'ultimo verso il relay
     * ([sinceRelayTryMs], null se mai), così un relay saltato (tutto il traffico senza IPv4) non riempie il registro.
     */
    fun backToRelay(alwaysRelay: Boolean, relayAvailable: Boolean, mode: LinkMode, sinceRelayTryMs: Long?): Boolean =
        alwaysRelay && relayAvailable && mode != LinkMode.Relay && (sinceRelayTryMs == null || sinceRelayTryMs >= EndpointPolicy.SLOW_TOGGLE_MS)

    /** L'attesa prima di riaprire il WebSocket dopo [failures] cadute o tentativi falliti di fila (0 = la prima). */
    fun reconnectDelay(failures: Int): Long = RECONNECT_MS[failures.coerceIn(0, RECONNECT_MS.size - 1)]

    /**
     * Una connessione del ponte è stata utile (e l'attesa riparte da 1 s) se ha portato almeno un messaggio binario dal
     * server o è rimasta aperta [USEFUL_OPEN_MS]. Un firewall che lascia passare TLS e upgrade e poi taglia non lo è:
     * l'attesa continua a crescere (1, 2, 5, 15 s) invece di riaprire ogni secondo per sempre.
     */
    fun usefulConnection(receivedBinary: Boolean, openMs: Long): Boolean = receivedBinary || openMs >= USEFUL_OPEN_MS

    /**
     * Il relay si può provare con queste reti del tunnel. Con un IPv4 da togliere dalle rotte ([excludedIp], il server
     * del relay o il proxy) sì: [AllowedIps.without] lo toglie da qualsiasi rete che lo contiene. Senza, no se le reti
     * coprono tutto IPv4 (0.0.0.0/0, oppure 0.0.0.0/1 e 128.0.0.0/1…) o contengono l'IPv4 noto del relay ([relayIp]):
     * la connessione del relay entrerebbe nel tunnel stesso. Altrimenti il server è già fuori: si prova anche col nome.
     */
    fun relayUsable(allowedIps: List<String>, excludedIp: String?, relayIp: String?): Boolean = when {
        excludedIp != null -> true
        AllowedIps.coversAll(allowedIps) -> false
        relayIp != null && AllowedIps.contains(allowedIps, relayIp) -> false
        else -> true
    }
}

/** Le reti del tunnel senza un indirizzo (il server del relay con «tutto il traffico»). */
object AllowedIps {
    /**
     * [cidrs] senza [ip]: ogni rete che lo contiene diventa il suo complemento (per 0.0.0.0/0 sono 32 reti), le altre
     * restano. GoBackend ricava le rotte da `AllowedIPs`: così la connessione del relay non entra nel tunnel stesso.
     * Se [ip] non è un IPv4 non cambia niente.
     */
    fun without(cidrs: List<String>, ip: String): List<String> {
        val target = IpText.parseIpv4(ip)?.let { toLong(it) } ?: return cidrs
        val out = mutableListOf<String>()
        for (text in cidrs) {
            val cidr = WireGuardConfig.parseCidr(text)
            if (cidr == null || !contains(cidr, target)) {
                out += text
                continue
            }
            // Per ogni bit dopo il prefisso: la metà che non contiene [ip].
            for (prefix in cidr.prefix + 1..32) {
                val bit = 1L shl (32 - prefix)
                val sibling = (target xor bit) and mask(prefix)
                out += "${format(sibling)}/$prefix"
            }
        }
        return out
    }

    /** Le reti IPv4 di [cidrs], messe insieme, coprono tutto IPv4 (IPv6 e testi non validi non contano). */
    fun coversAll(cidrs: List<String>): Boolean {
        val ranges = cidrs.mapNotNull { WireGuardConfig.parseCidr(it) }
            .mapNotNull { c -> IpText.parseIpv4(c.ip)?.let { b -> toLong(b) and mask(c.prefix) to c.prefix } }
            .map { (start, prefix) -> start to start + (1L shl (32 - prefix)) - 1 }
            .sortedBy { it.first }
        var next = 0L
        for ((start, end) in ranges) {
            if (start > next) return false
            if (end + 1 > next) next = end + 1
            if (next > MAX_IPV4) return true
        }
        return next > MAX_IPV4
    }

    /** Una delle reti IPv4 di [cidrs] contiene [ip]. */
    fun contains(cidrs: List<String>, ip: String): Boolean {
        val target = IpText.parseIpv4(ip)?.let { toLong(it) } ?: return false
        return cidrs.mapNotNull { WireGuardConfig.parseCidr(it) }.any { IpText.parseIpv4(it.ip) != null && contains(it, target) }
    }

    private const val MAX_IPV4 = 0xFFFFFFFFL

    private fun contains(cidr: Cidr, ip: Long): Boolean {
        val m = mask(cidr.prefix)
        return (toLong(IpText.parseIpv4(cidr.ip)!!) and m) == (ip and m)
    }

    private fun mask(prefix: Int): Long = if (prefix == 0) 0L else (0xFFFFFFFFL shl (32 - prefix)) and 0xFFFFFFFFL

    private fun toLong(b: IntArray): Long = b.fold(0L) { acc, x -> (acc shl 8) or x.toLong() }

    private fun format(v: Long): String = "${(v shr 24) and 255}.${(v shr 16) and 255}.${(v shr 8) and 255}.${v and 255}"
}

/** Le righe del registro sul collegamento (logcat, etichetta «marshmelloVPN»). */
object LinkText {
    const val SILENCE = "Il server non risponde da 5 minuti: scelgo di nuovo il collegamento dall'inizio."
    const val NETWORK_CHANGED = "La rete è cambiata: scelgo di nuovo il collegamento dall'inizio."
    const val UDP_FRAGILE = "Su questa rete WireGuard in UDP si aggancia e poi resta muto: passo via HTTPS, e su questa " +
        "rete parto da lì per 12 ore."

    /** Il server pubblica un altro indirizzo nella sua rete ([ServerLan]): la prova di casa si rifà con quello. */
    fun serverMoved(lanEndpoint: String): String =
        "Il server ha un nuovo indirizzo nella sua rete ($lanEndpoint): scelgo di nuovo il collegamento dall'inizio."

    /** La riconferma ([Reconfirm]) ha salvato un profilo che cambia il tunnel, di solito un altro indirizzo del telefono. */
    fun profileChanged(address: String): String =
        "Il profilo della VPN è cambiato sul server (indirizzo $address): rimetto su il tunnel nello stesso modo."

    /**
     * Le chiavi pubbliche in uso, accorciate ([keyPrint]): si confrontano con i peer del server. Non sono segrete, e
     * l'inizio basta a riconoscerle.
     */
    fun keys(phonePublicKey: String?, serverPublicKey: String): String =
        "Chiavi pubbliche in uso: telefono ${keyPrint(phonePublicKey)}, server ${keyPrint(serverPublicKey)}."

    /** I primi [KEY_PRINT] caratteri di una chiave pubblica valida, seguiti da «…»; altrimenti «non valida». */
    fun keyPrint(publicKey: String?): String =
        if (WireGuardKeys.isValidKey(publicKey)) publicKey!!.take(KEY_PRINT) + "…" else "non valida"

    const val KEY_PRINT = 6

    /** Il tentativo sull'endpoint di casa si salta: la prova di casa, fatta su queste reti, non ha risposto. */
    const val NOT_HOME = "Stessa rete di casa nei numeri, ma il server di casa non risponde: niente endpoint di casa."
    const val RELAY_SKIPPED = "Le reti del tunnel prenderebbero anche il collegamento via HTTPS e non so l'IPv4 del suo " +
        "server (o del proxy): per questo tentativo niente collegamento via HTTPS."

    /** Il server (o un proxy in mezzo) ha risposto 404, 400 o 426 al relay: non si afferma che il server è vecchio. */
    fun noRelay(httpCode: Int): String =
        "Il server non ha risposto al collegamento via HTTPS (HTTP $httpCode): se non è aggiornato, va aggiornato."

    /** La chiave `Relay` del profilo non è valida: si ignora (vale la regola dopo, [RelayUrl.choose]). */
    fun invalidRelayKey(key: String): String = "La chiave Relay del profilo non è un indirizzo wss:// ($key): la ignoro."

    /** Il modo in uso, al primo handshake. */
    fun up(mode: LinkMode, alwaysRelay: Boolean): String = when (mode) {
        LinkMode.Public -> "Tunnel acceso (UDP, endpoint pubblico)"
        LinkMode.Lan -> "Tunnel acceso (UDP, endpoint di casa)"
        LinkMode.Relay ->
            if (alwaysRelay) "Tunnel acceso (via HTTPS: «sempre via HTTPS» nelle impostazioni)"
            else "Tunnel acceso (via HTTPS: la rete blocca WireGuard)"
    }

    /** Il nome di un modo nelle righe del registro. */
    fun name(mode: LinkMode): String = when (mode) {
        LinkMode.Public -> "UDP pubblico"
        LinkMode.Lan -> "UDP di casa"
        LinkMode.Relay -> "via HTTPS"
    }

    /** All'accensione: l'ordine dei tentativi e, se manca, perché il collegamento via HTTPS non c'è. */
    fun plan(order: List<LinkMode>, exit: Boolean, relayUrl: String?, relayRefusedCode: Int?): String = buildString {
        append("Accendo la VPN. Tentativi: ").append(order.joinToString(" → ") { name(it) })
        append(". Uscita da casa ").append(if (exit) "accesa" else "spenta").append('.')
        when {
            relayUrl == null -> append(" Nessun indirizzo per il collegamento via HTTPS.")
            relayRefusedCode != null -> append(" Via HTTPS escluso per ora: il server ha risposto HTTP $relayRefusedCode.")
        }
    }

    /**
     * Nessuna risposta col modo in uso da [seconds] secondi e nessun altro modo da provare: si resta lì (una riga per
     * tentativo), e si dice perché manca il collegamento via HTTPS.
     */
    fun nothingElse(mode: LinkMode, seconds: Long, relayUrl: String?, relayRefusedCode: Int?): String =
        "Nessuna risposta (${name(mode)}) da $seconds s e nessun altro collegamento da provare" + when {
            mode == LinkMode.Relay -> ": il collegamento via HTTPS si riapre da solo."
            relayUrl == null -> ": manca l'indirizzo del collegamento via HTTPS."
            relayRefusedCode != null -> ": via HTTPS escluso per ora (il server ha risposto HTTP $relayRefusedCode)."
            else -> "."
        }

    /** Un cambio di profilo (modo, rete, uscita) non riuscito. */
    fun switchFailed(error: String): String = "Cambio del collegamento non riuscito: $error"

    /** L'indirizzo trovato per il nome del server e da dove viene: «rete», «DNS-over-HTTPS» o «IP salvato». */
    fun address(host: String, found: FoundAddress): String = "Indirizzo di $host: ${found.ip} (fonte: ${found.source.text})."

    /** Il nome del server non si trova da nessuna parte: la VPN resta accesa. [relay]: intanto si prova via HTTPS. */
    fun addressMissing(host: String, relay: Boolean): String =
        "Non trovo l'indirizzo di $host (né dalla rete, né col DNS-over-HTTPS, né salvato): " +
            (if (relay) "intanto provo via HTTPS" else "la VPN resta accesa in attesa") + "; riprovo ogni 30 s e a ogni cambio di rete."

    /** La VPN è caduta da sola. */
    fun lost(text: String, retry: Boolean): String = "La VPN è giù: $text" + if (retry) " La riaccendo da sola finché non premi «Scollega»." else ""

    /**
     * Quando arriva il prossimo tentativo: «Riprovo fra 5 minuti (alle 14:36).», con l'ora vera ([at] nel fuso [zone]).
     * Sotto il minuto in secondi.
     */
    fun retryIn(delayMs: Long, at: Instant, zone: ZoneId): String {
        val seconds = ((delayMs + 999) / 1_000).coerceAtLeast(1)
        val wait = if (seconds < 60) {
            if (seconds == 1L) "1 secondo" else "$seconds secondi"
        } else {
            val minutes = (seconds + 30) / 60
            if (minutes == 1L) "1 minuto" else "$minutes minuti"
        }
        return "Riprovo fra $wait (alle ${CLOCK.format(at.atZone(zone))})."
    }

    private val CLOCK: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    /** Un nuovo tentativo che comincia, e perché. */
    fun retrying(cause: RetryCause): String = "Nuovo tentativo di accendere la VPN (${cause.text})."

    /** Un errore non previsto in un ciclo del tunnel: si scrive e si va avanti. */
    fun unexpected(e: Throwable): String = "Errore imprevisto nel tunnel (${e.javaClass.simpleName}): continuo."

    /** Il servizio VPN chiuso da Android col permesso ancora nostro e nessun'altra VPN: non è una scelta dell'utente. */
    const val CLOSED_BY_ANDROID = "Android ha chiuso la VPN (il permesso è ancora di marshmelloVPN)."

    /** La chiave c'è ma il Keystore di Android adesso non la legge: si riprova. */
    const val KEY_UNREADABLE = "La chiave della VPN adesso non si legge (il sistema di sicurezza di Android non risponde)."

    /** Il profilo da un file .conf senza PersistentKeepalive: per capire se il server risponde serve un keepalive. */
    fun keepaliveAdded(seconds: Int): String =
        "Il profilo non ha PersistentKeepalive: uso $seconds secondi per capire se il server risponde (il file non cambia)."

    /** L'accensione non è riuscita. */
    fun notStarted(error: String): String = "La VPN non si accende: $error"

    /** Spenta da noi: dall'utente («Scollega») o dall'app (importazione, cambio di account). */
    fun stopped(byUser: Boolean): String = if (byUser) "VPN spenta dall'utente." else "VPN spenta dall'app (per rimetterla su con un altro profilo)."

    const val RETRY = "Nuovo tentativo di accendere la VPN."
    const val LATE_CLOSE = "Il servizio VPN di prima si è chiuso in ritardo e ha spento il tunnel: lo rimetto su."

    /** Un tentativo che comincia. */
    fun trying(mode: LinkMode, relayUrl: String?): String = when (mode) {
        LinkMode.Public -> "Provo WireGuard in UDP (endpoint pubblico)"
        LinkMode.Lan -> "Provo WireGuard in UDP (endpoint di casa)"
        LinkMode.Relay -> "Provo via HTTPS ($relayUrl)"
    }
}
