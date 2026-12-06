package io.github.niko9090.marshmellovpn.core

/**
 * Quale endpoint usare: quello di casa (IP del server nella rete di casa) o quello pubblico.
 *
 * R1: la rete di casa si dimostra, non si indovina. La stessa barra 24 del NAS non basta (192.168.1.x è quella di
 * fabbrica di molti router: nel Wi-Fi di un'altra casa sembrava «casa» e il tunnel andava verso un indirizzo dove non
 * c'è nessuno); serve anche la prova di [HomeProbe].
 *
 * R2: l'endpoint non cambia senza motivo. Si sceglie di nuovo solo quando cambiano le reti locali del telefono (un altro
 * Wi-Fi, dal Wi-Fi al 5G); se il server non risponde resta la rete di sicurezza dei 20 secondi ([shouldToggle]).
 */
object EndpointPolicy {
    /** Endpoint di casa solo con la stessa barra 24 ([hint]) e la prova riuscita; [probe] si chiama solo se serve. */
    fun choose(hint: Boolean, probe: () -> Boolean): Boolean = hint && probe()

    /**
     * Dopo un callback della rete. Con le stesse reti locali l'endpoint resta quello che è, con o senza handshake: con
     * l'handshake funziona, senza ci pensa [shouldToggle] (sceglierlo di nuovo qui annullerebbe il suo cambio). Con reti
     * locali diverse si sceglie di nuovo con la prova: la scelta di prima (e il suo handshake) valeva per le reti di prima.
     *
     * @param onLan l'endpoint in uso è quello di casa
     */
    fun afterNetworkChange(onLan: Boolean, setChanged: Boolean, hint: Boolean, probe: () -> Boolean): Boolean =
        if (!setChanged) onLan else choose(hint, probe)

    /**
     * Rete di sicurezza: nessun handshake da 20 secondi con l'endpoint in uso, quindi si prova l'altro. Serve per la casa
     * dove la prova non può passare e il router non fa «hairpin». Verso l'endpoint di casa solo con la stessa barra 24
     * (da un'altra rete non può funzionare); verso quello pubblico sempre. Senza keepalive l'handshake non arriva mai da
     * solo: lì l'assenza di risposta non vuol dire niente.
     *
     * @param togglesWithoutHandshake i cambi fatti di fila senza un handshake su nessuno dei due endpoint ([toggleDelay])
     */
    fun shouldToggle(
        onLan: Boolean,
        hint: Boolean,
        handshakeSeen: Boolean,
        sinceAppliedMs: Long,
        hasLanEndpoint: Boolean,
        keepalive: Boolean,
        togglesWithoutHandshake: Int,
    ): Boolean = !handshakeSeen && hasLanEndpoint && keepalive && sinceAppliedMs >= toggleDelay(togglesWithoutHandshake) && (onLan || hint)

    /** Dopo tre cambi senza risposta da nessuno dei due endpoint, uno ogni 2 minuti (niente altalena ogni 21 s per sempre). */
    const val SLOW_TOGGLE_MS = 120_000L
    const val FAST_TOGGLES = 3

    /** Quanto aspettare senza handshake prima del prossimo cambio, dopo [togglesWithoutHandshake] cambi di fila. */
    fun toggleDelay(togglesWithoutHandshake: Int): Long =
        if (togglesWithoutHandshake < FAST_TOGGLES) VpnEndpointChoice.SWITCH_TIMEOUT_MS else SLOW_TOGGLE_MS

    /** Chiave dell'insieme delle reti locali (una voce per rete e indirizzo), indipendente dall'ordine. */
    fun networkKey(items: Collection<String>): String = items.sorted().joinToString("|")
}
