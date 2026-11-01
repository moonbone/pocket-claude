package dev.moonbone.pocketclaude.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.InboxProposal
import dev.moonbone.pocketclaude.tasks.InboxScanWorker
import dev.moonbone.pocketclaude.tasks.TasksWidget
import kotlinx.coroutines.launch

/** Opens the inbox proposals instead of a task (task ids are hex, so it can't clash). */
const val INBOX = "inbox"

/** Tasks Claude found in the Gmail inbox: the owner adds each one to the list or dismisses it. */
@Composable
fun InboxScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    var proposals by remember { mutableStateOf<List<InboxProposal>?>(null) }
    // Proposals with a choice on its way to the server, hidden meanwhile.
    val deciding = remember { mutableStateListOf<String>() }
    var scanning by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    BackHandler(onBack = onBack)

    suspend fun refresh() {
        try {
            proposals = api.inboxProposals()
        } catch (e: Exception) {
            status = e.message ?: e.toString()
        }
    }

    LaunchedEffect(Unit) {
        InboxScanWorker.cancelNotification(context)
        refresh()
    }

    fun decide(p: InboxProposal, add: Boolean) {
        deciding += p.id
        scope.launch {
            try {
                api.decideProposal(p.id, add)
                if (add) TasksWidget.refresh(context)
            } catch (e: Exception) {
                status = e.message ?: e.toString()
            }
            refresh()
            deciding -= p.id
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(horizontal = 4.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Tasks from your inbox", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        enabled = !scanning,
                        onClick = {
                            scanning = true
                            status = null
                            scope.launch {
                                status = try {
                                    val scan = api.scanInbox(force = true)
                                    when {
                                        scan.status == "error" -> scan.error ?: "The scan failed"
                                        scan.found == 0 -> "Nothing new to act on."
                                        else -> null
                                    }
                                } catch (e: Exception) {
                                    e.message ?: e.toString()
                                }
                                scanning = false
                                refresh()
                            }
                        },
                    ) {
                        if (scanning) CircularProgressIndicator(Modifier.size(18.dp)) else Icon(Icons.Default.Refresh, null)
                        Spacer(Modifier.width(8.dp))
                        Text(if (scanning) "Claude is reading your inbox…" else "Check the inbox now")
                    }
                    status?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                }
            }
            val shown = proposals?.filter { it.id !in deciding }
            when {
                shown == null -> item { CircularProgressIndicator() }
                shown.isEmpty() -> item {
                    Text(
                        "No suggestions waiting. Claude goes over your inbox at 08:00 and 18:00.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                else -> items(shown, key = { it.id }) { p -> ProposalCard(p, onAdd = { decide(p, true) }, onDismiss = { decide(p, false) }) }
            }
        }
    }
}

@Composable
private fun ProposalCard(p: InboxProposal, onAdd: () -> Unit, onDismiss: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(p.title, style = MaterialTheme.typography.titleSmall)
            if (!p.notes.isNullOrBlank()) Text(p.notes, style = MaterialTheme.typography.bodyMedium)
            val source = listOfNotNull(p.from?.takeIf { it.isNotBlank() }, p.subject?.takeIf { it.isNotBlank() }?.let { "“$it”" })
            if (source.isNotEmpty()) Text(source.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
            if (!p.due.isNullOrBlank()) Text("Due ${p.due}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                Button(onClick = onAdd) {
                    Icon(Icons.Default.Add, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Add to tasks")
                }
                OutlinedButton(onClick = onDismiss) {
                    Icon(Icons.Default.Close, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Dismiss")
                }
            }
        }
    }
}
