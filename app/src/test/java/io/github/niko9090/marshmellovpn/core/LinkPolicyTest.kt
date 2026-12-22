package io.github.niko9090.marshmellovpn.core

import io.github.niko9090.marshmellovpn.core.LinkMode.Lan
import io.github.niko9090.marshmellovpn.core.LinkMode.Public
import io.github.niko9090.marshmellovpn.core.LinkMode.Relay
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * L'ordine dei tentativi col collegamento di riserva via HTTPS (documento «VPN via HTTPS», regole comuni): 20 s in UDP,
 * 30 s col relay, il modo «conosciuto» dopo il primo handshake, di nuovo dall'inizio dopo 5 minuti di silenzio o quando
 * la rete cambia. Senza relay l'ordine resta quello della 1.0.2.
 */
class LinkPolicyTest {
    private fun order(inside: Boolean = false, hasLan: Boolean = true, hint: Boolean = true, relay: Boolean = true, always: Boolean = false) =
        LinkPolicy.order(inside = inside, hasLan = hasLan, lanHint = hint, relay = relay, alwaysRelay = always)

    @Test
    fun `fuori dalla rete del server - pubblico, relay, casa`() {
        assertEquals(listOf(Public, Relay, Lan), order())
        // La casa solo con la stessa barra 24 (da un'altra rete l'IP di casa non risponde: regola della 1.0.2).
        assertEquals(listOf(Public, Relay), order(hint = false))
        assertEquals(listOf(Public, Relay), order(hasLan = false))
    }

    @Test
    fun `dentro la rete del server - casa, pubblico, relay`() {
        assertEquals(listOf(Lan, Public, Relay), order(inside = true))
        // «Dentro» vuol dire casa dimostrata: senza endpoint di casa non si può.
        assertEquals(listOf(Public, Relay), order(inside = true, hasLan = false, hint = false))
    }

    @Test
    fun `senza relay l'ordine di oggi`() {
        assertEquals(listOf(Public, Lan), order(relay = false))
        assertEquals(listOf(Public), order(relay = false, hint = false))
        assertEquals(listOf(Lan, Public), order(inside = true, relay = false))
    }

    @Test
    fun `sempre via HTTPS - subito il relay, se c'è`() {
        assertEquals(listOf(Relay), order(always = true))
        assertEquals(listOf(Relay), order(inside = true, always = true))
        // Server senza relay: si torna all'ordine automatico.
        assertEquals(listOf(Public, Lan), order(relay = false, always = true))
    }

    @Test
    fun `il prossimo tentativo e poi di nuovo dall'inizio`() {
        val out = order()
        assertEquals(Relay, LinkPolicy.next(Public, out))
        assertEquals(Lan, LinkPolicy.next(Relay, out))
        assertEquals(Public, LinkPolicy.next(Lan, out))
        val inside = order(inside = true)
        assertEquals(Public, LinkPolicy.next(Lan, inside))
        assertEquals(Relay, LinkPolicy.next(Public, inside))
        assertEquals(Lan, LinkPolicy.next(Relay, inside))
        // Un modo che non c'è più (per esempio il relay di un server che non lo ha): si riparte dal primo.
        assertEquals(Public, LinkPolicy.next(Relay, order(relay = false)))
        assertEquals(Public, LinkPolicy.next(Lan, order(hint = false, relay = false)))
    }

    @Test
    fun `server senza relay mentre il relay è in uso - il tentativo dopo, senza relay`() {
        // Fuori casa: dopo il relay viene la casa (con la stessa barra 24), altrimenti di nuovo il pubblico.
        assertEquals(Lan, LinkPolicy.afterRelayGone(order(), order(relay = false)))
        assertEquals(Public, LinkPolicy.afterRelayGone(order(hint = false), order(hint = false, relay = false)))
        // Dentro casa: dopo il relay di nuovo la casa.
        assertEquals(Lan, LinkPolicy.afterRelayGone(order(inside = true), order(inside = true, relay = false)))
        // «Sempre via HTTPS»: l'ordine automatico dall'inizio.
        assertEquals(Public, LinkPolicy.afterRelayGone(order(always = true), order(always = true, relay = false)))
    }

    @Test
    fun `20 secondi in UDP, 30 col relay, 2 minuti dopo tre cambi a vuoto`() {
        assertEquals(20_000L, LinkPolicy.attemptTimeout(Public, 0))
        assertEquals(20_000L, LinkPolicy.attemptTimeout(Lan, 2))
        assertEquals(30_000L, LinkPolicy.attemptTimeout(Relay, 0))
        assertEquals(30_000L, LinkPolicy.attemptTimeout(Relay, 2))
        assertEquals(120_000L, LinkPolicy.attemptTimeout(Public, 3))
        assertEquals(120_000L, LinkPolicy.attemptTimeout(Relay, 5))
    }

    private fun advance(
        mode: LinkMode = Public,
        order: List<LinkMode> = order(),
        seen: Boolean = false,
        since: Long = 20_000,
        keepalive: Boolean = true,
        toggles: Int = 0,
    ) = LinkPolicy.shouldAdvance(mode, order, seen, since, keepalive, toggles)

    @Test
    fun `rete di sicurezza - si passa al prossimo modo senza handshake`() {
        assertTrue(advance())
        assertFalse(advance(since = 19_999))
        assertFalse(advance(seen = true))
        // Senza keepalive l'handshake non arriva da solo: lì il silenzio non vuol dire niente.
        assertFalse(advance(keepalive = false))
        // Il relay ha 30 secondi.
        assertFalse(advance(mode = Relay, since = 29_999))
        assertTrue(advance(mode = Relay, since = 30_000))
        // Dopo tre cambi a vuoto uno ogni 2 minuti.
        assertFalse(advance(toggles = 3, since = 119_999))
        assertTrue(advance(toggles = 3, since = 120_000))
    }

    @Test
    fun `rete di sicurezza - con un solo modo non si cambia`() {
        assertFalse(advance(order = listOf(Public)))
        assertFalse(advance(mode = Relay, order = listOf(Relay), since = 60_000))
        // Il modo in uso non è più nell'ordine (per esempio «sempre via HTTPS» appena scelto): si cambia.
        assertTrue(advance(mode = Public, order = listOf(Relay)))
    }

    @Test
    fun `senza relay - come la rete di sicurezza della 1_0_2`() {
        // Dal pubblico verso casa solo con la stessa barra 24 e l'endpoint di casa nel profilo.
        assertTrue(advance(mode = Public, order = order(relay = false)))
        assertFalse(advance(mode = Public, order = order(relay = false, hint = false)))
        assertFalse(advance(mode = Public, order = order(relay = false, hasLan = false, hint = false)))
        // Da casa verso il pubblico sempre.
        assertTrue(advance(mode = Lan, order = order(relay = false, hint = false)))
        assertEquals(Public, LinkPolicy.next(Lan, order(relay = false, hint = false)))
    }

    @Test
    fun `modo conosciuto - si sceglie di nuovo dopo 5 minuti senza handshake`() {
        assertFalse(LinkPolicy.shouldStartOver(handshakeSeen = true, sinceHandshakeMs = 299_999, keepalive = true))
        assertTrue(LinkPolicy.shouldStartOver(handshakeSeen = true, sinceHandshakeMs = 300_000, keepalive = true))
        // Non ancora conosciuto: decide la rete di sicurezza.
        assertFalse(LinkPolicy.shouldStartOver(handshakeSeen = false, sinceHandshakeMs = 600_000, keepalive = true))
        assertFalse(LinkPolicy.shouldStartOver(handshakeSeen = true, sinceHandshakeMs = null, keepalive = true))
        assertFalse(LinkPolicy.shouldStartOver(handshakeSeen = true, sinceHandshakeMs = 600_000, keepalive = false))
    }

    @Test
    fun `rete cambiata - 6 secondi col relay, poi di nuovo dall'UDP`() {
        // 6 s (NetworkChangeDelay del documento) con qualsiasi modo.
        assertEquals(6_000L, LinkPolicy.networkDelay(Relay))
        assertEquals(6_000L, LinkPolicy.networkDelay(Public))
        assertEquals(6_000L, LinkPolicy.networkDelay(Lan))
        // Si ricomincia dal primo modo e il profilo si rimette su: dal relay all'UDP, fra casa e pubblico…
        assertTrue(LinkPolicy.reapplyAfterNetworkChange(current = Relay, first = Public, relayPathChanged = false))
        assertTrue(LinkPolicy.reapplyAfterNetworkChange(current = Lan, first = Public, relayPathChanged = false))
        assertTrue(LinkPolicy.reapplyAfterNetworkChange(current = Public, first = Lan, relayPathChanged = false))
        assertTrue(LinkPolicy.reapplyAfterNetworkChange(current = Public, first = Relay, relayPathChanged = false))
        // …e anche con lo stesso modo in UDP: dal 5G al Wi-Fi di un'azienda che blocca WireGuard solo un handshake nuovo
        // lo scopre (entro 20 s, poi il relay), senza aspettare i 5 minuti di silenzio.
        assertTrue(LinkPolicy.reapplyAfterNetworkChange(current = Public, first = Public, relayPathChanged = false))
        assertTrue(LinkPolicy.reapplyAfterNetworkChange(current = Lan, first = Lan, relayPathChanged = false))
        // Relay → relay («sempre via HTTPS»): il ponte si ricollega da solo, salvo un'altra strada (proxy o IPv4 nuovi).
        assertFalse(LinkPolicy.reapplyAfterNetworkChange(current = Relay, first = Relay, relayPathChanged = false))
        assertTrue(LinkPolicy.reapplyAfterNetworkChange(current = Relay, first = Relay, relayPathChanged = true))
    }

    @Test
    fun `server senza relay - vale un'ora, poi si riprova`() {
        val t = 1_000_000L
        assertTrue(LinkPolicy.relayAvailable(unsupportedAt = null, now = t))
        assertFalse(LinkPolicy.relayAvailable(unsupportedAt = t, now = t))
        assertFalse(LinkPolicy.relayAvailable(unsupportedAt = t, now = t + 3_599_999))
        // Può essere stato un proxy aziendale: dopo un'ora si riprova.
        assertTrue(LinkPolicy.relayAvailable(unsupportedAt = t, now = t + 3_600_000))
    }

    @Test
    fun `server senza relay in automatico - si riprova dopo 2 minuti, con «sempre via HTTPS» dopo un'ora`() {
        // In automatico il relay si prova solo quando WireGuard in UDP non risponde: allora la VPN non va comunque, e un
        // solo 400 (un proxy, un server che si riavvia) non deve lasciare il telefono un'ora senza VPN.
        assertEquals(120_000, LinkPolicy.relayRetryMs(alwaysRelay = false, udpAnswers = false))
        assertEquals(120_000, LinkPolicy.relayRetryMs(alwaysRelay = false, udpAnswers = true))
        assertEquals(3_600_000, LinkPolicy.relayRetryMs(alwaysRelay = true, udpAnswers = true))
        val t = 1_000_000L
        val auto = LinkPolicy.relayRetryMs(alwaysRelay = false, udpAnswers = false)
        assertFalse(LinkPolicy.relayAvailable(unsupportedAt = t, now = t + 119_999, retryMs = auto))
        assertTrue(LinkPolicy.relayAvailable(unsupportedAt = t, now = t + 120_000, retryMs = auto))
    }

    @Test
    fun `UDP che non risponde e un 400 dal relay - in automatico non si resta solo in UDP per un'ora`() {
        // Com'era: dopo il 400 l'ordine restava [pubblico] per un'ora; con un solo modo non si cambia mai, e WireGuard
        // continuava a bussare in UDP a un server che non risponde (riprodotto nell'emulatore).
        val retry = LinkPolicy.relayRetryMs(alwaysRelay = false, udpAnswers = false)
        val refusedAt = 0L
        var t = 0L
        while (true) {
            val order = order(hasLan = false, relay = LinkPolicy.relayAvailable(refusedAt, t, retry))
            if (LinkPolicy.shouldAdvance(Public, order, false, t, keepalive = true, togglesWithoutHandshake = 3)) break
            t += 15_000
            assertTrue("ancora solo in UDP dopo $t ms", t <= 600_000)
        }
        assertEquals(120_000, t)
    }

    @Test
    fun `UDP che non risponde con l'app dietro - il relay parte allo scadere dei 20 secondi`() {
        // Con l'app dietro le statistiche si guardano ogni 15 s: senza la scadenza il cambio partiva al giro dei 30 s
        // (nell'emulatore 33,6 s dal tentativo in UDP).
        val order = listOf(Public, Relay)
        var t = 0L
        var checks = 0
        while (!LinkPolicy.shouldAdvance(Public, order, handshakeSeen = false, sinceAppliedMs = t, keepalive = true, togglesWithoutHandshake = 0)) {
            t += LinkPolicy.pollDelay(intervalMs = 15_000, untilDeadlineMs = LinkPolicy.attemptTimeout(Public, 0) - t)
            checks++
        }
        assertTrue("cambio dopo $t ms", t in 20_000..20_500)
        assertEquals(2, checks)
    }

    @Test
    fun `controlli - il passo normale senza una scadenza davanti`() {
        // Nessuna scadenza (handshake già visto, niente keepalive) o già passata (un solo modo, niente da cambiare).
        assertEquals(15_000, LinkPolicy.pollDelay(15_000, null))
        assertEquals(15_000, LinkPolicy.pollDelay(15_000, 0))
        assertEquals(15_000, LinkPolicy.pollDelay(15_000, -40_000))
        assertEquals(2_000, LinkPolicy.pollDelay(2_000, 60_000))
        // Scadenza vicina: si guarda subito dopo.
        assertTrue(LinkPolicy.pollDelay(15_000, 5_000) in 5_000..5_100)
    }

    @Test
    fun `ponte - l'attesa riparte da 1 secondo solo dopo una connessione utile`() {
        // Utile: almeno un messaggio binario dal server, oppure aperta da almeno 30 s.
        assertTrue(LinkPolicy.usefulConnection(receivedBinary = true, openMs = 100))
        assertTrue(LinkPolicy.usefulConnection(receivedBinary = false, openMs = 30_000))
        // Un firewall che lascia passare TLS e upgrade e poi taglia: non utile, l'attesa continua a crescere.
        assertFalse(LinkPolicy.usefulConnection(receivedBinary = false, openMs = 29_999))
        assertFalse(LinkPolicy.usefulConnection(receivedBinary = false, openMs = 0))
    }

    @Test
    fun `tutto il traffico senza un IPv4 da togliere dalle rotte - il relay si salta`() {
        // Con 0.0.0.0/0 la connessione del relay entrerebbe nel tunnel stesso.
        assertFalse(LinkPolicy.relayUsable(listOf("10.66.0.0/24", "0.0.0.0/0"), excludedIp = null, relayIp = null))
        assertTrue(LinkPolicy.relayUsable(listOf("10.66.0.0/24", "0.0.0.0/0"), excludedIp = "203.0.113.5", relayIp = null))
        // Anche con le due metà (0.0.0.0/1 e 128.0.0.0/1) o altre reti che insieme coprono tutto.
        assertFalse(LinkPolicy.relayUsable(listOf("0.0.0.0/1", "128.0.0.0/1"), excludedIp = null, relayIp = null))
        assertFalse(LinkPolicy.relayUsable(listOf("0.0.0.0/1", "128.0.0.0/2", "192.0.0.0/2"), excludedIp = null, relayIp = null))
        // Reti che contengono l'IPv4 noto del relay (per esempio la rete di casa nel tunnel).
        assertFalse(LinkPolicy.relayUsable(listOf("10.66.0.0/24", "192.168.1.0/24"), excludedIp = null, relayIp = "192.168.1.50"))
        // Senza «tutto il traffico» e senza il relay nelle reti: si prova anche col nome.
        assertTrue(LinkPolicy.relayUsable(listOf("10.66.0.0/24", "192.168.1.0/24"), excludedIp = null, relayIp = null))
        assertTrue(LinkPolicy.relayUsable(listOf("10.66.0.0/24", "192.168.1.0/24"), excludedIp = null, relayIp = "203.0.113.5"))
        assertTrue(LinkPolicy.relayUsable(listOf("0.0.0.0/1"), excludedIp = null, relayIp = "203.0.113.5"))
    }

    @Test
    fun `reti che coprono tutto IPv4`() {
        assertTrue(AllowedIps.coversAll(listOf("0.0.0.0/0")))
        assertTrue(AllowedIps.coversAll(listOf("128.0.0.0/1", "10.66.0.0/24", "0.0.0.0/1")))
        assertFalse(AllowedIps.coversAll(listOf("0.0.0.0/1")))
        assertFalse(AllowedIps.coversAll(listOf("0.0.0.0/1", "128.0.0.0/2", "224.0.0.0/3")))
        // IPv6 e testi non validi non contano.
        assertFalse(AllowedIps.coversAll(listOf("::/0", "non valido")))
        assertTrue(AllowedIps.contains(listOf("10.66.0.0/24", "192.168.1.0/24"), "192.168.1.50"))
        assertFalse(AllowedIps.contains(listOf("10.66.0.0/24"), "192.168.1.50"))
    }

    @Test
    fun `sempre via HTTPS - si torna al relay anche con un handshake in UDP`() {
        // Per esempio dopo l'ora di esclusione: il relay di nuovo disponibile, ma si era su UDP con handshake.
        assertTrue(LinkPolicy.backToRelay(alwaysRelay = true, relayAvailable = true, mode = Public, sinceRelayTryMs = null))
        assertTrue(LinkPolicy.backToRelay(alwaysRelay = true, relayAvailable = true, mode = Lan, sinceRelayTryMs = 120_000))
        // Non più di un tentativo ogni 2 minuti (il relay saltato con «tutto il traffico» non riempie il registro).
        assertFalse(LinkPolicy.backToRelay(alwaysRelay = true, relayAvailable = true, mode = Public, sinceRelayTryMs = 119_999))
        assertFalse(LinkPolicy.backToRelay(alwaysRelay = true, relayAvailable = true, mode = Relay, sinceRelayTryMs = null))
        assertFalse(LinkPolicy.backToRelay(alwaysRelay = true, relayAvailable = false, mode = Public, sinceRelayTryMs = null))
        assertFalse(LinkPolicy.backToRelay(alwaysRelay = false, relayAvailable = true, mode = Public, sinceRelayTryMs = null))
    }

    @Test
    fun `server senza relay - si dimentica anche se la rete è cambiata a VPN spenta`() {
        assertTrue(LinkPolicy.forgetRefusal(refusedOn = "wifi-ufficio", currentNetworks = "5g"))
        assertFalse(LinkPolicy.forgetRefusal(refusedOn = "wifi-ufficio", currentNetworks = "wifi-ufficio"))
        assertFalse(LinkPolicy.forgetRefusal(refusedOn = null, currentNetworks = "5g"))
    }

    @Test
    fun `server senza relay - 404, 400 o 426 all'upgrade`() {
        assertTrue(LinkPolicy.serverWithoutRelay(404))
        assertTrue(LinkPolicy.serverWithoutRelay(400))
        assertTrue(LinkPolicy.serverWithoutRelay(426))
        // Occupato, VPN spenta, Caddy senza rdpm-sync: tentativi falliti come gli altri.
        assertFalse(LinkPolicy.serverWithoutRelay(429))
        assertFalse(LinkPolicy.serverWithoutRelay(503))
        assertFalse(LinkPolicy.serverWithoutRelay(502))
        assertFalse(LinkPolicy.serverWithoutRelay(101))
    }

    @Test
    fun `ponte - riapertura dopo 1, 2, 5 e poi 15 secondi`() {
        assertEquals(listOf(1_000L, 2_000L, 5_000L, 15_000L, 15_000L, 15_000L), (0..5).map { LinkPolicy.reconnectDelay(it) })
    }

    // ---------- tutto il traffico: il server del relay fuori dalle rotte ----------

    private fun ipv4(text: String): Long = IpText.parseIpv4(text)!!.fold(0L) { acc, b -> (acc shl 8) or b.toLong() }

    private fun covers(cidrs: List<String>, ip: String): Boolean = cidrs.any { c ->
        val cidr = WireGuardConfig.parseCidr(c)!!
        val mask = if (cidr.prefix == 0) 0L else (0xFFFFFFFFL shl (32 - cidr.prefix)) and 0xFFFFFFFFL
        (ipv4(cidr.ip) and mask) == (ipv4(ip) and mask)
    }

    @Test
    fun `complemento di un indirizzo - tutto tranne quello`() {
        val nets = AllowedIps.without(listOf("0.0.0.0/0"), "203.0.113.5")
        assertEquals(32, nets.size)
        assertFalse(covers(nets, "203.0.113.5"))
        for (ip in listOf("203.0.113.4", "203.0.113.6", "0.0.0.0", "255.255.255.255", "10.66.0.1", "1.1.1.1", "203.0.112.5")) {
            assertTrue(ip, covers(nets, ip))
        }
        assertTrue(nets.all { WireGuardConfig.parseCidr(it) != null })
    }

    @Test
    fun `complemento - solo le reti che contengono il server cambiano`() {
        assertEquals(listOf("10.66.0.0/24"), AllowedIps.without(listOf("10.66.0.0/24"), "203.0.113.5"))
        val nets = AllowedIps.without(listOf("10.66.0.0/24", "0.0.0.0/0"), "203.0.113.5")
        assertEquals("10.66.0.0/24", nets.first())
        assertEquals(33, nets.size)
        // Una rete più piccola che lo contiene: si apre solo lì.
        val small = AllowedIps.without(listOf("203.0.113.0/24"), "203.0.113.5")
        assertEquals(8, small.size)
        assertFalse(covers(small, "203.0.113.5"))
        assertTrue(covers(small, "203.0.113.4"))
        assertFalse(covers(small, "203.0.114.1"))
        // Il server stesso come /32: sparisce.
        assertEquals(emptyList<String>(), AllowedIps.without(listOf("203.0.113.5/32"), "203.0.113.5"))
        // Non IPv4: niente da togliere.
        assertEquals(listOf("0.0.0.0/0"), AllowedIps.without(listOf("0.0.0.0/0"), "vpn.example.com"))
    }

    // ---------- testi ----------

    @Test
    fun `registro - il modo in uso`() {
        assertEquals("Tunnel acceso (via HTTPS: la rete blocca WireGuard)", LinkText.up(Relay, alwaysRelay = false))
        assertEquals("Tunnel acceso (via HTTPS: «sempre via HTTPS» nelle impostazioni)", LinkText.up(Relay, alwaysRelay = true))
        assertEquals("Tunnel acceso (UDP, endpoint pubblico)", LinkText.up(Public, alwaysRelay = false))
        assertEquals("Tunnel acceso (UDP, endpoint di casa)", LinkText.up(Lan, alwaysRelay = true))
        assertEquals(
            "Il server non ha risposto al collegamento via HTTPS (HTTP 404): se non è aggiornato, va aggiornato.",
            LinkText.noRelay(404),
        )
        assertEquals(
            "Le reti del tunnel prenderebbero anche il collegamento via HTTPS e non so l'IPv4 del suo server (o del proxy): " +
                "per questo tentativo niente collegamento via HTTPS.",
            LinkText.RELAY_SKIPPED,
        )
        assertEquals(
            "La chiave Relay del profilo non è un indirizzo wss:// (ws://x): la ignoro.",
            LinkText.invalidRelayKey("ws://x"),
        )
        assertEquals("Provo via HTTPS (wss://vpn.example.com:8443/v1/vpn/relay)", LinkText.trying(Relay, "wss://vpn.example.com:8443/v1/vpn/relay"))
        assertEquals("Provo WireGuard in UDP (endpoint pubblico)", LinkText.trying(Public, null))
    }

    @Test
    fun `stato per l'utente - via HTTPS quando il relay è in uso`() {
        assertEquals("Collegata via HTTPS", PlanciaText.title(VpnState.Collegata, viaRelay = true))
        assertEquals("Collegata", PlanciaText.title(VpnState.Collegata, viaRelay = false))
        assertEquals("Mi collego via HTTPS…", PlanciaText.title(VpnState.Collegamento, viaRelay = true))
        assertEquals("Il server non risponde", PlanciaText.title(VpnState.MaiRisposto, viaRelay = true))
        val up = TunnelSnapshot(TunnelPhase.Up, "10.66.0.7", startedAt = Instant.EPOCH)
        assertEquals("Collegata via HTTPS: questa rete blocca WireGuard.", PlanciaText.linkNote(up.copy(viaRelay = true), relayAlways = false))
        assertEquals("Collegata via HTTPS, come chiesto in «Collegamento».", PlanciaText.linkNote(up.copy(viaRelay = true), relayAlways = true))
        assertEquals("Collegata dalla rete di casa.", PlanciaText.linkNote(up.copy(usingLan = true), relayAlways = false))
        assertEquals("", PlanciaText.linkNote(up, relayAlways = false))
        assertEquals("", PlanciaText.linkNote(up.copy(phase = TunnelPhase.Error, viaRelay = true), relayAlways = false))
        assertEquals("Collegata via HTTPS", PlanciaText.tileText(TunnelPhase.Up, viaRelay = true))
        assertEquals("Collegata", PlanciaText.tileText(TunnelPhase.Up, viaRelay = false))
        assertEquals("Problema", PlanciaText.tileText(TunnelPhase.Error, viaRelay = true))
    }

    /**
     * La rete del lavoro ha gli stessi numeri della rete di casa (qui 192.168.50.x, come l'endpoint di casa finto): la /24
     * coincide, ma la prova di casa non risponde. Il relay non deve aspettare un tentativo sull'endpoint di casa.
     */
    @Test
    fun `rete con gli stessi numeri di casa che non è casa - il relay non salta e non aspetta`() {
        val lanEndpoint = "192.168.50.10:51820"
        val hint = VpnEndpointChoice.onServerLan(lanEndpoint, listOf("192.168.50.77"))
        assertTrue(hint)
        val home = EndpointPolicy.check(hint) { false }
        assertEquals(HomeCheck.NotHome, home)
        val work = LinkPolicy.order(
            inside = home == HomeCheck.Proven, hasLan = true, lanHint = EndpointPolicy.lanAsLastResort(hint, home),
            relay = true, alwaysRelay = false,
        )
        // Pubblico e relay, nient'altro: dopo il relay si torna al pubblico, dopo il pubblico subito al relay.
        assertEquals(listOf(Public, Relay), work)
        assertEquals(Relay, LinkPolicy.next(Public, work))
        assertEquals(Public, LinkPolicy.next(Relay, work))
        // Fra due tentativi col relay passa solo il tentativo UDP pubblico: 20 s, o 2 minuti dopo tre cambi a vuoto.
        for (toggles in 0..5) {
            var mode = Relay
            var waited = 0L
            do {
                mode = LinkPolicy.next(mode, work)
                if (mode != Relay) waited += LinkPolicy.attemptTimeout(mode, toggles)
            } while (mode != Relay)
            assertEquals(LinkPolicy.attemptTimeout(Public, toggles), waited)
        }
        // Prima della correzione l'endpoint di casa veniva dopo il relay: ogni giro 20 s o 2 minuti in più.
        assertEquals(listOf(Public, Relay, Lan), order(hint = true))
    }

    @Test
    fun `stessi numeri di casa e prova impossibile - l'endpoint di casa resta l'ultimo tentativo`() {
        val hint = VpnEndpointChoice.onServerLan("192.168.50.10:51820", listOf("192.168.50.77"))
        val home = EndpointPolicy.check(hint, probe = null)
        assertEquals(HomeCheck.Unproven, home)
        assertEquals(
            listOf(Public, Relay, Lan),
            LinkPolicy.order(inside = false, hasLan = true, lanHint = EndpointPolicy.lanAsLastResort(hint, home), relay = true, alwaysRelay = false),
        )
        // A casa dimostrata si parte dall'endpoint di casa, come sempre.
        assertEquals(
            listOf(Lan, Public, Relay),
            LinkPolicy.order(inside = true, hasLan = true, lanHint = EndpointPolicy.lanAsLastResort(hint, HomeCheck.Proven), relay = true, alwaysRelay = false),
        )
    }

    @Test
    fun `chiavi nel registro - solo l'inizio delle chiavi pubbliche`() {
        val phone = WireGuardKeys.generate()
        val server = WireGuardKeys.generate().publicKey
        val line = LinkText.keys(phone.publicKey, server)
        assertEquals("Chiavi pubbliche in uso: telefono ${phone.publicKey.take(6)}…, server ${server.take(6)}….", line)
        // Mai la chiave privata, e il registro non nasconde niente di una riga così corta.
        assertFalse(line.contains(phone.privateKey.take(12)))
        assertEquals(line, LogBook.clean(line))
        assertEquals("Chiavi pubbliche in uso: telefono non valida, server non valida.", LinkText.keys(null, "corta"))
    }

    /**
     * «Sempre via HTTPS» e il relay che risponde 400 (come Windows): con l'UDP muto la VPN di fatto è giù, e il relay si
     * riprova dopo circa 2 minuti; con l'UDP che risponde resta l'ora, per non spegnere un tunnel che va.
     */
    @Test
    fun `sempre via HTTPS, 400 e UDP muto - di nuovo via HTTPS dopo circa 2 minuti`() {
        val refusedAt = 0L
        var t = 0L
        // Dopo il 400 si va in UDP (pubblico), che non ha handshake.
        var mode = Public
        while (mode != Relay) {
            t += 15_000
            assertTrue("ancora niente HTTPS dopo $t ms", t <= 600_000)
            val udp = LinkPolicy.udpAnswers(mode, handshakeSeen = false, sinceHandshakeMs = null)
            assertFalse(udp)
            val available = LinkPolicy.relayAvailable(refusedAt, t, LinkPolicy.relayRetryMs(alwaysRelay = true, udpAnswers = udp))
            val order = order(hasLan = false, relay = available, always = true)
            if (LinkPolicy.backToRelay(true, available, mode, sinceRelayTryMs = t) ||
                LinkPolicy.shouldAdvance(mode, order, false, t, keepalive = true, togglesWithoutHandshake = 3)
            ) mode = LinkPolicy.next(mode, order)
        }
        // Al primo controllo (ogni 15 s con l'app dietro) dopo i 2 minuti.
        assertEquals(120_000, t)
    }

    @Test
    fun `sempre via HTTPS, 400 e UDP che risponde - niente HTTPS prima dell'ora`() {
        val refusedAt = 0L
        var t = 0L
        val mode = Public
        while (t < 3_600_000 - 15_000) {
            t += 15_000
            // Handshake ogni 2 minuti circa, come con il keepalive.
            val udp = LinkPolicy.udpAnswers(mode, handshakeSeen = true, sinceHandshakeMs = t % 120_000)
            assertTrue(udp)
            val available = LinkPolicy.relayAvailable(refusedAt, t, LinkPolicy.relayRetryMs(alwaysRelay = true, udpAnswers = udp))
            assertFalse("relay di nuovo a $t ms con l'UDP che va", available)
            assertFalse(LinkPolicy.backToRelay(true, available, mode, sinceRelayTryMs = t))
        }
        t = 3_600_000
        assertTrue(LinkPolicy.relayAvailable(refusedAt, t, LinkPolicy.relayRetryMs(alwaysRelay = true, udpAnswers = true)))
    }

    @Test
    fun `UDP che risponde - solo fuori dal relay, con un handshake recente`() {
        assertTrue(LinkPolicy.udpAnswers(Public, handshakeSeen = true, sinceHandshakeMs = 10_000))
        assertTrue(LinkPolicy.udpAnswers(Lan, handshakeSeen = true, sinceHandshakeMs = 0))
        assertFalse("il relay non è l'UDP", LinkPolicy.udpAnswers(Relay, handshakeSeen = true, sinceHandshakeMs = 10_000))
        assertFalse("nessun handshake dopo il cambio", LinkPolicy.udpAnswers(Public, handshakeSeen = false, sinceHandshakeMs = 10_000))
        assertFalse("server zitto da 5 minuti", LinkPolicy.udpAnswers(Public, handshakeSeen = true, sinceHandshakeMs = LinkPolicy.SILENCE_MS))
        assertFalse(LinkPolicy.udpAnswers(Public, handshakeSeen = true, sinceHandshakeMs = null))
    }

    @Test
    fun `Wi-Fi che blocca WireGuard dopo l'handshake - si parte dal relay`() {
        // UDP pubblico agganciato e poi muto per 5 minuti su un Wi-Fi: la rete va segnata
        assertTrue(LinkPolicy.udpSilenced(startOver = true, current = LinkMode.Public, hasLocalNetwork = true))
        // sui dati mobili, col relay o con l'endpoint di casa no; e senza silenzio nemmeno
        assertFalse(LinkPolicy.udpSilenced(startOver = true, current = LinkMode.Public, hasLocalNetwork = false))
        assertFalse(LinkPolicy.udpSilenced(startOver = true, current = LinkMode.Relay, hasLocalNetwork = true))
        assertFalse(LinkPolicy.udpSilenced(startOver = true, current = LinkMode.Lan, hasLocalNetwork = true))
        assertFalse(LinkPolicy.udpSilenced(startOver = false, current = LinkMode.Public, hasLocalNetwork = true))

        val fragile = LinkPolicy.order(inside = false, hasLan = true, lanHint = true, relay = true, alwaysRelay = false, udpFragile = true)
        assertEquals(listOf(LinkMode.Relay, LinkMode.Public, LinkMode.Lan), fragile)
        // senza relay, o in casa, l'ordine resta quello di sempre
        assertEquals(order(relay = false), LinkPolicy.order(inside = false, hasLan = true, lanHint = true, relay = false, alwaysRelay = false, udpFragile = true))
        assertEquals(order(inside = true), LinkPolicy.order(inside = true, hasLan = true, lanHint = true, relay = true, alwaysRelay = false, udpFragile = true))

        // la rete resta segnata per 12 ore
        assertTrue(LinkPolicy.stillFragile(1_000L, 1_000L + LinkPolicy.FRAGILE_MS - 1))
        assertFalse(LinkPolicy.stillFragile(1_000L, 1_000L + LinkPolicy.FRAGILE_MS))
        assertFalse(LinkPolicy.stillFragile(null, 1_000L))
    }
}
