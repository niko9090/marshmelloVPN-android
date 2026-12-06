package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.core.DeviceNames
import io.github.niko9090.marshmellovpn.core.ImportKind

/**
 * La conferma prima di applicare un file di configurazione (C1 della revisione): dice server, account, endpoint, reti,
 * DNS e cosa sostituisce. Si applica solo con il tocco su «Sostituisci»/«Applica».
 */
@Composable
fun ImportConfirmDialog(vm: AppViewModel, pending: PendingImport) {
    val s = pending.summary
    val busy = vm.busy != null
    var phone by rememberSaveable(pending.text) { mutableStateOf(pending.phoneName) }
    var leaveAccount by rememberSaveable(pending.text) { mutableStateOf(true) }
    // Dopo «nome già usato» il nome proposto entra nel campo.
    LaunchedEffect(pending.phoneName) { phone = pending.phoneName }

    val replaces = pending.currentAccount != null || pending.currentAddress != null
    val needsName = s.kind != ImportKind.FormOnly
    val nameOk = !needsName || DeviceNames.isValid(phone.trim())
    val title = when {
        s.kind == ImportKind.FormOnly -> "Usare questo server?"
        replaces -> "Sostituire l'account e il profilo della VPN?"
        else -> "Usare questo file di configurazione?"
    }

    AlertDialog(
        onDismissRequest = { if (!busy) vm.cancelImport() },
        title = { Text(title) },
        text = {
            Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (pending.external) {
                    Text(
                        "Il file arriva da un'altra app. Applicalo solo se te l'ha dato chi gestisce il tuo server.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (s.server.isNotEmpty()) Line("Server", s.server)
                if (s.serverInside.isNotEmpty()) Line("Server dalla VPN", s.serverInside)
                if (s.username.isNotEmpty()) Line("Account", s.username)
                if (s.endpoint.isNotEmpty()) Line("Endpoint della VPN", s.endpoint)
                if (s.networks.isNotEmpty()) Line("Reti nella VPN", s.networks)
                if (s.dns.isNotEmpty()) Line("DNS", s.dns)
                for (w in s.warnings) Text(w, color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.SemiBold)

                val changes = buildList {
                    when (s.kind) {
                        ImportKind.FormOnly -> add(
                            "Riempie il modulo di accesso con questo server: non cambia niente finché non premi «Accedi» o «Registrati».",
                        )
                        ImportKind.Account -> {
                            pending.currentAccount?.let { add("Sostituisce l'account attuale $it: il telefono si toglie da lì.") }
                            pending.currentAddress?.let { add("Sostituisce il profilo VPN attuale ($it) con chiavi nuove.") }
                        }
                        ImportKind.VpnOnly -> {
                            pending.currentAddress?.let { add("Sostituisce il profilo VPN attuale ($it).") }
                            pending.currentAccount?.let { add("Il telefono esce dall'account $it: senza account la plancia dei PC e i file non ci sono.") }
                        }
                    }
                    if (pending.vpnOn && s.kind != ImportKind.FormOnly) add("La VPN è accesa: dopo la conferma si ricollega con il profilo nuovo.")
                }
                if (changes.isNotEmpty()) {
                    Text("Cosa cambia", style = MaterialTheme.typography.titleSmall)
                    for (c in changes) Text("• $c", style = MaterialTheme.typography.bodyMedium)
                }

                if (needsName) {
                    OutlinedTextField(
                        value = phone, onValueChange = { phone = it }, singleLine = true, enabled = !busy,
                        label = { Text("Nome del telefono nella rete") }, isError = !nameOk,
                        supportingText = { if (!nameOk) Text("Solo lettere senza accenti, numeri, spazi, - _ . (al massimo 64).") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (s.kind == ImportKind.VpnOnly && pending.currentAccount != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = leaveAccount, onCheckedChange = { leaveAccount = it }, enabled = !busy)
                        Text("Togli prima il telefono dall'account attuale", style = MaterialTheme.typography.bodyMedium)
                    }
                }
                pending.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(Modifier.size(20.dp))
                        Text(vm.busy ?: "", style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.confirmImport(phone, leaveAccount) }, enabled = !busy && nameOk) {
                Text(
                    when {
                        s.kind == ImportKind.FormOnly -> "Continua"
                        replaces -> "Sostituisci"
                        else -> "Applica"
                    },
                )
            }
        },
        dismissButton = { TextButton(onClick = { vm.cancelImport() }, enabled = !busy) { Text("Annulla") } },
    )
}

@Composable
private fun Line(label: String, value: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium)
    }
}
