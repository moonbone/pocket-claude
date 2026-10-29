package dev.moonbone.pocketclaude.ui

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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.TaskItem
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val STATUSES = listOf("todo" to "To do", "doing" to "Doing", "done" to "Done")

@Composable
fun TasksScreen() {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    var tasks by remember { mutableStateOf<List<TaskItem>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var newTitle by rememberSaveable { mutableStateOf("") }
    var editing by remember { mutableStateOf<TaskItem?>(null) }
    var showDone by rememberSaveable { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    var reviewMessage by remember { mutableStateOf<String?>(null) }

    suspend fun refresh() {
        try {
            tasks = api.tasks()
            error = null
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
    }

    fun change(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            refresh()
        }
    }

    // Suggestions also arrive from the hourly review, so keep the list fresh while it's open.
    LaunchedEffect(Unit) {
        while (true) {
            refresh()
            delay(30_000)
        }
    }

    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = newTitle,
                    onValueChange = { newTitle = it },
                    label = { Text("New task") },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    enabled = newTitle.isNotBlank(),
                    onClick = {
                        val title = newTitle.trim()
                        newTitle = ""
                        change { api.addTask(title, "") }
                    },
                ) { Icon(Icons.Default.Add, "Add") }
            }
        }
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    enabled = !reviewing,
                    onClick = {
                        reviewing = true
                        reviewMessage = null
                        scope.launch {
                            reviewMessage = try {
                                val review = api.reviewTasks()
                                when {
                                    review.status == "error" -> review.error ?: "Review failed"
                                    review.message.isNullOrBlank() -> "Nothing new to suggest right now."
                                    else -> review.message
                                }
                            } catch (e: Exception) {
                                e.message ?: e.toString()
                            }
                            reviewing = false
                            refresh()
                        }
                    },
                ) {
                    if (reviewing) CircularProgressIndicator(Modifier.size(18.dp)) else Icon(Icons.Default.AutoAwesome, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (reviewing) "Claude is going over your tasks…" else "Ask Claude for suggestions")
                }
                reviewMessage?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }

        val doing = tasks.filter { it.status == "doing" }
        val todo = tasks.filter { it.status == "todo" }
        val done = tasks.filter { it.status == "done" }.sortedByDescending { it.done }
        if (doing.isNotEmpty()) {
            item { Text("In progress", style = MaterialTheme.typography.titleMedium) }
            items(doing, key = { it.id }) { t -> TaskCard(t, onEdit = { editing = t }, onStatus = { s -> change { api.updateTask(t.id, status = s) } }) }
        }
        if (todo.isNotEmpty()) {
            item { Text("To do", style = MaterialTheme.typography.titleMedium) }
            items(todo, key = { it.id }) { t -> TaskCard(t, onEdit = { editing = t }, onStatus = { s -> change { api.updateTask(t.id, status = s) } }) }
        }
        if (tasks.isEmpty() && error == null) {
            item { Text("No tasks yet. Add one above.", style = MaterialTheme.typography.bodyMedium) }
        }
        if (done.isNotEmpty()) {
            item {
                TextButton(onClick = { showDone = !showDone }) {
                    Text(if (showDone) "Hide done (${done.size})" else "Show done (${done.size})")
                }
            }
            if (showDone) {
                items(done, key = { it.id }) { t -> TaskCard(t, onEdit = { editing = t }, onStatus = { s -> change { api.updateTask(t.id, status = s) } }) }
            }
        }
    }

    editing?.let { t ->
        EditTaskDialog(
            task = t,
            onDismiss = { editing = null },
            onSave = { title, notes ->
                editing = null
                change { api.updateTask(t.id, title = title, notes = notes) }
            },
            onDelete = {
                editing = null
                change { api.deleteTask(t.id) }
            },
        )
    }
}

@Composable
private fun TaskCard(task: TaskItem, onEdit: () -> Unit, onStatus: (String) -> Unit) {
    val done = task.status == "done"
    Card(Modifier.fillMaxWidth().clickable(onClick = onEdit)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                task.title,
                style = MaterialTheme.typography.titleSmall,
                textDecoration = if (done) TextDecoration.LineThrough else null,
            )
            if (!task.notes.isNullOrBlank()) Text(task.notes, style = MaterialTheme.typography.bodySmall)
            if (!done && !task.suggestion.isNullOrBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = CardDefaults.shape,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp))
                        Text(task.suggestion, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                STATUSES.forEach { (status, label) ->
                    FilterChip(
                        selected = task.status == status,
                        onClick = { if (task.status != status) onStatus(status) },
                        label = { Text(label) },
                    )
                }
            }
        }
    }
}

@Composable
private fun EditTaskDialog(task: TaskItem, onDismiss: () -> Unit, onSave: (String, String) -> Unit, onDelete: () -> Unit) {
    var title by rememberSaveable(task.id) { mutableStateOf(task.title) }
    var notes by rememberSaveable(task.id) { mutableStateOf(task.notes.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit task") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("Task") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notes") },
                    supportingText = { Text("Context for Claude too: what's blocking, deadlines, ideas") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(enabled = title.isNotBlank(), onClick = { onSave(title.trim(), notes.trim()) }) { Text("Save") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDelete) { Text("Delete", color = MaterialTheme.colorScheme.error) }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
