package io.github.niko9090.marshmellovpn.core

/** Che cosa farebbe un file di configurazione se lo si applica. */
enum class ImportKind {
    /** Accesso (ed eventuale registrazione) con l'account scritto nel file: il profilo VPN lo dà il server. */
    Account,

    /** Profilo WireGuard già pronto (.conf): solo VPN, senza account. */
    VpnOnly,

    /** Solo server (e codice): si riempie il modulo, l'utente sceglie nome e password. */
    FormOnly,
}

/**
 * Il riassunto da mostrare prima di applicare un file di configurazione (C1 della revisione: niente si applica in
 * silenzio). Le righe sono già in italiano; [warnings] sono le cose da far notare bene.
 */
data class ImportSummary(
    val kind: ImportKind,
    val server: String,
    val serverInside: String,
    val username: String,
    val endpoint: String,
    val networks: String,
    val dns: String,
    val warnings: List<String>,
) {
    companion object {
        const val ALL_TRAFFIC_WARNING = "Tutto il traffico del telefono passerà da questo server (rete 0.0.0.0/0)."
        const val FROM_SERVER = "assegnato dal server dopo l'accesso"

        fun of(file: RdpmConfigFile): ImportSummary {
            val vpn = file.vpn
            val kind = when {
                file.fromWireGuardConf && vpn != null -> ImportKind.VpnOnly
                file.hasAccount -> ImportKind.Account
                else -> ImportKind.FormOnly
            }
            val warnings = mutableListOf<String>()
            val networks = when (kind) {
                ImportKind.VpnOnly -> vpn?.effectiveAllowedIPs ?: ""
                ImportKind.Account -> FROM_SERVER
                ImportKind.FormOnly -> ""
            }
            if (kind == ImportKind.VpnOnly && VpnExit.hasAllTraffic(networks)) warnings.add(ALL_TRAFFIC_WARNING)
            val candidates = file.serverCandidates().mapNotNull { runCatching { ServerUrl.normalize(it) }.getOrNull() }
            // Per entrare serve l'indirizzo «https://»: quello «http://» funziona solo dentro la VPN (N1-bis).
            if (kind != ImportKind.VpnOnly && candidates.isNotEmpty() && candidates.none { it.startsWith("https://") }) {
                warnings.add(ServerUrl.HTTPS_NEEDED)
            }
            for (normalized in candidates) ServerUrl.cleartextProblem(normalized)?.let { warnings.add(it) }
            return ImportSummary(
                kind = kind,
                server = file.serverUrl,
                serverInside = file.serverUrlInside,
                username = file.username,
                endpoint = when (kind) {
                    ImportKind.VpnOnly -> vpn?.endpoint ?: ""
                    // Con l'account il profilo (endpoint compreso) lo dà il server dopo l'accesso, non il file.
                    ImportKind.Account -> FROM_SERVER
                    ImportKind.FormOnly -> ""
                },
                networks = networks,
                dns = if (kind == ImportKind.VpnOnly) vpn?.dns.orEmpty() else "",
                warnings = warnings,
            )
        }
    }
}
