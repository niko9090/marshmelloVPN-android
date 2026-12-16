package io.github.niko9090.marshmellovpn.core

/**
 * I due riquadri della plancia per tenere la VPN sempre accesa sui telefoni che chiudono le app per risparmiare
 * batteria (Samsung in testa). Uno alla volta: prima la batteria, poi «VPN sempre attiva». Tutti e due spariscono per
 * sempre con «Non ora»; quello della batteria anche quando l'esenzione c'è già.
 */
object PhoneTips {
    const val BATTERY_TITLE = "Non lasciare che il telefono spenga la VPN"
    const val BATTERY_TEXT = "Per risparmiare batteria il telefono può chiudere marshmelloVPN, e la VPN si spegne. " +
        "Tocca «Consenti» e poi conferma: la VPN resta accesa anche con lo schermo spento."
    const val BATTERY_BUTTON = "Consenti"

    const val ALWAYS_ON_TITLE = "VPN sempre attiva"
    const val ALWAYS_ON_TEXT = "Nelle impostazioni VPN tocca l'ingranaggio accanto a marshmelloVPN e attiva «VPN sempre " +
        "attiva»: se la VPN si chiude, Android la riaccende da solo.\n" +
        "Lascia spento «Blocca connessioni senza VPN», altrimenti quando la VPN è giù il telefono resta senza Internet."
    const val ALWAYS_ON_BUTTON = "Apri le impostazioni"

    const val NOT_NOW = "Non ora"

    /** Il riquadro della batteria: solo senza l'esenzione e se non è già stato chiuso. */
    fun showBattery(setupDone: Boolean, exempt: Boolean, dismissed: Boolean): Boolean = setupDone && !exempt && !dismissed

    /** Il riquadro di «VPN sempre attiva»: dopo quello della batteria, se non è già stato chiuso. */
    fun showAlwaysOn(setupDone: Boolean, batteryShown: Boolean, dismissed: Boolean): Boolean =
        setupDone && !batteryShown && !dismissed
}
