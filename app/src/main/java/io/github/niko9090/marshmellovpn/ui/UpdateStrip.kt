package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.core.MarshmallowMood
import io.github.niko9090.marshmellovpn.core.PlanciaText
import io.github.niko9090.marshmellovpn.work.UpdateUi

/** La striscia degli aggiornamenti sotto il titolo, con il marshmallow che salta mentre scarica. */
@Composable
fun UpdateStrip(
    ui: UpdateUi,
    onDismiss: () -> Unit,
    onRetry: () -> Unit,
    onAllow: () -> Unit,
    onNotes: (String) -> Unit,
    onInstall: () -> Unit,
) {
    if (ui is UpdateUi.Idle) return
    Surface(color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val mood = when (ui) {
                    is UpdateUi.Failed -> MarshmallowMood.Triste
                    is UpdateUi.JustUpdated, is UpdateUi.UpToDate -> MarshmallowMood.Felice
                    else -> MarshmallowMood.InAttesa
                }
                val moving = ui is UpdateUi.Downloading || ui is UpdateUi.Working
                BouncingMarshmallow(mood, 40.dp, continuous = moving, bounceKey = ui::class, brand = moving)
                val text = when (ui) {
                    is UpdateUi.Downloading -> PlanciaText.downloadingText(ui.version, ui.fraction)
                    is UpdateUi.Working -> ui.text
                    is UpdateUi.NeedsPermission -> PlanciaText.PERMISSION_TEXT
                    is UpdateUi.NeedsConfirmation -> "Aggiornamento pronto: marshmelloVPN ${ui.version} è scaricata e verificata. Tocca «Installa»."
                    is UpdateUi.Failed -> ui.text
                    is UpdateUi.JustUpdated -> PlanciaText.justUpdatedText(ui.version)
                    is UpdateUi.UpToDate -> ui.text
                    UpdateUi.Idle -> ""
                }
                Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            }
            if (ui is UpdateUi.Downloading) {
                LinearProgressIndicator(progress = { ui.fraction.toFloat() }, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                when (ui) {
                    is UpdateUi.NeedsPermission -> {
                        TextButton(onClick = onAllow) { Text("Consenti") }
                        TextButton(onClick = onRetry) { Text("Riprova") }
                    }
                    is UpdateUi.Failed -> {
                        if (ui.release != null) TextButton(onClick = onRetry) { Text("Riprova") }
                        TextButton(onClick = onDismiss) { Text("Chiudi") }
                    }
                    is UpdateUi.JustUpdated -> {
                        if (ui.notes.isNotBlank()) TextButton(onClick = { onNotes(ui.notes) }) { Text("Cosa c'è di nuovo") }
                        TextButton(onClick = onDismiss) { Text("Chiudi") }
                    }
                    is UpdateUi.UpToDate -> TextButton(onClick = onDismiss) { Text("Chiudi") }
                    is UpdateUi.NeedsConfirmation -> {
                        TextButton(onClick = onDismiss) { Text("Più tardi") }
                        TextButton(onClick = onInstall) { Text("Installa") }
                    }
                    else -> {}
                }
            }
        }
    }
}
