package dev.moonbone.pocketclaude.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.History
import java.text.DateFormat
import java.util.Date

@Composable
fun HistoryScreen() {
    val context = LocalContext.current
    val version by History.version.collectAsState()
    val entries = remember(version) { History(context).list() }
    val uriHandler = LocalUriHandler.current
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT) }

    if (entries.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("Nothing yet") }
        return
    }
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(entries, key = { it.time }) { entry ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(format.format(Date(entry.time)), style = MaterialTheme.typography.labelSmall)
                    Text(entry.text, style = MaterialTheme.typography.titleSmall)
                    Text(entry.reply, color = if (entry.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface)
                    entry.sessionUrl?.let { url -> TextButton(onClick = { uriHandler.openUri(url) }) { Text("Open session") } }
                }
            }
        }
    }
}
