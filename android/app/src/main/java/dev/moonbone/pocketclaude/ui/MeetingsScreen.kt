package dev.moonbone.pocketclaude.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.work.WorkInfo
import androidx.work.WorkManager
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.Meeting
import dev.moonbone.pocketclaude.meetings.MeetingRecorderService
import dev.moonbone.pocketclaude.meetings.UploadWorker
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun MeetingsScreen(open: String? = null, onOpened: () -> Unit = {}) {
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(open) {
        if (open != null) {
            openId = open
            onOpened()
        }
    }
    val id = openId
    if (id == null) MeetingList(onOpen = { openId = it }) else MeetingDetail(id, onBack = { openId = null })
}

private fun statusLabel(m: Meeting): String = when (m.status) {
    "uploading" -> "Uploading…"
    "transcribing" -> "Transcribing" + (m.progress?.toString()?.let { " ($it)" } ?: "") + "…"
    "summarizing" -> "Summarizing…"
    "done" -> "Ready"
    "error" -> "Failed: ${m.error ?: "unknown error"}"
    else -> m.status
}

@Composable
private fun MeetingList(onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val recordingSince by MeetingRecorderService.recordingSince.collectAsState()
    val uploads by WorkManager.getInstance(context).getWorkInfosByTagFlow(UploadWorker.TAG).collectAsState(initial = emptyList())
    val pendingUploads = uploads.count { !it.state.isFinished }
    var title by rememberSaveable { mutableStateOf("") }
    var meetings by remember { mutableStateOf<List<Meeting>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        while (true) {
            try {
                meetings = api.meetings().sortedByDescending { it.created }
                error = null
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(5000)
        }
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (recordingSince == null) {
                        OutlinedTextField(
                            value = title,
                            onValueChange = { title = it },
                            label = { Text("Title (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Button(onClick = { MeetingRecorderService.start(context, title.trim()); title = "" }) {
                            Icon(Icons.Default.FiberManualRecord, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Record a meeting")
                        }
                    } else {
                        Text("Recording… (stop here or from the notification)")
                        Button(
                            onClick = { MeetingRecorderService.stop(context) },
                            colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                        ) {
                            Icon(Icons.Default.Stop, null)
                            Spacer(Modifier.width(8.dp))
                            Text("Stop and upload")
                        }
                    }
                    if (pendingUploads > 0) Text("$pendingUploads recording(s) waiting to upload", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        items(meetings, key = { it.id }) { m ->
            Card(Modifier.fillMaxWidth().clickable { onOpen(m.id) }) {
                Column(Modifier.padding(16.dp)) {
                    Text(m.title?.ifBlank { null } ?: "Untitled meeting", style = MaterialTheme.typography.titleSmall)
                    Text(statusLabel(m), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun MeetingDetail(id: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    var meeting by remember { mutableStateOf<Meeting?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var showTranscript by rememberSaveable { mutableStateOf(false) }
    val actionReplies = remember { mutableStateMapOf<Int, String>() }
    BackHandler(onBack = onBack)

    LaunchedEffect(id) {
        while (true) {
            try {
                val m = api.meeting(id)
                meeting = m
                error = null
                val busy = m.status !in setOf("done", "error") || m.actionItems.any { it.state == "running" }
                if (!busy) break
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(3000)
        }
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                Text(
                    meeting?.title?.ifBlank { null } ?: "Meeting",
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = {
                    scope.launch {
                        try {
                            api.deleteMeeting(id)
                            onBack()
                        } catch (e: Exception) {
                            error = e.message ?: e.toString()
                        }
                    }
                }) { Icon(Icons.Default.Delete, "Delete") }
            }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        val m = meeting ?: return@LazyColumn
        item { Text(statusLabel(m), style = MaterialTheme.typography.labelLarge) }
        if (!m.summary.isNullOrBlank()) {
            item {
                Text("Summary", style = MaterialTheme.typography.titleMedium)
                Text(m.summary)
            }
        }
        if (m.actionItems.isNotEmpty()) {
            item { Text("Action items", style = MaterialTheme.typography.titleMedium) }
            itemsIndexed(m.actionItems) { n, action ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(action.text)
                        action.due?.let { Text("Due: $it", style = MaterialTheme.typography.bodySmall) }
                        when {
                            action.state == "running" || actionReplies[n] == "" -> CircularProgressIndicator(Modifier.size(24.dp))
                            action.state == "done" -> Text("✓ Done", color = MaterialTheme.colorScheme.primary)
                            else -> OutlinedButton(onClick = {
                                actionReplies[n] = ""
                                scope.launch {
                                    actionReplies[n] = try {
                                        val cmd = api.runAction(id, n)
                                        if (cmd.status == "done") cmd.reply.orEmpty() else cmd.error ?: "Failed"
                                    } catch (e: Exception) {
                                        e.message ?: e.toString()
                                    }
                                    meeting = runCatching { api.meeting(id) }.getOrDefault(meeting)
                                }
                            }) { Text(if (action.state == "error") "Retry" else "Do it") }
                        }
                        actionReplies[n]?.takeIf { it.isNotEmpty() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    }
                }
            }
        }
        if (!m.transcript.isNullOrBlank()) {
            item {
                HorizontalDivider()
                TextButton(onClick = { showTranscript = !showTranscript }) {
                    Text(if (showTranscript) "Hide transcript" else "Show transcript")
                }
                if (showTranscript) Text(m.transcript, style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}
