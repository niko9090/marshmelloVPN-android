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
    /**
     * La prova di casa per queste reti: [HomeCheck.Proven] solo con la stessa barra 24 ([hint]) e il nostro server che
     * risponde; [HomeCheck.NotHome] con un'altra barra 24 o con la prova fatta e fallita (un'altra rete con gli stessi
     * numeri, per esempio quella del lavoro); [HomeCheck.Unproven] con la stessa barra 24 ma nessuna prova possibile
     * ([probe] null: il server scritto come IP, niente rete vera da cui provare). [probe] si chiama solo se serve.
     */
    fun check(hint: Boolean, probe: (() -> Boolean)?): HomeCheck = when {
        !hint -> HomeCheck.NotHome
        probe == null -> HomeCheck.Unproven
        probe() -> HomeCheck.Proven
        else -> HomeCheck.NotHome
    }

    /** Endpoint di casa solo con la stessa barra 24 ([hint]) e la prova riuscita; [probe] si chiama solo se serve. */
    fun choose(hint: Boolean, probe: () -> Boolean): Boolean = check(hint, probe) == HomeCheck.Proven

    /**
     * L'endpoint di casa come ultimo tentativo, fuori da una casa dimostrata: solo con la stessa barra 24 adesso ([hint])
     * e la casa che non si è potuta provare ([HomeCheck.Unproven]). Con la prova fatta e fallita no: in una rete con gli
     * stessi numeri di casa (il lavoro, un'altra casa) quel tentativo non trova nessuno e ritarda solo il relay.
     */
    fun lanAsLastResort(hint: Boolean, home: HomeCheck): Boolean = hint && home == HomeCheck.Unproven

    /**
     * Dopo un callback della rete. Con le stesse reti locali l'endpoint resta quello che è, con o senza handshake: con
     * l'handshake funziona, senza ci pensa la rete di sicurezza ([LinkPolicy.shouldAdvance]; sceglierlo di nuovo qui
     * annullerebbe il suo cambio). Con reti locali diverse si sceglie di nuovo con la prova: la scelta di prima (e il suo
     * handshake) valeva per le reti di prima.
     *
     * @param current l'esito della prova per le reti di prima
     */
    fun afterNetworkChange(current: HomeCheck, setChanged: Boolean, hint: Boolean, probe: (() -> Boolean)?): HomeCheck =
        if (!setChanged) current else check(hint, probe)

    /**
     * Dopo tre cambi senza risposta da nessun modo, uno ogni 2 minuti (niente altalena ogni 21 s per sempre): vedi
     * [LinkPolicy.attemptTimeout], che dalla 1.1.0 fa la rete di sicurezza anche col relay.
     */
    const val SLOW_TOGGLE_MS = 120_000L
    const val FAST_TOGGLES = 3

    /** Chiave dell'insieme delle reti locali (una voce per rete e indirizzo), indipendente dall'ordine. */
    fun networkKey(items: Collection<String>): String = items.sorted().joinToString("|")
}

/** L'esito della prova di casa ([EndpointPolicy.check]). */
enum class HomeCheck {
    /** Stessa barra 24 e risponde il nostro server: si parte dall'endpoint di casa. */
    Proven,

    /** Un'altra barra 24, oppure la stessa ma la prova è fallita: niente endpoint di casa. */
    NotHome,

    /** Stessa barra 24, ma la prova non si può fare: l'endpoint di casa resta l'ultimo tentativo. */
    Unproven,
}
