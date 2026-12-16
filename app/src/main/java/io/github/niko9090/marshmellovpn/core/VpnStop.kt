package io.github.niko9090.marshmellovpn.core

/** Che cosa dire quando la VPN si spegne senza che l'utente l'abbia chiesto, e se serve anche la notifica. */
data class StopNotice(val text: String, val notify: Boolean)

/**
 * Che cosa fare quando il tunnel è caduto da solo (resa dopo tre rimedi, cambio non riuscito, tunnel trovato spento).
 *
 * @param text lo stato «problema» e la notifica
 * @param retry si riprova da soli fra 30 secondi–5 minuti
 * @param wanted la VPN resta «voluta» (anche all'avvio del telefono)
 */
data class LostPlan(val text: String, val retry: Boolean, val wanted: Boolean)

/**
 * La VPN spenta da fuori e il permesso VPN che manca. Android tiene accesa una VPN sola: se un'altra app (per esempio
 * Tailscale, magari con «VPN sempre attiva») si riprende il posto, il tunnel di marshmelloVPN si chiude e il permesso VPN
 * passa a lei. Prima la VPN si spegneva in silenzio; adesso si dice perché.
 */
object VpnStop {
    /**
     * Il permesso VPN non è più nostro. Succede quando un'altra app VPN prende il posto, ma anche con «Disconnetti» nelle
     * impostazioni VPN di Android: dall'app non si distinguono, quindi il testo non dà la colpa a nessuno dei due.
     */
    const val PERMISSION_LOST = "La VPN è stata spenta da Android o da un'altra app VPN (per esempio Tailscale): Android ne " +
        "tiene accesa una sola. Se usi un'altra VPN, spegnila e togli la sua «VPN sempre attiva»; poi premi «Collega»."
    const val STOPPED_OUTSIDE = "La VPN è stata spenta da Android o da un'altra app."

    /** Il permesso VPN non c'è al momento di accendere (per esempio dal riquadro o all'avvio del telefono). */
    const val PERMISSION_NEEDED = "Serve il permesso VPN di Android: apri marshmelloVPN e premi «Collega». Se un'altra app VPN " +
        "ha «VPN sempre attiva» nelle impostazioni VPN di Android, toglila: finché c'è, Android non dà il permesso."

    /** La finestra del permesso VPN è stata rifiutata o non si è aperta. */
    const val PERMISSION_REFUSED = "Senza il permesso VPN di Android marshmelloVPN non può collegarsi. Se un'altra app VPN " +
        "(per esempio Tailscale) ha «VPN sempre attiva» nelle impostazioni VPN di Android, toglila e premi di nuovo «Collega»."

    /**
     * @param permissionLost `VpnService.prepare` non restituisce null: il permesso VPN non è più nostro (un'altra app VPN
     *   o «Disconnetti» nelle impostazioni di Android).
     * @param foreground l'app è davanti: basta l'avviso nell'app; da dietro serve anche la notifica.
     */
    fun closedFromOutside(permissionLost: Boolean, foreground: Boolean): StopNotice =
        StopNotice(if (permissionLost) PERMISSION_LOST else STOPPED_OUTSIDE, notify = !foreground)

    /**
     * Il tunnel si è chiuso senza un nostro cambio. Se il permesso VPN è ancora nostro ([permissionOurs]: `prepare`
     * restituisce null) e nessun'altra app ha una VPN accesa ([foreignVpn]), non l'ha chiesto nessuno: è una caduta come
     * le altre, la VPN resta voluta e si riaccende da sola. Solo col permesso passato a un'altra app (o tolto con
     * «Disconnetti» nelle impostazioni di Android) si spegne davvero.
     */
    fun closedFromOutsideIsLost(permissionOurs: Boolean, foreignVpn: Boolean): Boolean = permissionOurs && !foreignVpn

    /**
     * Il tunnel è caduto da solo e Tailscale, che avevamo spento noi, è stato riacceso: succede solo dopo
     * [Reconnect.TAILSCALE_AFTER_MS] di tentativi andati male (prima si riprova la nostra VPN).
     */
    const val TAILSCALE_BACK = "La VPN di casa non risponde: ho riacceso Tailscale. Premi «Collega» per riprovare."

    /**
     * Dopo che il tunnel è caduto da solo per [reason]. Se Tailscale è appena stato riacceso ([tailscaleRestored]) niente
     * nuovi tentativi né «Riprovo fra 30 secondi»: marshmelloVPN non gli riprende il posto da sola, decide l'utente con
     * «Collega». Altrimenti si riprova se la VPN è voluta ([wanted]).
     */
    fun afterLost(reason: String, tailscaleRestored: Boolean, wanted: Boolean): LostPlan =
        if (tailscaleRestored) LostPlan(TAILSCALE_BACK, retry = false, wanted = false)
        else LostPlan("La VPN si è spenta: $reason", retry = wanted, wanted = wanted)
}
