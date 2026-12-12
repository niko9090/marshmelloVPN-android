package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.RemoteUpdate

/** Le azioni su un PC della plancia. Ogni voce dice perché non si può, se non si può. */
data class PcSheetActions(
    val remoteDesktop: () -> Unit,
    val sendFiles: () -> Unit,
    val sendText: () -> Unit,
    val wake: () -> Unit,
    val copyAddress: () -> Unit,
    val rename: () -> Unit,
    val remove: () -> Unit,
    val follow: () -> Unit,
    val update: () -> Unit = {},
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PcSheet(
    row: DashboardRow,
    mine: Boolean,
    canRemove: Boolean,
    sendBlock: String?,
    canWake: Boolean,
    followed: Boolean,
    vpnUp: Boolean,
    actions: PcSheetActions,
    canUpdate: Boolean = false,
    onDismiss: () -> Unit,
) {
    val state = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state) {
        Column(Modifier.navigationBarsPadding().padding(bottom = 12.dp)) {
            ListItem(
                headlineContent = { Text(row.name, style = MaterialTheme.typography.titleLarge) },
                supportingContent = { Text("${row.address} · ${row.stateText}" + (row.owner?.takeIf { !mine && it.isNotEmpty() }?.let { " · account «$it»" } ?: "")) },
            )
            Item(Icons.Filled.PlayArrow, "Desktop remoto", if (!row.connected) "Il PC non è in linea." else if (!vpnUp) "Serve la VPN collegata." else null, row.connected && vpnUp) {
                onDismiss(); actions.remoteDesktop()
            }
            Item(Icons.AutoMirrored.Filled.Send, "Invia file…", sendBlock, sendBlock == null) { onDismiss(); actions.sendFiles() }
            Item(Icons.Filled.Email, "Invia testo…", sendBlock, sendBlock == null) { onDismiss(); actions.sendText() }
            if (!row.connected) {
                Item(Icons.Filled.Star, "Accendi", if (canWake) null else "Non so ancora come accenderlo: deve essere stato acceso con la VPN almeno una volta mentre il telefono era collegato.", canWake) {
                    onDismiss(); actions.wake()
                }
            }
            Item(Icons.Filled.Share, "Copia indirizzo", row.address, true) { onDismiss(); actions.copyAddress() }
            if (mine && canUpdate) {
                Item(Icons.Filled.Refresh, RemoteUpdate.MENU, RemoteUpdate.HINT, true) { onDismiss(); actions.update() }
            }
            if (mine) {
                Item(Icons.Filled.Edit, "Rinomina…", null, true) { onDismiss(); actions.rename() }
                Item(
                    Icons.Filled.Delete, "Togli dalla rete…",
                    if (canRemove) "Il PC dovrà registrarsi di nuovo per tornare nella rete." else "Si può togliere solo quando non è in linea.",
                    canRemove,
                ) { onDismiss(); actions.remove() }
            }
            ListItem(
                leadingContent = { Icon(Icons.Filled.Notifications, contentDescription = null) },
                headlineContent = { Text("Avvisami quando si accende o si spegne") },
                trailingContent = { Switch(checked = followed, onCheckedChange = { actions.follow() }) },
            )
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun Item(icon: ImageVector, title: String, hint: String?, enabled: Boolean, onClick: () -> Unit) {
    val alpha = if (enabled) 1f else 0.45f
    ListItem(
        modifier = if (enabled) Modifier.clickable(onClick = onClick) else Modifier,
        leadingContent = { Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)) },
        headlineContent = { Text(title, color = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)) },
        supportingContent = hint?.let { { Text(it, style = MaterialTheme.typography.bodySmall) } },
    )
}
