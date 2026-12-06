package io.github.niko9090.marshmellovpn.core

/** Che cosa dire quando la VPN si spegne senza che l'utente l'abbia chiesto, e se serve anche la notifica. */
data class StopNotice(val text: String, val notify: Boolean)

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
}
