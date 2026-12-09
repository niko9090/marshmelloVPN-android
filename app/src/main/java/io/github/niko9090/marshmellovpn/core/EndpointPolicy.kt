package io.github.niko9090.marshmellovpn.core

/**
 * Quale endpoint usare: quello di casa (IP del server nella rete di casa) o quello pubblico.
 *
 * R1: la rete di casa si dimostra, non si indovina. La stessa barra 24 del NAS non basta (192.168.1.x è quella di
 * fabbrica di molti router: nel Wi-Fi di un'altra casa sembrava «casa» e il tunnel andava verso un indirizzo dove non
 * c'è nessuno); serve anche la prova di [HomeProbe].
 *
 * R2: l'endpoint non cambia senza motivo. Si sceglie di nuovo solo quando cambiano le reti locali del telefono (un altro
 * Wi-Fi, dal Wi-Fi al 5G); se il server non risponde resta la rete di sicurezza dei 20 secondi, che dalla 1.1.0 prova
 * anche il collegamento via HTTPS ([LinkPolicy.shouldAdvance]).
 */
object EndpointPolicy {
    /** Endpoint di casa solo con la stessa barra 24 ([hint]) e la prova riuscita; [probe] si chiama solo se serve. */
    fun choose(hint: Boolean, probe: () -> Boolean): Boolean = hint && probe()

    /**
     * Dopo un callback della rete. Con le stesse reti locali l'endpoint resta quello che è, con o senza handshake: con
     * l'handshake funziona, senza ci pensa la rete di sicurezza ([LinkPolicy.shouldAdvance]; sceglierlo di nuovo qui
     * annullerebbe il suo cambio). Con reti locali diverse si sceglie di nuovo con la prova: la scelta di prima (e il suo
     * handshake) valeva per le reti di prima.
     *
     * @param onLan l'endpoint in uso è quello di casa (dalla 1.1.0: la casa era dimostrata)
     */
    fun afterNetworkChange(onLan: Boolean, setChanged: Boolean, hint: Boolean, probe: () -> Boolean): Boolean =
        if (!setChanged) onLan else choose(hint, probe)

    /**
     * Dopo tre cambi senza risposta da nessun modo, uno ogni 2 minuti (niente altalena ogni 21 s per sempre): vedi
     * [LinkPolicy.attemptTimeout], che dalla 1.1.0 fa la rete di sicurezza anche col relay.
     */
    const val SLOW_TOGGLE_MS = 120_000L
    const val FAST_TOGGLES = 3

    /** Chiave dell'insieme delle reti locali (una voce per rete e indirizzo), indipendente dall'ordine. */
    fun networkKey(items: Collection<String>): String = items.sorted().joinToString("|")
}
