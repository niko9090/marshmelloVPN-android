package io.github.niko9090.marshmellovpn.core

/**
 * Le app che restano fuori dalla VPN: per loro la rete funziona come se la VPN fosse spenta, mentre per tutto il resto
 * del telefono la VPN resta accesa.
 *
 * Android Auto parla con l'auto su una rete sua (il Wi-Fi dell'auto senza fili). Con una VPN accesa che non si può
 * aggirare (quella di GoBackend non chiama `allowBypass`) Android non lascia a un'app scegliere un'altra rete: per
 * questo Android Auto con la VPN accesa non si collega o cade. Altre app VPN (per esempio Tailscale) lo tengono fuori
 * allo stesso modo.
 */
object VpnBypass {
    const val ANDROID_AUTO = "com.google.android.projection.gearhead"

    /** I pacchetti da tenere fuori; ognuno ha la sua voce `<queries>` nel manifest, altrimenti da Android 11 non si vede. */
    val PACKAGES: List<String> = listOf(ANDROID_AUTO)

    /**
     * I pacchetti da tenere fuori adesso: solo quelli installati ([installed]). Android rifiuta un pacchetto che non
     * c'è e il tunnel non salirebbe: la VPN conta più dell'esclusione.
     */
    fun excluded(installed: (String) -> Boolean): List<String> =
        PACKAGES.filter { name -> runCatching { installed(name) }.getOrDefault(false) }
}
