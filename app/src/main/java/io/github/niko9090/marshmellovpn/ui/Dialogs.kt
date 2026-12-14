package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.core.DashboardRow
import io.github.niko9090.marshmellovpn.core.FileParts
import io.github.niko9090.marshmellovpn.core.VpnTextMessage

/** «Pezzi insieme per i file»: da 1 a 8 (di base 4). Più pezzi vanno più veloci su una rete buona. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ParallelPartsDialog(current: Int, onPick: (Int) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(FileParts.PARALLEL_MENU) },
        text = {
            Column {
                Text(
                    "Quanti pezzi di un file viaggiano insieme quando invii o ricevi. Di più va più veloce su una rete " +
                        "buona; con una rete debole ne bastano pochi. Di base: ${FileParts.DEFAULT_PARALLEL}.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                FlowRow(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for (n in FileParts.MIN_PARALLEL..FileParts.MAX_PARALLEL) {
                        FilterChip(
                            selected = n == current,
                            onClick = { onDismiss(); onPick(n) },
                            label = { Text(n.toString()) },
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Chiudi") } },
    )
}

/** Domanda con «Sì»/«Annulla». */
@Composable
fun ConfirmDialog(title: String, text: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

/** Solo un messaggio con «OK» (e un'azione facoltativa). */
@Composable
fun MessageDialog(title: String, text: String, onDismiss: () -> Unit, action: String? = null, onAction: (() -> Unit)? = null) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) { SelectionContainer { Text(text) } } },
        confirmButton = {
            if (action != null && onAction != null) TextButton(onClick = { onDismiss(); onAction() }) { Text(action) }
            else TextButton(onClick = onDismiss) { Text("OK") }
        },
        dismissButton = if (action != null) ({ TextButton(onClick = onDismiss) { Text("Chiudi") } }) else null,
    )
}

/** Un campo di testo: rinomina, password. [validate] restituisce il motivo se il testo non va. */
@Composable
fun InputDialog(
    title: String,
    label: String,
    initial: String,
    confirm: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    password: Boolean = false,
    text: String? = null,
    validate: (String) -> String? = { null },
) {
    var value by rememberSaveable { mutableStateOf(initial) }
    val problem = if (value.isEmpty()) null else validate(value)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (text != null) Text(text, Modifier.padding(bottom = 8.dp))
                OutlinedTextField(
                    value = value, onValueChange = { value = it }, label = { Text(label) }, singleLine = true,
                    isError = problem != null, supportingText = problem?.let { { Text(it) } },
                    visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
                    keyboardOptions = if (password) KeyboardOptions(keyboardType = KeyboardType.Password) else KeyboardOptions.Default,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onDismiss(); onConfirm(value) }, enabled = value.isNotBlank() && problem == null) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

/** «Invia testo…»: già pieno con quello che c'è negli appunti. */
@Composable
fun SendTextDialog(to: String, initial: String, onSend: (String) -> Unit, onDismiss: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(initial) }
    val bytes = VpnTextMessage.byteCount(value)
    val tooLong = bytes > VpnTextMessage.MAX_BYTES
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Invia testo a $to") },
        text = {
            OutlinedTextField(
                value = value, onValueChange = { value = it }, label = { Text("Testo") },
                isError = tooLong, supportingText = { Text(if (tooLong) VpnTextMessage.tooLongText(bytes) else "Sul PC arriva con «Copia negli appunti».") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp, max = 320.dp),
            )
        },
        confirmButton = { TextButton(onClick = { onDismiss(); onSend(value) }, enabled = value.isNotBlank() && !tooLong) { Text("Invia") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}

/** A quale PC mandare quello che è stato condiviso da un'altra app. */
@Composable
fun PickPcDialog(title: String, rows: List<DashboardRow>, emptyText: String, onPick: (DashboardRow) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            if (rows.isEmpty()) Text(emptyText)
            else LazyColumn(Modifier.heightIn(max = 400.dp)) {
                items(rows, key = { it.device + "|" + it.address }) { row ->
                    Column(Modifier.fillMaxWidth().clickable { onDismiss(); onPick(row) }.padding(vertical = 10.dp)) {
                        Text(row.name, style = MaterialTheme.typography.titleMedium)
                        Text("${row.address} · ${row.stateText}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Annulla") } },
    )
}
