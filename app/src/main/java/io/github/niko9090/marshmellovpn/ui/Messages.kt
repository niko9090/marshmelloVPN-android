package io.github.niko9090.marshmellovpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.niko9090.marshmellovpn.core.ReceivedTexts
import io.github.niko9090.marshmellovpn.data.PendingText

/**
 * La chat «Messaggi ricevuti» (come su Windows): i testi arrivati dai PC uno sotto l'altro, con chi li ha mandati e
 * l'ora. Restano finché non si tolgono; ognuno si copia intero con «Copia» o in parte tenendo premuto sul testo.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MessagesSheet(
    texts: List<PendingText>,
    onCopy: (PendingText) -> Unit,
    onRemove: (PendingText) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val list = rememberLazyListState()
    val now = System.currentTimeMillis()
    // Si apre sull'ultimo messaggio e ci torna quando ne arriva uno nuovo.
    LaunchedEffect(texts.lastOrNull()?.id) {
        if (texts.isNotEmpty()) list.scrollToItem(texts.size - 1)
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 12.dp)) {
            Text(ReceivedTexts.TITLE, style = MaterialTheme.typography.titleLarge)
            if (texts.isEmpty()) {
                Text(ReceivedTexts.EMPTY_TEXT, Modifier.padding(vertical = 16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text(
                    ReceivedTexts.count(texts.size) + " · " + ReceivedTexts.HINT,
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyColumn(
                    Modifier.weight(1f, fill = false).padding(top = 10.dp),
                    state = list,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(texts, key = { it.id }) { t -> MessageBubble(t, now, onCopy = { onCopy(t) }, onRemove = { onRemove(t) }) }
                }
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onClear) { Text("Svuota") }
                    TextButton(onClick = { onCopy(texts.last()) }) { Text("Copia l'ultimo") }
                    TextButton(onClick = onDismiss) { Text("Chiudi") }
                }
            }
        }
    }
}

/** Un messaggio della chat: chi e quando, il testo (si può selezionare), «Togli» e «Copia». */
@Composable
private fun MessageBubble(t: PendingText, nowMs: Long, onCopy: () -> Unit, onRemove: () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = RoundedCornerShape(topStart = 4.dp, topEnd = 16.dp, bottomEnd = 16.dp, bottomStart = 16.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 2.dp)) {
            Text(
                ReceivedTexts.header(t.from, t.receivedEpochMs, nowMs),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SelectionContainer {
                Text(t.text, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(top = 2.dp, end = 8.dp))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onRemove) { Text("Togli") }
                TextButton(onClick = onCopy) { Text("Copia") }
            }
        }
    }
}

/** In plancia, finché la chat non viene aperta: l'ultimo testo arrivato, con «Copia» e «Apri la chat». */
@Composable
fun NewMessagesCard(last: PendingText, newCount: Int, onOpen: () -> Unit, onCopy: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().clickable(onClick = onOpen),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 6.dp, top = 14.dp, bottom = 4.dp)) {
            Text(ReceivedTexts.newCount(newCount), style = MaterialTheme.typography.titleSmall)
            Text(
                ReceivedTexts.header(last.from, last.receivedEpochMs, System.currentTimeMillis()),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp),
            )
            Text(last.text, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(end = 8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onCopy) { Text("Copia") }
                TextButton(onClick = onOpen) { Text("Apri la chat") }
            }
        }
    }
}
