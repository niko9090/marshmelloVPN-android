package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.FileModel
import io.github.niko9090.marshmellovpn.core.IncomingFile
import io.github.niko9090.marshmellovpn.core.RemoteUpdate
import io.github.niko9090.marshmellovpn.core.RemoteUpdateEntry
import io.github.niko9090.marshmellovpn.data.PendingFile
import io.github.niko9090.marshmellovpn.work.TransferProgress

private val Online = Color(52, 168, 83)
private val Offline = Color(170, 170, 170)

/** Una riga della plancia: pallino, nome, indirizzo, stato e ultimo contatto. */
@Composable
fun PcRow(
    row: DashboardRow,
    mine: Boolean,
    followed: Boolean,
    update: RemoteUpdateEntry? = null,
    onUpdate: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().clickable(enabled = !row.isThisDevice, onClick = onClick),
        colors = if (row.isThisDevice) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors(),
    ) {
        Column {
        Row(Modifier.padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = if (update != null) 4.dp else 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(12.dp).background(if (row.connected) Online else Offline, CircleShape))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(row.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (followed) Icon(Icons.Filled.Notifications, contentDescription = "Avvisi attivi", Modifier.padding(start = 6.dp).size(16.dp))
                }
                val owner = row.owner?.takeIf { !mine && it.isNotEmpty() }?.let { " · account «$it»" } ?: ""
                Text("${row.address}$owner", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val last = if (row.connected) "" else " · ultimo contatto ${row.lastContactText}"
                Text(row.stateText + last, style = MaterialTheme.typography.bodySmall, color = if (row.connected) Online else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            // pulsante rapido: aggiorna marshmelloVPN su quel dispositivo (solo i propri, non questo telefono)
            if (onUpdate != null) {
                val running = update != null && !update.final
                IconButton(onClick = onUpdate, enabled = !running) {
                    Icon(Icons.Filled.Refresh, contentDescription = RemoteUpdate.MENU)
                }
            }
        }
        if (update != null) {
            Column(Modifier.padding(start = 38.dp, end = 14.dp, bottom = 10.dp)) {
                if (update.overall == 0 && !update.final) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { update.overall / 100f }, modifier = Modifier.fillMaxWidth())
                Text(
                    update.line, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp),
                    color = when {
                        update.failed -> MaterialTheme.colorScheme.error
                        update.final -> Online
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }
        }
        }
    }
}

/**
 * Un file che aspetta una risposta. Con «Chiedi prima di salvare» ([asking]) è la domanda «Accetta» o «Rifiuta»;
 * altrimenti è un file che non sono riuscito a salvare da solo: «Riprova» o «Rifiuta».
 */
@Composable
fun FileCard(f: PendingFile, asking: Boolean, onAccept: () -> Unit, onReject: () -> Unit, enabled: Boolean) {
    val file = IncomingFile(f.id, f.from, f.fileName, f.size, null)
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(14.dp)) {
            Text(if (asking) FileModel.promptTitle(file) else FileModel.waitingTitle(f.from), style = MaterialTheme.typography.titleSmall)
            Text(
                if (asking) FileModel.promptText(file) else "«${f.fileName}» (${FileModel.formatSize(f.size)}): non sono ancora riuscito a salvarlo.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onReject, enabled = enabled) { Text("Rifiuta") }
                TextButton(onClick = onAccept, enabled = enabled) { Text(if (asking) "Accetta" else "Riprova") }
            }
        }
    }
}

/** Avanzamento di un invio o di una ricezione. */
@Composable
fun TransferCard(p: TransferProgress) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            val pct = if (p.total > 0) " ${(p.fraction * 100).toInt()}%" else ""
            Text(p.title + pct, style = MaterialTheme.typography.bodyMedium)
            if (p.total > 0) LinearProgressIndicator(progress = { p.fraction }, modifier = Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
        }
    }
}
