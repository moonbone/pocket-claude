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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.ApiException
import dev.moonbone.pocketclaude.TaskItem
import dev.moonbone.pocketclaude.TaskMessage
import dev.moonbone.pocketclaude.tasks.TasksWidget
import kotlinx.coroutines.CancellationException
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

/**
 * One task as a chat with Claude: the conversation, the answer appearing as it's written, and
 * the task's status and notes above it.
 */
@Composable
private fun TaskDetail(id: String, onBack: () -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var task by remember(id) { mutableStateOf<TaskItem?>(null) }
    var error by remember(id) { mutableStateOf<String?>(null) }
    var draft by rememberSaveable(id) { mutableStateOf("") }
    // The owner's message, shown at once, until the server has it.
    var sending by remember(id) { mutableStateOf<String?>(null) }
    // The answer so far, and what Claude is doing when it isn't writing.
    var partial by remember(id) { mutableStateOf("") }
    var activity by remember(id) { mutableStateOf<String?>(null) }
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
        }
    }

    fun show(fresh: TaskItem) {
        task = fresh
        error = null
        if (fresh.replying) {
            // The server has the owner's message: it's in the thread now.
            sending = null
        } else {
            partial = ""
            activity = null
        }
    }

    fun change(block: suspend () -> TaskItem) {
        scope.launch {
            try {
                show(block())
                TasksWidget.refresh(context)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
        }
    }

    fun send() {
        val text = draft.trim()
        draft = ""
        sending = text
        scope.launch {
            listState.scrollToItem(0)
            try {
                val sent = api.sendTaskMessage(id, text)
                // On a slow connection the stream may be ahead of this answer.
                if ((task?.thread?.lastOrNull()?.at ?: "") <= (sent.thread.lastOrNull()?.at ?: "")) show(sent)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Not sent: give the text back, unless the owner is already writing another.
                if (draft.isBlank()) draft = text
                error = e.message ?: e.toString()
            }
            sending = null
        }
    }

    // While the screen is showing: the server's stream, opened again whenever it ends. With no
    // stream (an older server, a network that won't hold one) this polls, as fast as an answer
    // needs.
    LaunchedEffect(id) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch {
                try {
                    api.openTask(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Only a head start: the answer comes without it too.
                }
            }
            while (true) {
                activity = null
                try {
                    api.taskEvents(id).collect { event ->
                        when (event.type) {
                            "task" -> event.task?.let { show(it) } ?: onBack()
                            "text" -> partial = partial.take(event.from) + event.text
                            "activity" -> activity = event.activity
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The poll below says what's wrong, if anything is.
                }
                try {
                    show(api.task(id))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    error = e.message ?: e.toString()
                }
                delay(if (task?.replying == true) 1000 else 5000)
            }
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
    // The summary stands in for the messages it covers; they open on request.
    val summary = t?.summary
    val covered = if (summary?.through != null) thread.count { (it.at ?: "") <= summary.through } else 0
    val messages = if (showCovered) thread else thread.drop(covered)
    val replying = t?.replying == true || sending != null

    Column(Modifier.fillMaxSize().imePadding()) {
        // The tab's content runs under the status bar (each tab's top bar makes room for it), so
        // this header, which isn't a top bar, makes its own.
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.statusBarsPadding().padding(horizontal = 4.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text(
                t?.title ?: "Task",
                style = contentDirection(MaterialTheme.typography.titleMedium),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (t != null) StatusMenu(t) { s -> change { api.updateTask(id, status = s) } }
            IconButton(enabled = t != null, onClick = { editing = true }) { Icon(Icons.Default.Edit, "Edit") }
            IconButton(enabled = t != null, onClick = { deleting = true }) { Icon(Icons.Default.Delete, "Delete task") }
        }
        // From the bottom up, newest first: the list stays at the end while an answer grows, and
        // stays where it is when the owner has scrolled up to read.
        LazyColumn(
            state = listState,
            reverseLayout = true,
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            (error ?: t?.replyError?.takeIf { !replying })?.let { message ->
                item(key = "error") { Text(message, color = MaterialTheme.colorScheme.error) }
            }
            if (replying) item(key = "answer") { AnswerInProgress(partial, activity) }
            sending?.let { text -> item(key = "sending") { MessageRow(TaskMessage("owner", text)) } }
            items(messages.size, key = { "m${thread.size - 1 - it}" }) { MessageRow(messages[messages.size - 1 - it]) }
            if (covered > 0) {
                item(key = "covered") {
                    TextButton(onClick = { showCovered = !showCovered }) {
                        Text(if (showCovered) "Hide the $covered earlier messages" else "Show the $covered earlier messages")
                    }
                }
            }
            summary?.let { item(key = "summary") { SummaryCard(it) } }
            if (t != null && thread.isEmpty() && !replying) {
                item(key = "hint") {
                    Text(
                        "Write here what you did, what's blocking you or what you need, and Claude will help with the next step.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            t?.notes?.takeIf { it.isNotBlank() }?.let { notes ->
                item(key = "notes") {
                    SelectionContainer {
                        Text(
                            linkified(notes),
                            style = contentDirection(MaterialTheme.typography.bodyMedium),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }
        Row(
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                placeholder = { Text("Message Claude") },
                textStyle = contentDirection(LocalTextStyle.current),
                shape = RoundedCornerShape(28.dp),
                maxLines = 6,
                modifier = Modifier.weight(1f),
            )
            if (replying) {
                FilledIconButton(
                    // Until the server has the message there is nothing to stop.
                    enabled = sending == null,
                    onClick = {
                        scope.launch {
                            try {
                                api.stopTaskReply(id)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // 409: the answer was finished just before.
                                if ((e as? ApiException)?.code != 409) error = e.message ?: e.toString()
                            }
                        }
                    },
                    modifier = Modifier.padding(bottom = 4.dp).size(48.dp),
                ) { Icon(Icons.Default.Stop, "Stop") }
            } else {
                FilledIconButton(
                    enabled = t != null && draft.isNotBlank(),
                    onClick = { send() },
                    modifier = Modifier.padding(bottom = 4.dp).size(48.dp),
                ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            }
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

/** The task's status, small enough for the top of the chat; a tap opens the choices. */
@Composable
private fun StatusMenu(task: TaskItem, onStatus: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        AssistChip(
            onClick = { open = true },
            label = { Text(STATUSES.firstOrNull { it.first == task.status }?.second ?: task.status) },
            trailingIcon = { Icon(Icons.Default.ArrowDropDown, "Change status", Modifier.size(18.dp)) },
        )
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            STATUSES.forEach { (status, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    trailingIcon = { if (status == task.status) Icon(Icons.Default.Check, "Current") },
                    onClick = {
                        open = false
                        if (status != task.status) onStatus(status)
                    },
                )
            }
        }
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
            SelectionContainer {
                Text(linkified(summary.text), style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/** The owner's words in a bubble; Claude's as plain text across the screen, easier to read when long. */
@Composable
private fun MessageRow(message: TaskMessage) {
    if (message.from == "owner") {
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(20.dp),
                modifier = Modifier.widthIn(max = 320.dp),
            ) {
                // Long press selects, so a message or part of it can be copied.
                SelectionContainer(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(linkified(message.text), style = contentDirection(MaterialTheme.typography.bodyLarge))
                }
            }
        }
    } else {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Research the assistant did on its own, apart from the replies in this conversation.
            if (message.from == "agent") {
                Text("Assistant's research", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            SelectionContainer {
                Text(linkified(message.text), style = contentDirection(MaterialTheme.typography.bodyLarge), modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

/** Claude's answer as it's written, and under it what Claude is doing while there's nothing new to read. */
@Composable
private fun AnswerInProgress(partial: String, activity: String?) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Links become tappable once the answer is whole: half an address would open the wrong page.
        if (partial.isNotEmpty()) {
            Text(partial, style = contentDirection(MaterialTheme.typography.bodyLarge), modifier = Modifier.fillMaxWidth())
        }
        if (partial.isEmpty() || activity != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                Text(
                    "${activity ?: "Thinking"}…",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
