package dev.moonbone.pocketclaude.ui

import androidx.compose.material.icons.filled.Delete
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.statusBarsPadding
import dev.moonbone.pocketclaude.TaskSummary
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Mail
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
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.TaskItem
import dev.moonbone.pocketclaude.TaskMessage
import dev.moonbone.pocketclaude.tasks.TasksWidget
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val STATUSES = listOf("todo" to "To do", "doing" to "Doing", "done" to "Done")

@Composable
fun TasksScreen(open: String? = null, onOpened: () -> Unit = {}) {
    var openId by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(open) {
        if (open != null) {
            openId = open
            onOpened()
        }
    }
    val id = openId
    when (id) {
        null -> Column {
            TabTopBar("Tasks")
            TaskList(onOpen = { openId = it })
        }
        INBOX -> InboxScreen(onBack = { openId = null })
        else -> TaskDetail(id, onBack = { openId = null })
    }
}

@Composable
private fun TaskList(onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    var tasks by remember { mutableStateOf<List<TaskItem>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }
    var newTitle by rememberSaveable { mutableStateOf("") }
    var showDone by rememberSaveable { mutableStateOf(false) }
    var reviewing by remember { mutableStateOf(false) }
    var reviewMessage by remember { mutableStateOf<String?>(null) }
    var fromInbox by remember { mutableStateOf(0) }

    suspend fun refresh() {
        try {
            tasks = api.tasks()
            fromInbox = api.inboxProposals().size
            error = null
            TasksWidget.publish(context, tasks)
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
                OutlinedButton(onClick = { onOpen(INBOX) }) {
                    Icon(Icons.Default.Mail, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (fromInbox > 0) "Tasks from your inbox ($fromInbox)" else "Tasks from your inbox")
                }
            }
        }
        error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }

        val doing = tasks.filter { it.status == "doing" }
        val todo = tasks.filter { it.status == "todo" }
        val done = tasks.filter { it.status == "done" }.sortedByDescending { it.done }
        val card: @Composable (TaskItem) -> Unit = { t ->
            TaskCard(t, onOpen = { onOpen(t.id) }, onStatus = { s -> change { api.updateTask(t.id, status = s) } })
        }
        if (doing.isNotEmpty()) {
            item { Text("In progress", style = MaterialTheme.typography.titleMedium) }
            items(doing, key = { it.id }) { card(it) }
        }
        if (todo.isNotEmpty()) {
            item { Text("To do", style = MaterialTheme.typography.titleMedium) }
            items(todo, key = { it.id }) { card(it) }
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
            if (showDone) items(done, key = { it.id }) { card(it) }
        }
    }
}

@Composable
private fun StatusChips(task: TaskItem, onStatus: (String) -> Unit) {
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

@Composable
private fun TaskCard(task: TaskItem, onOpen: () -> Unit, onStatus: (String) -> Unit) {
    val done = task.status == "done"
    Card(Modifier.fillMaxWidth().clickable(onClick = onOpen)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                task.title,
                style = MaterialTheme.typography.titleSmall,
                textDecoration = if (done) TextDecoration.LineThrough else null,
            )
            if (!task.notes.isNullOrBlank()) Text(task.notes, style = MaterialTheme.typography.bodySmall)
            if (task.replying) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp))
                    Text("Claude is answering…", style = MaterialTheme.typography.bodySmall)
                }
            } else if (!done && !task.suggestion.isNullOrBlank()) {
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
            StatusChips(task, onStatus)
        }
    }
}

/** One task: its status, notes, and the conversation with Claude about it. */
@Composable
private fun TaskDetail(id: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    var task by remember { mutableStateOf<TaskItem?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by rememberSaveable(id) { mutableStateOf("") }
    var editing by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    BackHandler(onBack = onBack)

    fun delete() {
        scope.launch {
            try {
                api.deleteTask(id)
                TasksWidget.refresh(context)
                onBack()
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
        }
    }

    fun change(block: suspend () -> TaskItem?) {
        scope.launch {
            try {
                block()?.let { task = it }
                error = null
                TasksWidget.refresh(context)
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
        }
    }

    // Polls fast while Claude is answering, slowly otherwise (the hourly review can add to the
    // thread). Keyed on `replying` so sending a message switches to fast polling right away.
    LaunchedEffect(id, task?.replying) {
        while (true) {
            try {
                task = api.task(id)
                error = null
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            delay(if (task?.replying == true) 2000 else 30_000)
        }
    }

    val t = task
    var showCovered by remember(id) { mutableStateOf(false) }
    // Tasks from before threads existed have a suggestion but no thread: show it as the first message.
    val thread = when {
        t == null -> emptyList()
        t.thread.isEmpty() && !t.suggestion.isNullOrBlank() -> listOf(TaskMessage("claude", t.suggestion, t.suggested))
        else -> t.thread
    }
    LaunchedEffect(thread.size, t?.replying) {
        if (thread.isNotEmpty()) listState.animateScrollToItem(listState.layoutInfo.totalItemsCount - 1)
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        // The tab's content runs under the status bar (each tab's top bar makes room for it), so
        // this header, which isn't a top bar, makes its own.
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.statusBarsPadding().padding(horizontal = 4.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text(
                t?.title ?: "Task",
                style = contentDirection(MaterialTheme.typography.titleLarge),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            IconButton(enabled = t != null, onClick = { editing = true }) { Icon(Icons.Default.Edit, "Edit") }
            IconButton(enabled = t != null, onClick = { deleting = true }) { Icon(Icons.Default.Delete, "Delete task") }
        }
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f),
        ) {
            if (t != null) {
                item { StatusChips(t) { s -> change { api.updateTask(id, status = s) } } }
                if (!t.notes.isNullOrBlank()) item { SelectionContainer { Text(linkified(t.notes), style = MaterialTheme.typography.bodyMedium) } }
                if (thread.isEmpty() && !t.replying) {
                    item {
                        Text(
                            "Write here what you did, what's blocking you or what you need, and Claude will help with the next step.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                // The summary stands in for the messages it covers; they open on request.
                val summary = t.summary
                val covered = if (summary?.through != null) thread.filter { (it.at ?: "") <= summary.through } else emptyList()
                if (summary != null) {
                    item { SummaryCard(summary) }
                    if (covered.isNotEmpty()) {
                        item {
                            TextButton(onClick = { showCovered = !showCovered }) {
                                Text(if (showCovered) "Hide the ${covered.size} earlier messages" else "Show the ${covered.size} earlier messages")
                            }
                        }
                    }
                }
                items(if (showCovered || summary == null) thread else thread - covered.toSet()) { MessageBubble(it) }
                if (t.replying) {
                    item {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CircularProgressIndicator(Modifier.size(16.dp))
                            Text("Claude is answering…", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                t.replyError?.takeIf { !t.replying }?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
            }
            error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        }
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp, bottom = 8.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("Reply or add a note…") },
                maxLines = 5,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                enabled = t != null && !t.replying && draft.isNotBlank(),
                onClick = {
                    val text = draft.trim()
                    draft = ""
                    change { api.sendTaskMessage(id, text) }
                },
            ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
        }
    }

    if (editing && t != null) {
        EditTaskDialog(
            task = t,
            onDismiss = { editing = false },
            onSave = { title, notes ->
                editing = false
                change { api.updateTask(id, title = title, notes = notes) }
            },
            onDelete = {
                editing = false
                delete()
            },
        )
    }

    // Deleting can't be undone (the conversation goes with it), so it asks first.
    if (deleting && t != null) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Text("Delete this task?") },
            text = { Text(t.title + "\n\nIts conversation with Claude is deleted too.", style = contentDirection(MaterialTheme.typography.bodyMedium)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = false
                    delete()
                }) { Text("Delete", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Cancel") } },
        )
    }
}

/** The conversation so far, summed up by the assistant twice a week. */
@Composable
private fun SummaryCard(summary: TaskSummary) {
    Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = CardDefaults.shape, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                "Summary so far" + (summary.at?.take(10)?.let { " · $it" } ?: ""),
                style = MaterialTheme.typography.labelMedium,
            )
            SelectionContainer { Text(linkified(summary.text), style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

@Composable
private fun MessageBubble(message: TaskMessage) {
    val mine = message.from == "owner"
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
            shape = CardDefaults.shape,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!mine) Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // Research the assistant did on its own, apart from the replies in this conversation.
                    if (message.from == "agent") Text("Assistant's research", style = MaterialTheme.typography.labelMedium)
                    // Long press selects, so a reply or part of it can be copied.
                    SelectionContainer { Text(linkified(message.text), style = MaterialTheme.typography.bodyMedium) }
                }
            }
        }
    }
}

// A full URL, or an address Claude wrote without the scheme ("clubmed.co.il/l/ski",
// "gov.il"): a domain ending in a common TLD, not part of an email address.
private val LINK = Regex(
    """(?:https?://|www\.)[^\s<>"]+|(?<![@\w.])[a-z0-9][a-z0-9-]*(?:\.[a-z0-9-]+)*\.(?:com|net|org|io|il|new|app|dev|ai)(?![\w-])(?![\w.-]*@)(?:/[^\s<>"]*)?""",
    RegexOption.IGNORE_CASE,
)

/** The text with every link in it underlined and tappable: it opens in the browser or its app. */
@Composable
internal fun linkified(text: String): AnnotatedString {
    val uriHandler = LocalUriHandler.current
    val style = TextLinkStyles(SpanStyle(color = MaterialTheme.colorScheme.primary, textDecoration = TextDecoration.Underline))
    return buildAnnotatedString {
        append(text)
        for (match in LINK.findAll(text)) {
            // Trailing punctuation is usually the sentence's, not the link's.
            val link = match.value.trimEnd('.', ',', ')', ']', '\'', '»', ':', ';', '!', '?')
            val url = if (link.startsWith("http", ignoreCase = true)) link else "https://$link"
            addLink(
                LinkAnnotation.Url(url, style) { runCatching { uriHandler.openUri(url) } },
                match.range.first,
                match.range.first + link.length,
            )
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
