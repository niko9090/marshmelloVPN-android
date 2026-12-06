package io.github.niko9090.marshmellovpn.core

/** Che cosa mandare a Tailscale, quanto aspettare prima di collegarsi e se Tailscale resta «spento da noi». */
data class SwapStep(val send: List<String>, val waitMs: Long, val paused: Boolean)

/**
 * «Scambio automatico con Tailscale» (R4). Android tiene accesa una VPN sola: con Tailscale acceso, «Collega» gli chiede
 * di spegnersi (altrimenti si riprende il posto) e «Scollega» gli chiede di riaccendersi. I nomi delle azioni cambiano
 * con la versione di Tailscale: si mandano tutti e due. Se Tailscale ha «VPN sempre attiva» lo scambio non può
 * funzionare: lo spiega il testo del permesso VPN ([VpnStop]).
 */
object TailscaleSwap {
    const val PACKAGE = "com.tailscale.ipn"
    const val RECEIVER = "com.tailscale.ipn.IPNReceiver"
    val DISCONNECT = listOf("com.tailscale.ipn.DISCONNECT_VPN", "com.tailscale.ipn.VPN_DISCONNECT")
    val CONNECT = listOf("com.tailscale.ipn.CONNECT_VPN", "com.tailscale.ipn.VPN_CONNECT")

    /** Il tempo per lasciar spegnere la VPN di Tailscale prima di accendere la nostra. */
    const val WAIT_MS = 1_500L

    /**
     * Prima di un collegamento. Solo il «Collega» dell'utente ([byUser]) fa lo scambio: i tentativi automatici (avvio del
     * telefono, nuovi tentativi, «VPN sempre attiva») non spengono mai Tailscale. Si dice a Tailscale di spegnersi anche
     * se non sembra acceso (non costa niente), ma lo si segna da riaccendere solo se un'altra VPN era davvero accesa:
     * «Scollega» non deve accendere un Tailscale che l'utente aveva spento.
     */
    fun beforeConnect(byUser: Boolean, installed: Boolean, enabled: Boolean, otherVpnActive: Boolean, paused: Boolean): SwapStep =
        if (!byUser || !installed || !enabled) SwapStep(emptyList(), 0, paused)
        else SwapStep(DISCONNECT, if (otherVpnActive) WAIT_MS else 0, paused || otherVpnActive)

    /**
     * Dopo «Scollega» dell'utente o una VPN spenta dall'app (anche quando si arrende dopo tre rimedi o un cambio non
     * riuscito): Tailscale, se l'avevamo spento noi, si riaccende. Non con il permesso VPN perso: lì Tailscale o un'altra
     * app ha già preso il posto.
     */
    fun afterStop(paused: Boolean, permissionLost: Boolean): SwapStep =
        if (paused && !permissionLost) SwapStep(CONNECT, 0, false) else SwapStep(emptyList(), 0, false)

    /** Quanto aspettare ancora prima di collegarsi, [sincePauseMs] dopo aver spento Tailscale. */
    fun remainingWait(sincePauseMs: Long): Long = if (sincePauseMs < 0) 0 else (WAIT_MS - sincePauseMs).coerceAtLeast(0)
}
