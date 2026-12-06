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
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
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
import io.github.niko9090.marshmellovpn.core.VpnTextMessage
import io.github.niko9090.marshmellovpn.data.PendingFile
import io.github.niko9090.marshmellovpn.data.PendingText
import io.github.niko9090.marshmellovpn.work.TransferProgress

private val Online = Color(52, 168, 83)
private val Offline = Color(170, 170, 170)

/** Una riga della plancia: pallino, nome, indirizzo, stato e ultimo contatto. */
@Composable
fun PcRow(row: DashboardRow, mine: Boolean, followed: Boolean, onClick: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(enabled = !row.isThisDevice, onClick = onClick),
        colors = if (row.isThisDevice) CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors(),
    ) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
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
        }
    }
}

/** Un testo arrivato da un PC, con «Copia negli appunti». */
@Composable
fun TextCard(t: PendingText, onOpen: () -> Unit, onCopy: () -> Unit, onClose: () -> Unit) {
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(14.dp)) {
            Text(VpnTextMessage.title(t.from), style = MaterialTheme.typography.titleSmall)
            Text(t.text, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onClose) { Text("Chiudi") }
                TextButton(onClick = onCopy) { Text("Copia negli appunti") }
            }
        }
    }
}

/** Un file che un PC vuole mandare: «Accetta» o «Rifiuta». */
@Composable
fun FileCard(f: PendingFile, onAccept: () -> Unit, onReject: () -> Unit, enabled: Boolean) {
    val file = IncomingFile(f.id, f.from, f.fileName, f.size, null)
    Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(14.dp)) {
            Text(FileModel.promptTitle(file), style = MaterialTheme.typography.titleSmall)
            Text(FileModel.promptText(file), style = MaterialTheme.typography.bodyMedium)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onReject, enabled = enabled) { Text("Rifiuta") }
                TextButton(onClick = onAccept, enabled = enabled) { Text("Accetta") }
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
