package dev.moonbone.pocketclaude.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Login
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.EditCalendar
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.ShoppingCart
import androidx.compose.material.icons.filled.TaskAlt
import androidx.compose.material.icons.filled.WbSunny
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.ApiException
import dev.moonbone.pocketclaude.Prefs
import dev.moonbone.pocketclaude.agent.AgentAction
import dev.moonbone.pocketclaude.agent.AgentNotifier
import dev.moonbone.pocketclaude.agent.AgentReminder
import dev.moonbone.pocketclaude.agent.AgentRun
import dev.moonbone.pocketclaude.agent.AgentState
import dev.moonbone.pocketclaude.agent.ApproveEdit
import dev.moonbone.pocketclaude.agent.FeedItem
import dev.moonbone.pocketclaude.agent.MemoryEntry
import dev.moonbone.pocketclaude.agent.Place
import dev.moonbone.pocketclaude.agent.PlaceFences
import dev.moonbone.pocketclaude.agent.Places
import dev.moonbone.pocketclaude.agent.ReminderAlarms
import dev.moonbone.pocketclaude.agent.ReminderPlace
import dev.moonbone.pocketclaude.agent.calendarSpan
import dev.moonbone.pocketclaude.agent.calendarTime
import dev.moonbone.pocketclaude.agent.localTime
import dev.moonbone.pocketclaude.agent.text
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import java.io.IOException

/**
 * What outlives the screen: the tab is left and entered again, and an email body the owner is
 * editing, an approval being executed or a run being waited for must not be lost with it.
 */
private object AgentUi {
    /** The owner's edits of an action's text, by "<action id>/subject" and "<action id>/body". */
    val edits = mutableStateMapOf<String, String>()
    /** Actions approved from here, followed until done or failed (the server doesn't list done ones). */
    val tracked = mutableStateMapOf<String, AgentAction>()
    /** The cycle started by "Run now" or by a message, waited for. */
    val run = mutableStateOf<AgentRun?>(null)
    /** How the last waited-for cycle ended. */
    val runNote = mutableStateOf<String?>(null)
}

private const val MAX_MESSAGE = 4000
private const val MAX_FEED = 300

/**
 * The agent: its on/off switch and runs, the approvals waiting for the owner, reminders, what it
 * remembers, and its feed of notes, briefs, results and the conversation with the owner.
 */
@Composable
fun AgentScreen(onOpenTask: (String) -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val prefs = remember { Prefs(context) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    var state by remember { mutableStateOf<AgentState?>(null) }
    // Oldest first, as the server sends it; shown reversed.
    var feed by remember { mutableStateOf<List<FeedItem>>(emptyList()) }
    var seq by remember { mutableLongStateOf(-1L) }
    var noAgent by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    var toggling by remember { mutableStateOf(false) }
    var showMemory by rememberSaveable { mutableStateOf(false) }
    var showPlaces by rememberSaveable { mutableStateOf(false) }
    var showPayments by rememberSaveable { mutableStateOf(false) }
    var places by remember { mutableStateOf(Places.load(context)) }
    // Actions, reminders and memory entries with a request on its way: their buttons are off meanwhile.
    val busy = remember { mutableStateListOf<String>() }
    val actionErrors = remember { mutableStateMapOf<String, String>() }
    // Wakes the refresh loop early: after a change, or when the owner taps refresh.
    val poke = remember { Channel<Unit>(Channel.CONFLATED) }
    val run by AgentUi.run
    val runNote by AgentUi.runNote

    suspend fun refresh() {
        try {
            val since = seq.takeIf { it >= 0 }
            var s = api.agent(since)
            // The server's data started over: load it all again.
            if (since != null && s.seq < since) s = api.agent()
            feed = if (since == null || s.seq < since) {
                s.feed
            } else {
                val known = feed.map { it.id }.toSet()
                (feed + s.feed.filter { it.id !in known }).takeLast(MAX_FEED)
            }
            seq = s.seq
            state = s
            noAgent = false
            error = null
            ReminderAlarms.sync(context, s.reminders)
            PlaceFences.sync(context, s.reminders, Places.load(context))
            // Seen on screen, so the sync worker doesn't notify it later.
            if (AgentNotifier.screenVisible) prefs.agentSeq = maxOf(prefs.agentSeq, s.seq)
        } catch (e: ApiException) {
            if (e.code == 404) noAgent = true else error = e.message
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
    }

    fun busyNow(): Boolean {
        val s = state
        return run != null || s?.running == true || s?.actions?.any { it.state == "running" } == true ||
            AgentUi.tracked.values.any { it.state == "running" }
    }

    // Only while the screen is on screen: every 20 s, every 4 s while something is running.
    LaunchedEffect(Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            AgentNotifier.screenVisible = true
            AgentNotifier.cancelFeed(context)
            try {
                coroutineScope {
                    // Approved actions, followed until they're executed.
                    launch {
                        while (true) {
                            delay(3000)
                            for (a in AgentUi.tracked.values.filter { it.state == "running" }) {
                                try {
                                    val now = api.agentAction(a.id)
                                    AgentUi.tracked[a.id] = now
                                    if (now.state == "done") {
                                        AgentUi.edits.remove("${a.id}/subject")
                                        AgentUi.edits.remove("${a.id}/body")
                                    }
                                    if (now.state != "running") poke.trySend(Unit)
                                } catch (e: Exception) {
                                    // Tried again in 3 s.
                                }
                            }
                        }
                    }
                    while (true) {
                        refresh()
                        val wait = when {
                            noAgent -> 5 * 60_000L
                            busyNow() -> 4000L
                            else -> 20_000L
                        }
                        withTimeoutOrNull(wait) { poke.receive() }
                    }
                }
            } finally {
                AgentNotifier.screenVisible = false
            }
        }
    }

    // Waits out the cycle started here, then says how it ended and refreshes.
    LaunchedEffect(run?.id) {
        var r = run ?: return@LaunchedEffect
        var failures = 0
        val deadline = System.currentTimeMillis() + 15 * 60_000
        while (r.status == "running" && System.currentTimeMillis() < deadline) {
            delay(3000)
            try {
                r = api.agentRun(r.id)
                failures = 0
            } catch (e: IOException) {
                if (e is ApiException || ++failures >= 5) break
            }
        }
        AgentUi.runNote.value = when (r.status) {
            "error" -> r.error ?: "The run failed"
            "done" -> r.summary?.takeIf { it.isNotBlank() }
            else -> null
        }
        AgentUi.run.value = null
        poke.trySend(Unit)
    }

    /** [answer] carries what a purchase_login or purchase_code card asked for; nothing else uses it. */
    fun approve(a: AgentAction, answer: ApproveEdit? = null) {
        if (a.id in busy) return
        busy += a.id
        actionErrors.remove(a.id)
        val subject = AgentUi.edits["${a.id}/subject"]?.takeIf { a.kind == "email" && it != a.field("subject") }
        val body = AgentUi.edits["${a.id}/body"]?.takeIf { (a.kind == "email" || a.kind == "email_reply") && it != a.field("body") }
        // The owner went through the "may already have been sent" dialog for this one.
        val confirmRetry = (a.state == "failed" && a.needsCheck).takeIf { it }
        val edit = ApproveEdit(subject, body, confirmRetry, username = answer?.username, password = answer?.password, code = answer?.code)
        scope.launch {
            try {
                AgentUi.tracked[a.id] = api.approveAgentAction(a.id, edit)
            } catch (e: Exception) {
                actionErrors[a.id] = when ((e as? ApiException)?.code) {
                    429 -> "Today's limit of executed actions is reached. ${e.message}"
                    409 -> "Already decided: ${e.message}"
                    else -> e.message ?: e.toString()
                }
            }
            busy -= a.id
            poke.trySend(Unit)
        }
    }

    fun dismiss(a: AgentAction) {
        if (a.id in busy) return
        busy += a.id
        actionErrors.remove(a.id)
        scope.launch {
            try {
                api.dismissAgentAction(a.id)
                AgentUi.tracked.remove(a.id)
                AgentUi.edits.remove("${a.id}/subject")
                AgentUi.edits.remove("${a.id}/body")
                state = state?.let { s -> s.copy(actions = s.actions.filter { it.id != a.id }) }
            } catch (e: Exception) {
                actionErrors[a.id] = e.message ?: e.toString()
            }
            busy -= a.id
            poke.trySend(Unit)
        }
    }

    fun deleteReminder(r: AgentReminder) {
        if (r.id in busy) return
        busy += r.id
        scope.launch {
            try {
                api.deleteAgentReminder(r.id)
                state = state?.let { s -> s.copy(reminders = s.reminders.filter { it.id != r.id }) }
                state?.let { ReminderAlarms.sync(context, it.reminders) }
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            busy -= r.id
        }
    }

    fun deleteMemory(m: MemoryEntry) {
        if (m.id in busy) return
        busy += m.id
        scope.launch {
            try {
                api.deleteAgentMemory(m.id)
                state = state?.let { s -> s.copy(memory = s.memory.filter { it.id != m.id }) }
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            busy -= m.id
        }
    }

    val s = state
    // The server's view, except where an action approved here has finished (a done one is no longer listed).
    val serverActions = s?.actions.orEmpty()
    val serverIds = serverActions.map { it.id }.toSet()
    val actions = serverActions.map { a -> AgentUi.tracked[a.id]?.takeIf { it.state == "done" || it.state == "failed" } ?: a } +
        AgentUi.tracked.values.filter { it.id !in serverIds && it.state in setOf("running", "done", "failed") }
    val lastTalk = feed.lastOrNull { it.kind == "owner" || it.kind == "reply" }
    val thinking = (run != null || s?.running == true) && lastTalk?.kind == "owner"

    if (showPayments) {
        PaymentsScreen(onBack = { showPayments = false })
        return
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f),
        ) {
            item(key = "status") {
                StatusHeader(
                    state = s,
                    noAgent = noAgent,
                    running = run != null || s?.running == true,
                    starting = starting,
                    toggling = toggling,
                    note = runNote,
                    onToggle = { on ->
                        toggling = true
                        scope.launch {
                            try {
                                api.setAgentEnabled(on)
                                state = state?.copy(enabled = on)
                            } catch (e: Exception) {
                                error = e.message ?: e.toString()
                            }
                            toggling = false
                            poke.trySend(Unit)
                        }
                    },
                    onRun = {
                        starting = true
                        AgentUi.runNote.value = null
                        scope.launch {
                            try {
                                AgentUi.run.value = api.startAgentRun()
                            } catch (e: Exception) {
                                AgentUi.runNote.value = if ((e as? ApiException)?.code == 409) {
                                    "The assistant is paused. Switch it on to run it."
                                } else {
                                    e.message ?: e.toString()
                                }
                            }
                            starting = false
                            poke.trySend(Unit)
                        }
                    },
                    onRefresh = { poke.trySend(Unit) },
                )
            }
            error?.let { item(key = "error") { Text(it, color = MaterialTheme.colorScheme.error) } }
            if (noAgent) return@LazyColumn
            if (s == null) {
                if (error == null) item(key = "loading") { CircularProgressIndicator() }
                return@LazyColumn
            }

            if (actions.isNotEmpty()) {
                item(key = "actions-title") { Text("Waiting for your approval", style = MaterialTheme.typography.titleMedium) }
                items(actions, key = { "action-${it.id}" }) { a ->
                    ActionCard(
                        action = a,
                        busy = a.id in busy,
                        requestError = actionErrors[a.id],
                        onApprove = { approve(a, it) },
                        onDismiss = { dismiss(a) },
                        onClose = { AgentUi.tracked.remove(a.id) },
                        onOpenTask = onOpenTask,
                    )
                }
            }

            if (s.reminders.isNotEmpty()) {
                item(key = "reminders-title") { Text("Reminders", style = MaterialTheme.typography.titleMedium) }
                items(s.reminders, key = { "reminder-${it.id}" }) { r ->
                    ReminderRow(r, places, busy = r.id in busy, onDelete = { deleteReminder(r) })
                }
            }

            item(key = "places-title") {
                TextButton(onClick = { showPlaces = !showPlaces }) {
                    Text(if (showPlaces) "Hide places" else "Places for reminders (${places.size})")
                }
            }
            if (showPlaces) item(key = "places") { PlacesSection(places, onPlaces = { places = it }) }

            item(key = "payments") {
                TextButton(onClick = { showPayments = true }) { Text("Payment history") }
            }

            item(key = "memory-title") {
                TextButton(onClick = { showMemory = !showMemory }) {
                    Text(
                        if (showMemory) "Hide what the assistant remembers" else "What the assistant remembers (${s.memory.size})",
                    )
                }
            }
            if (showMemory) {
                if (s.memory.isEmpty()) {
                    item(key = "memory-empty") { Text("Nothing yet. It remembers what you tell it in a message.", style = MaterialTheme.typography.bodySmall) }
                }
                items(s.memory, key = { "memory-${it.id}" }) { m ->
                    MemoryRow(m, busy = m.id in busy, onDelete = { deleteMemory(m) })
                }
            }

            item(key = "feed-title") { Text("Feed", style = MaterialTheme.typography.titleMedium) }
            if (thinking) {
                item(key = "thinking") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp))
                        Text("The assistant is thinking…", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            if (feed.isEmpty()) {
                item(key = "feed-empty") {
                    Text("Nothing here yet. The assistant writes here when it runs, or when you write to it below.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            items(feed.asReversed(), key = { "feed-${it.id.ifEmpty { it.seq.toString() }}" }) { item ->
                FeedEntry(item, onOpenTask)
            }
        }
        if (!noAgent) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, end = 4.dp, bottom = 8.dp)) {
                OutlinedTextField(
                    value = draft,
                    onValueChange = { draft = it.take(MAX_MESSAGE) },
                    placeholder = { Text("Write to the assistant…") },
                    textStyle = contentDirection(MaterialTheme.typography.bodyLarge),
                    maxLines = 5,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    enabled = !sending && draft.isNotBlank() && s != null,
                    onClick = {
                        val text = draft.trim()
                        sending = true
                        scope.launch {
                            try {
                                val sent = api.sendAgentMessage(text)
                                draft = ""
                                sent.item?.let { mine -> if (feed.none { it.id == mine.id }) feed = feed + mine }
                                sent.run?.let { AgentUi.run.value = it }
                            } catch (e: Exception) {
                                // The draft stays, to send again.
                                error = e.message ?: e.toString()
                            }
                            sending = false
                            poke.trySend(Unit)
                        }
                    },
                ) {
                    if (sending) CircularProgressIndicator(Modifier.size(18.dp)) else Icon(Icons.AutoMirrored.Filled.Send, "Send")
                }
            }
        }
    }
}

/** Hebrew paragraphs right to left, English ones left to right, each by its own first letter. */
internal fun contentDirection(style: TextStyle) = style.copy(textDirection = TextDirection.Content)

@Composable
private fun StatusHeader(
    state: AgentState?,
    noAgent: Boolean,
    running: Boolean,
    starting: Boolean,
    toggling: Boolean,
    note: String?,
    onToggle: (Boolean) -> Unit,
    onRun: () -> Unit,
    onRefresh: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Assistant", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, "Refresh") }
            if (state != null) {
                Text(if (state.enabled) "On" else "Paused", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.width(8.dp))
                Switch(checked = state.enabled, enabled = !toggling, onCheckedChange = onToggle)
            }
        }
        if (noAgent) {
            Text(
                "This server has no assistant. It runs on the beta server; check the server URL in Settings.",
                style = MaterialTheme.typography.bodyMedium,
            )
            return@Column
        }
        if (state == null) return@Column
        if (running) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(Modifier.size(16.dp))
                Text("Working…", style = MaterialTheme.typography.bodySmall)
            }
        }
        val times = listOfNotNull(
            state.lastRun?.let { "Last run ${localTime(it)}" },
            state.nextRun?.takeIf { state.enabled }?.let { "next ${localTime(it)}" },
        )
        if (times.isNotEmpty()) Text(times.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        OutlinedButton(enabled = !running && !starting && state.enabled, onClick = onRun) {
            if (starting) CircularProgressIndicator(Modifier.size(18.dp)) else Icon(Icons.Default.PlayArrow, null)
            Spacer(Modifier.width(8.dp))
            Text("Run now")
        }
        note?.let { SelectionContainer { Text(it, style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth()) } }
    }
}

/**
 * A labelled value from an action's payload, shown in full and selectable. Plain text unless
 * [links]: the payload was written by a model that had read email and calendar invitations, so a
 * link in it could be someone else's; only a link the app builds itself is made tappable.
 */
@Composable
internal fun Field(label: String, value: String, links: Boolean = false) {
    if (value.isBlank()) return
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer {
            Text(if (links) linkified(value) else AnnotatedString(value), style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth())
        }
    }
}

/** A payload text the owner may change before approving; the edit is kept in [AgentUi.edits], so a refresh can't undo it. */
@Composable
private fun EditableField(label: String, key: String, original: String, enabled: Boolean, singleLine: Boolean = false) {
    val value = AgentUi.edits[key] ?: original
    val edited = value != original
    OutlinedTextField(
        value = value,
        onValueChange = { AgentUi.edits[key] = it },
        label = { Text(label) },
        enabled = enabled,
        singleLine = singleLine,
        minLines = if (singleLine) 1 else 4,
        textStyle = contentDirection(MaterialTheme.typography.bodyMedium),
        supportingText = if (edited) {
            { Text("Edited: your text is what will be sent") }
        } else {
            null
        },
        trailingIcon = if (edited && enabled) {
            { IconButton(onClick = { AgentUi.edits.remove(key) }) { Icon(Icons.Default.Close, "Undo the edit") } }
        } else {
            null
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

private val CHANGE_LABELS = mapOf("title" to "Title", "start" to "Start", "end" to "End", "location" to "Where", "description" to "Description")

@Composable
private fun ActionCard(
    action: AgentAction,
    busy: Boolean,
    requestError: String?,
    onApprove: (ApproveEdit?) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
    onOpenTask: (String) -> Unit,
) {
    val a = action
    val editable = a.approvable && !busy
    // Failed, but the tool may have been called: approving again could send it twice.
    val mayHaveGone = a.state == "failed" && a.needsCheck
    val isMail = a.kind == "email" || a.kind == "email_reply"
    val isPurchase = a.kind == "purchase"
    val host = a.field("host")
    var confirming by remember(a.id) { mutableStateOf(false) }
    // A shop's sign-in or code: only in this card's memory, and cleared once sent.
    var username by remember(a.id) { mutableStateOf("") }
    var password by remember(a.id) { mutableStateOf("") }
    var code by remember(a.id) { mutableStateOf("") }
    val (icon, kindLabel, normalLabel) = when (a.kind) {
        "email" -> Triple(Icons.Default.Mail, "New email", "Approve & send")
        "email_reply" -> Triple(Icons.Default.Mail, "Reply to an email", "Approve & send")
        "event" -> Triple(Icons.Default.Event, "New calendar event", "Approve & create")
        "event_update" -> Triple(Icons.Default.EditCalendar, "Change a calendar event", "Approve & update")
        "kids_transaction" -> Triple(Icons.Default.Savings, "Kids Cash: record money", "Approve & record")
        "kids_balance" -> Triple(Icons.Default.Savings, "Kids Cash: set a balance", "Approve & set")
        "purchase" -> Triple(Icons.Default.ShoppingCart, if (a.payload["bill"] != null) "Pay a bill" else "Buy online", "Approve & pay")
        "purchase_login" -> Triple(Icons.AutoMirrored.Filled.Login, "Sign in to a shop", "Save & continue")
        "purchase_code" -> Triple(Icons.Default.Password, "Verification code", "Send code")
        else -> Triple(Icons.Default.HourglassTop, a.kind.ifBlank { "Action" }, "Approve")
    }
    val approveLabel = when {
        !mayHaveGone -> normalLabel
        isMail -> "Send again anyway"
        else -> "Try again anyway"
    }
    if (confirming && isPurchase) {
        // Paying is the one approval that spends money: always asked again, with the amount and the shop.
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Pay ${a.field("total")} ${a.field("currency")} at $host?") },
            text = {
                Text(
                    if (mayHaveGone) {
                        "It may already have been ordered. Check your orders on $host before trying again."
                    } else {
                        "The assistant will place the order and pay. Check the screenshots show the right shop, items and total."
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    onApprove(null)
                }) { Text(approveLabel) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    } else if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(if (isMail) "Send again?" else "Try again?") },
            text = {
                Text(
                    if (isMail) {
                        "This may already have been sent. Send it again?"
                    } else {
                        "This may already have been done in the calendar. Do it again?"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    onApprove(null)
                }) { Text(approveLabel) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
        )
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(icon, null, Modifier.size(18.dp))
                Text(kindLabel, style = MaterialTheme.typography.labelLarge, modifier = Modifier.weight(1f))
                a.at?.let { Text(localTime(it), style = MaterialTheme.typography.bodySmall) }
            }
            if (!a.title.isNullOrBlank()) {
                Text(a.title, style = contentDirection(MaterialTheme.typography.titleSmall), modifier = Modifier.fillMaxWidth())
            }
            when (a.kind) {
                "email" -> {
                    Field("To", a.field("to"))
                    Field("Cc", a.field("cc"))
                    EditableField("Subject", "${a.id}/subject", a.field("subject"), editable, singleLine = true)
                    EditableField("Body", "${a.id}/body", a.field("body"), editable)
                }
                "email_reply" -> {
                    // The reply goes to exactly these addresses, whatever the thread had.
                    Field("To", a.field("to"))
                    Field("Subject", a.field("subject"))
                    // Built here from the thread id, so it's safe to tap.
                    a.field("threadId").takeIf { it.isNotBlank() }?.let { Field("Thread", "https://mail.google.com/mail/u/0/#all/$it", links = true) }
                    EditableField("Body", "${a.id}/body", a.field("body"), editable)
                }
                "event" -> {
                    Field("Title", a.field("title"))
                    val allDay = a.field("allDay") == "true"
                    val start = a.field("start")
                    // An all-day event's end is its last day, inclusive.
                    val end = a.field("end").takeIf { it.isNotBlank() && it != start }
                    Field(
                        "When",
                        when {
                            !allDay -> calendarSpan(start, a.field("end"))
                            end != null -> "${calendarTime(start)} – ${calendarTime(end)} (all day)"
                            else -> "${calendarTime(start)} (all day)"
                        },
                    )
                    Field("Where", a.field("location"))
                    Field("Description", a.field("description"))
                }
                "event_update" -> {
                    a.field("calendarId").takeIf { it.isNotBlank() && it != "primary" }?.let { Field("Calendar", it) }
                    Field("Now", a.field("current"))
                    val changes = a.payload["changes"] as? JsonObject
                    changes?.forEach { (key, value) ->
                        val v = value.text()
                        Field("${CHANGE_LABELS[key] ?: key} →", if (key == "start" || key == "end") calendarTime(v) else v)
                    }
                }
                // The account's name and current balance are as Kids Cash returned them.
                "kids_transaction" -> {
                    val amount = a.field("amount").toDoubleOrNull()
                    Field("Account", a.field("account"))
                    Field(if ((amount ?: 0.0) < 0) "Withdraw" else "Deposit", amount?.let { "₪" + "%,.2f".format(kotlin.math.abs(it)).removeSuffix(".00") } ?: a.field("amount"))
                    Field("For", a.field("description"))
                    a.field("date").takeIf { it.isNotBlank() }?.let { Field("Date", it) }
                    a.field("current").toDoubleOrNull()?.let { cur ->
                        Field("Balance", "₪${"%,.2f".format(cur).removeSuffix(".00")} → ₪${"%,.2f".format(cur + (amount ?: 0.0)).removeSuffix(".00")}")
                    }
                }
                "kids_balance" -> {
                    Field("Account", a.field("account"))
                    Field("Balance", "₪${a.field("current")} → ₪${a.field("balance")}")
                    Field("Reason", a.field("description"))
                }
                "purchase" -> PurchaseDetails(a)
                "purchase_login" -> if (a.approvable) {
                    PurchaseLoginFields(host, username, password, editable, { username = it }, { password = it })
                } else {
                    Text("Sign in to $host so the assistant can continue", style = MaterialTheme.typography.titleSmall)
                }
                "purchase_code" -> if (a.approvable) {
                    PurchaseCodeField(host, code, editable) { code = it }
                } else {
                    Text("$host sent a verification code", style = MaterialTheme.typography.titleSmall)
                }
                // A kind this app doesn't know yet: show the whole payload rather than hide it.
                else -> a.payload.forEach { (key, value) -> Field(key, value.text()) }
            }
            if (!a.why.isNullOrBlank()) {
                Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = CardDefaults.shape, modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp))
                        SelectionContainer {
                            // Plain text: the planner has read email, so a link here could be someone else's.
                            Text(a.why, style = contentDirection(MaterialTheme.typography.bodySmall), modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
            when (a.state) {
                "running" -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CircularProgressIndicator(Modifier.size(16.dp))
                    Text("Running…", style = MaterialTheme.typography.bodySmall)
                }
                "done" -> {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.primary)
                        Text("Done", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, modifier = Modifier.weight(1f))
                        TextButton(onClick = onClose) { Text("Close") }
                    }
                    Field("Result", a.result.text())
                    if (isPurchase) PurchaseOrderShots(a)
                }
                "failed" -> {
                    Text(
                        "Failed: ${a.error ?: a.result.text().ifBlank { "no reason given" }}." +
                            if (mayHaveGone) "" else " You can approve it again.",
                        color = MaterialTheme.colorScheme.error,
                        style = contentDirection(MaterialTheme.typography.bodyMedium),
                    )
                    if (mayHaveGone) {
                        WarningLine(
                            when {
                                isMail -> "This may already have been sent. Check Sent in Gmail before sending it again."
                                isPurchase -> "It may already have been ordered. Check your orders on $host before trying again."
                                else -> "This may already have been done. Check the calendar before trying again."
                            },
                        )
                    }
                }
            }
            requestError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            if (a.approvable) {
                // Only a tap on this button sends: no swipe, and nothing while a request is out.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 4.dp)) {
                    val ready = when (a.kind) {
                        "purchase_login" -> username.isNotBlank() && password.isNotEmpty()
                        "purchase_code" -> code.isNotBlank()
                        else -> true
                    }
                    Button(enabled = !busy && ready, onClick = {
                        when {
                            a.kind == "purchase_login" -> {
                                val answer = ApproveEdit(username = username.trim(), password = password)
                                username = ""
                                password = ""
                                onApprove(answer)
                            }
                            a.kind == "purchase_code" -> {
                                val answer = ApproveEdit(code = code.trim())
                                code = ""
                                onApprove(answer)
                            }
                            isPurchase || mayHaveGone -> confirming = true
                            else -> onApprove(null)
                        }
                    }) {
                        if (busy) CircularProgressIndicator(Modifier.size(18.dp)) else Icon(Icons.Default.Check, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(approveLabel)
                    }
                    OutlinedButton(enabled = !busy, onClick = onDismiss) {
                        Icon(Icons.Default.Close, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Dismiss")
                    }
                }
            }
            a.taskId?.let { id -> TextButton(onClick = { onOpenTask(id) }) { Text("Open the task") } }
        }
    }
}

@Composable
private fun ReminderRow(r: AgentReminder, places: List<Place>, busy: Boolean, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(if (r.place != null) Icons.Default.Place else Icons.Default.Alarm, null, Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            val place = r.place
            if (place == null) {
                Text(localTime(r.at), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            } else {
                Text(placeWhen(place), style = contentDirection(MaterialTheme.typography.labelMedium), color = MaterialTheme.colorScheme.primary)
                // Its geofence needs the coordinates, which only the phone has.
                if (places.none { it.id == place.id }) {
                    Text("Place not on this phone", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
            SelectionContainer { Text(r.text, style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth()) }
        }
        IconButton(enabled = !busy, onClick = onDelete) { Icon(Icons.Default.Delete, "Delete reminder") }
    }
}

/** "When you get within 1 km of בית", "When you leave עבודה". */
private fun placeWhen(p: ReminderPlace): String {
    if (p.leave) return "When you leave ${p.name}"
    val m = p.meters
    val distance = if (m >= 1000) "${if (m % 1000 == 0) (m / 1000).toString() else "%.1f".format(m / 1000.0)} km" else "$m m"
    return "When you get within $distance of ${p.name}"
}

@Composable
private fun MemoryRow(m: MemoryEntry, busy: Boolean, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SelectionContainer(Modifier.weight(1f)) {
            Text(m.text, style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth())
        }
        IconButton(enabled = !busy, onClick = onDelete) { Icon(Icons.Default.Delete, "Forget this") }
    }
}

private data class KindLook(val icon: ImageVector, val label: String)

private fun look(kind: String) = when (kind) {
    "brief" -> KindLook(Icons.Default.WbSunny, "Morning brief")
    "task" -> KindLook(Icons.Default.Checklist, "New task")
    "reminder" -> KindLook(Icons.Default.Alarm, "Reminder")
    "work" -> KindLook(Icons.Default.Search, "Research")
    "action" -> KindLook(Icons.Default.HourglassTop, "Asked for approval")
    "result" -> KindLook(Icons.Default.TaskAlt, "Result")
    "error" -> KindLook(Icons.Default.ErrorOutline, "Error")
    // note, and any kind this app doesn't know yet.
    else -> KindLook(Icons.Default.Lightbulb, "Note")
}

@Composable
private fun FeedEntry(item: FeedItem, onOpenTask: (String) -> Unit) {
    if (item.kind == "owner" || item.kind == "reply") {
        ConversationBubble(item)
        return
    }
    val look = look(item.kind)
    val opens = item.taskId?.takeIf { item.kind == "task" || item.kind == "work" }
    val isError = item.kind == "error"
    Card(
        modifier = Modifier.fillMaxWidth().then(if (opens != null) Modifier.clickable { onOpenTask(opens) } else Modifier),
        colors = if (item.kind == "brief") CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer) else CardDefaults.cardColors(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(look.icon, null, Modifier.size(18.dp), tint = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                Text(look.label, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
                item.at?.let { Text(localTime(it), style = MaterialTheme.typography.bodySmall) }
            }
            if (!item.title.isNullOrBlank()) {
                Text(item.title, style = contentDirection(MaterialTheme.typography.titleSmall), modifier = Modifier.fillMaxWidth())
            }
            if (!item.text.isNullOrBlank()) {
                // Only web research results get tappable links. Everything else here is the
                // planner's text, and it has read email and calendar invitations: a link in it
                // could be someone else's, dressed up as the assistant's advice.
                val links = item.kind == "work"
                SelectionContainer {
                    Text(
                        if (links) linkified(item.text) else AnnotatedString(item.text),
                        style = contentDirection(MaterialTheme.typography.bodyMedium),
                        color = if (isError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            // Text inside a selection container may keep a tap for itself, so the task also has a button.
            opens?.let { id -> TextButton(onClick = { onOpenTask(id) }) { Text("Open the task") } }
        }
    }
}

@Composable
private fun ConversationBubble(item: FeedItem) {
    val mine = item.kind == "owner"
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Surface(
            color = if (mine) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.secondaryContainer,
            shape = CardDefaults.shape,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!mine) Icon(Icons.Default.AutoAwesome, null, Modifier.size(18.dp))
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // The owner's own words keep their links; the assistant's reply is the planner's
                    // text, which has read email, so its links stay plain.
                    val text = item.text.orEmpty()
                    SelectionContainer { Text(if (mine) linkified(text) else AnnotatedString(text), style = contentDirection(MaterialTheme.typography.bodyMedium)) }
                    item.at?.let { Text(localTime(it), style = MaterialTheme.typography.bodySmall) }
                }
            }
        }
    }
}
