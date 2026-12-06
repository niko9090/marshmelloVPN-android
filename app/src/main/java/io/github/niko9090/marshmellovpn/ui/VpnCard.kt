package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.core.ExitState
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.core.TunnelPhase
import io.github.niko9090.marshmellovpn.core.TunnelSnapshot
import kotlinx.coroutines.delay
import java.time.Instant

/**
 * La VPN: il marshmallow con la faccia dello stato, i dettagli, il grande pulsante, «Uscita da casa» e, con Tailscale
 * installato, «Scambio automatico con Tailscale».
 */
@Composable
fun VpnCard(
    snapshot: TunnelSnapshot,
    exit: ExitState,
    exitWanted: Boolean,
    onToggle: () -> Unit,
    onExit: (Boolean) -> Unit,
    tailscaleInstalled: Boolean = false,
    tailscaleSwap: Boolean = true,
    onTailscaleSwap: (Boolean) -> Unit = {},
) {
    // Orologio: i tempi («40 secondi fa», «accesa da…») vanno avanti anche senza nuove statistiche.
    var now by remember { mutableStateOf(Instant.now()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = Instant.now()
            delay(1_000)
        }
    }
    val state = PlanciaText.state(snapshot, now)
    val mood = PlanciaText.mood(state)
    val up = snapshot.phase == TunnelPhase.Up
    val busy = snapshot.phase == TunnelPhase.Starting || snapshot.phase == TunnelPhase.Stopping

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BouncingMarshmallow(mood, 120.dp, bounceKey = mood, modifier = Modifier.clickable(enabled = !busy, onClick = onToggle))
            Text(PlanciaText.title(state), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, color = moodTitleColor(mood))
            Text(
                PlanciaText.details(state, snapshot, now) + if (up && snapshot.usingLan) "\nCollegata dalla rete di casa." else "",
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
            )
            Button(
                onClick = onToggle,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(56.dp),
                colors = if (up) ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary) else ButtonDefaults.buttonColors(),
            ) {
                Text(PlanciaText.buttonText(snapshot.phase), style = MaterialTheme.typography.titleMedium)
            }
            HorizontalDivider(Modifier.padding(vertical = 4.dp))
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Uscita da casa", style = MaterialTheme.typography.titleSmall)
                    val text = PlanciaText.exitText(if (exitWanted && exit == ExitState.Spenta) ExitState.Attiva else exit, up)
                    Text(
                        text.ifEmpty { "Tutto il traffico passa dal server: navighi come se fossi a casa." },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (exit == ExitState.NonDisponibile || exit == ExitState.NonRaggiungibile) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = exitWanted, onCheckedChange = onExit, enabled = !busy && exit != ExitState.InVerifica)
            }
            if (tailscaleInstalled) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Scambio automatico con Tailscale", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "«Collega» spegne Tailscale e «Scollega» lo riaccende: Android tiene accesa una VPN sola.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(checked = tailscaleSwap, onCheckedChange = onTailscaleSwap)
                }
            }
        }
    }
}
