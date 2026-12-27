package dev.moonbone.pocketclaude.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.Mic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import androidx.compose.material.icons.filled.EditCalendar
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.Mail
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Stop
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import dev.moonbone.pocketclaude.agent.AgentRun
import dev.moonbone.pocketclaude.agent.AgentState
import dev.moonbone.pocketclaude.agent.ApproveEdit
import dev.moonbone.pocketclaude.agent.FeedItem
import dev.moonbone.pocketclaude.agent.PlaceFences
import dev.moonbone.pocketclaude.agent.Places
import dev.moonbone.pocketclaude.agent.PurchaseWatchWorker
import dev.moonbone.pocketclaude.agent.ReminderAlarms
import dev.moonbone.pocketclaude.agent.calendarSpan
import dev.moonbone.pocketclaude.agent.calendarTime
import dev.moonbone.pocketclaude.agent.localTime
import dev.moonbone.pocketclaude.agent.text
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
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

/**
 * The agent as last loaded from `GET /agent`, one copy for the Assistant, Reminders and Memory
 * tabs and Settings: a reminder deleted on one tab, or the switch turned off in Settings, shows
 * on the others without waiting for their next load.
 */
internal object AgentStore {
    val state = mutableStateOf<AgentState?>(null)
    /** Oldest first, as the server sends it; shown reversed. */
    val feed = mutableStateOf<List<FeedItem>>(emptyList())
    /** The server has no agent (404). */
    val noAgent = mutableStateOf(false)
    val error = mutableStateOf<String?>(null)
    private var seq = -1L
    // Two tabs' loads must not interleave: each one's `since` depends on what the other merged.
    private val lock = Mutex()

    suspend fun refresh(context: Context) = lock.withLock {
        try {
            val api = Api(context)
            val since = seq.takeIf { it >= 0 }
            var s = api.agent(since)
            // The server's data started over: load it all again.
            if (since != null && s.seq < since) s = api.agent()
            feed.value = if (since == null || s.seq < since) {
                s.feed
            } else {
                val known = feed.value.map { it.id }.toSet()
                (feed.value + s.feed.filter { it.id !in known }).takeLast(MAX_FEED)
            }
            seq = s.seq
            state.value = s
            noAgent.value = false
            error.value = null
            ReminderAlarms.sync(context, s.reminders)
            PlaceFences.sync(context, s.reminders, Places.load(context))
            // Seen on screen, so the sync worker doesn't notify it later.
            val prefs = Prefs(context)
            if (AgentNotifier.screenVisible) prefs.agentSeq = maxOf(prefs.agentSeq, s.seq)
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            if (e.code == 404) noAgent.value = true else error.value = e.message
        } catch (e: Exception) {
            error.value = e.message ?: e.toString()
        }
    }

    fun update(change: (AgentState) -> AgentState) {
        state.value = state.value?.let(change)
    }
}

private const val MAX_MESSAGE = 4000
private const val MAX_FEED = 300

/**
 * The agent's working screen: whether it's on and when it runs next, the approvals waiting for the
 * owner, and its feed of notes, briefs, results and the conversation with the owner. Its switch,
 * reminders, places and memory have their own tabs and Settings.
 */
@Composable
fun AgentScreen(onOpenTask: (String) -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle

    val s by AgentStore.state
    val feed by AgentStore.feed
    val noAgent by AgentStore.noAgent
    val error by AgentStore.error
    var draft by rememberSaveable { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var starting by remember { mutableStateOf(false) }
    // A failed send or dictation; the refresh doesn't clear it, the next try does.
    var note by remember { mutableStateOf<String?>(null) }
    // Actions with a request on its way: their buttons are off meanwhile.
    val busy = remember { mutableStateListOf<String>() }
    val actionErrors = remember { mutableStateMapOf<String, String>() }
    // Wakes the refresh loop early, after a change.
    val poke = remember { Channel<Unit>(Channel.CONFLATED) }
    val run by AgentUi.run
    val runNote by AgentUi.runNote

    fun busyNow(): Boolean {
        val st = s
        return run != null || st?.running == true || st?.purchaseRunning == true || st?.actions?.any { it.state == "running" } == true ||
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
                        AgentStore.refresh(context)
                        // It goes on notifying after the owner leaves this screen.
                        if (AgentStore.state.value?.purchaseRunning == true) PurchaseWatchWorker.ensure(context)
                        val wait = when {
                            AgentStore.noAgent.value -> 5 * 60_000L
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
        val edit = ApproveEdit(subject, body, confirmRetry, username = answer?.username, password = answer?.password, code = answer?.code, onePasswordLink = answer?.onePasswordLink)
        scope.launch {
            try {
                AgentUi.tracked[a.id] = api.approveAgentAction(a.id, edit)
                // Paying may stop for a code, and the owner may be out of the app by then.
                if (a.kind.startsWith("purchase")) PurchaseWatchWorker.ensure(context)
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
                AgentStore.update { st -> st.copy(actions = st.actions.filter { it.id != a.id }) }
            } catch (e: Exception) {
                actionErrors[a.id] = e.message ?: e.toString()
            }
            busy -= a.id
            poke.trySend(Unit)
        }
    }

    fun runNow() {
        starting = true
        AgentUi.runNote.value = null
        scope.launch {
            try {
                AgentUi.run.value = api.startAgentRun()
            } catch (e: Exception) {
                AgentUi.runNote.value = if ((e as? ApiException)?.code == 409) {
                    "The assistant is off. Switch it on in Settings to run it."
                } else {
                    e.message ?: e.toString()
                }
            }
            starting = false
            poke.trySend(Unit)
        }
    }

    // Dictation into the message box by our own transcriber (the phone's recognizer has no
    // Hebrew): record until a pause, send it, add the text to the draft for the owner to fix.
    // A second tap stops the recording early.
    var dictating by remember { mutableStateOf<String?>(null) }
    val stopDictation = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    @android.annotation.SuppressLint("MissingPermission")
    fun dictate() {
        if (dictating == "listening") {
            stopDictation.set(true)
            return
        }
        if (dictating != null) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            note = "Dictation needs the microphone permission."
            return
        }
        stopDictation.set(false)
        dictating = "listening"
        note = null
        scope.launch {
            try {
                val wav = dev.moonbone.pocketclaude.recordDictation(stopDictation)
                if (wav == null) {
                    note = "Didn't hear anything."
                    return@launch
                }
                dictating = "transcribing"
                val heard = api.transcribe(wav, "he").trim()
                if (heard.isEmpty()) note = "Couldn't make out the speech." else draft = (if (draft.isBlank()) heard else "${draft.trimEnd()} $heard").take(MAX_MESSAGE)
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                note = "Dictation failed: ${e.message ?: e}"
            } finally {
                dictating = null
            }
        }
    }

    val st = s
    val running = run != null || st?.running == true
    // The server's view, except where an action approved here has finished (a done one is no longer listed).
    val serverActions = st?.actions.orEmpty()
    val serverIds = serverActions.map { it.id }.toSet()
    val actions = serverActions.map { a -> AgentUi.tracked[a.id]?.takeIf { it.state == "done" || it.state == "failed" } ?: a } +
        AgentUi.tracked.values.filter { it.id !in serverIds && it.state in setOf("running", "done", "failed") }
    val lastTalk = feed.lastOrNull { it.kind == "owner" || it.kind == "reply" }
    val thinking = running && lastTalk?.kind == "owner"
    val status = when {
        noAgent -> "Not on this server"
        st == null -> null
        running -> "Running…"
        !st.enabled -> "Off"
        else -> listOfNotNull("On", st.nextRun?.let { "next run ${localTime(it)}" }).joinToString(" · ")
    }

    Column(Modifier.fillMaxSize().imePadding()) {
        TabTopBar("Assistant", status) {
            IconButton(enabled = st != null && st.enabled && !running && !starting, onClick = { runNow() }) {
                if (starting || running) CircularProgressIndicator(Modifier.size(20.dp)) else Icon(Icons.Default.PlayArrow, "Run now")
            }
        }
        LazyColumn(
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.weight(1f),
        ) {
            if (noAgent) {
                item(key = "no-agent") {
                    Text(
                        "This server has no assistant. It runs on the beta server; check the server URL in Settings.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                return@LazyColumn
            }
            error?.let { item(key = "error") { Text(it, color = MaterialTheme.colorScheme.error) } }
            note?.let { item(key = "note") { Text(it, color = MaterialTheme.colorScheme.error) } }
            if (st == null) {
                if (error == null) item(key = "loading") { CircularProgressIndicator() }
                return@LazyColumn
            }
            runNote?.let {
                item(key = "run-note") {
                    SelectionContainer { Text(it, style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth()) }
                }
            }
            st.lastRun?.let {
                item(key = "last-run") { Text("Last run ${localTime(it)}", style = MaterialTheme.typography.bodySmall) }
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
                        onHumanDone = { poke.trySend(Unit) },
                    )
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
                    placeholder = { Text(when (dictating) { "listening" -> "Listening… tap the mic to stop"; "transcribing" -> "Transcribing…"; else -> "Write to the assistant…" }) },
                    textStyle = contentDirection(MaterialTheme.typography.bodyLarge),
                    maxLines = 5,
                    trailingIcon = {
                        IconButton(enabled = !sending && dictating != "transcribing", onClick = { dictate() }) {
                            when (dictating) {
                                "listening" -> Icon(Icons.Default.Stop, "Stop dictating", tint = MaterialTheme.colorScheme.error)
                                "transcribing" -> CircularProgressIndicator(Modifier.size(20.dp))
                                else -> Icon(Icons.Default.Mic, "Dictate")
                            }
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    enabled = !sending && draft.isNotBlank() && st != null,
                    onClick = {
                        val text = draft.trim()
                        sending = true
                        note = null
                        scope.launch {
                            try {
                                val sent = api.sendAgentMessage(text)
                                draft = ""
                                sent.item?.let { mine ->
                                    if (AgentStore.feed.value.none { it.id == mine.id }) AgentStore.feed.value += mine
                                }
                                sent.run?.let { AgentUi.run.value = it }
                            } catch (e: Exception) {
                                // The draft stays, to send again.
                                note = e.message ?: e.toString()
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
    onHumanDone: () -> Unit,
) {
    val a = action
    val editable = a.approvable && !busy
    // Failed, but the tool may have been called: approving again could send it twice.
    val mayHaveGone = a.state == "failed" && a.needsCheck
    val isMail = a.kind == "email" || a.kind == "email_reply"
    val isPurchase = a.kind == "purchase"
    val host = a.field("host")
    var confirming by remember(a.id) { mutableStateOf(false) }
    var humanOpen by remember(a.id) { mutableStateOf(false) }
    // A shop's sign-in or code: only in this card's memory, and cleared once sent.
    var username by remember(a.id) { mutableStateOf("") }
    var password by remember(a.id) { mutableStateOf("") }
    var opLink by remember(a.id) { mutableStateOf("") }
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
        "purchase_confirm" -> Triple(Icons.Default.Password, "Approve in your bank's app", "I approved it")
        "purchase_human" -> Triple(Icons.Default.Shield, "Verify you're human", "Open the page")
        "browser_submit" -> Triple(Icons.Default.Language, "Send a form", "Approve & send")
        "routine" -> Triple(Icons.Default.Repeat, "משימה קבועה", "אשר")
        "doc_create" -> Triple(Icons.Default.Description, "New Google Doc", "Approve & create")
        "doc_append" -> Triple(Icons.Default.Description, "Add to a Google Doc", "Approve & add")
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
    } else if (confirming && a.kind == "browser_submit" && !mayHaveGone) {
        // Sending a form can't be taken back: always asked again, naming the site and the button.
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text("Send this form on $host?") },
            text = { Text("The assistant will press \"${a.field("submit")}\" once. Check the screenshot shows the right details.") },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    onApprove(null)
                }) { Text("Send") }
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
                    } else if (a.kind == "browser_submit") {
                        "This may already have been sent. Do it again?"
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
                    PurchaseLoginFields(host, username, password, opLink, editable, { username = it }, { password = it }, { opLink = it })
                } else {
                    Text("Sign in to $host so the assistant can continue", style = MaterialTheme.typography.titleSmall)
                }
                "purchase_code" -> if (a.approvable) {
                    PurchaseCodeField(host, code, editable) { code = it }
                } else {
                    Text("Verification code for $host", style = MaterialTheme.typography.titleSmall)
                }
                "purchase_confirm" -> Text(host, style = MaterialTheme.typography.titleSmall)
                // Nothing to read out: the page itself is the question, and it opens from the button.
                "purchase_human" -> Text(host, style = MaterialTheme.typography.headlineSmall)
                // The whole text goes in as it reads here, plain text.
                "doc_create" -> {
                    Field("Title", a.field("title"))
                    Field("Content", a.field("content"))
                }
                "doc_append" -> {
                    Field("Document", a.field("docTitle"))
                    // Built here from the id, so it's safe to tap.
                    a.field("documentId").takeIf { it.isNotBlank() }?.let { Field("Link", "https://docs.google.com/document/d/$it/edit", links = true) }
                    Field("Adds at the end", a.field("text"))
                }
                "browser_submit" -> {
                    Field("Site", host)
                    Field("Page", a.field("pageTitle"))
                    ShotRow(ShotSource("browser", a.field("jobId")), a.names("shots"))
                    val filled = (a.payload["filled"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                    if (filled.isNotEmpty()) {
                        Text("Filled in", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        filled.forEach { Field(it["field"].text(), it["value"].text()) }
                    }
                    Field("Will press", "\"${a.field("submit")}\"")
                }
                "routine" -> {
                    // The card's own title already names it; the payload's is only a fallback.
                    if (a.title.isNullOrBlank()) Text(a.field("title"), style = contentDirection(MaterialTheme.typography.titleSmall), modifier = Modifier.fillMaxWidth())
                    Field("מה לעשות", a.field("instruction"))
                    Field("מתי", a.field("when"))
                    Text("כלים שיותרו", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ScopeChips(routineScopes(a.payload["scopes"]))
                    Text("קריאה בלבד. שום דבר לא נשלח או משתנה בלי אישור נפרד.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                                a.kind == "browser_submit" -> "This may already have been sent. Check $host before trying again."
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
                        "purchase_login" -> (username.isNotBlank() && password.isNotEmpty()) || opLink.trim().startsWith("https://share.1password.")
                        "purchase_code" -> code.isNotBlank()
                        else -> true
                    }
                    if (a.kind == "purchase_human") {
                        // Not an approval: it opens the page, and the server moves on at "Solved".
                        Button(enabled = !busy, onClick = { humanOpen = true }) {
                            Icon(Icons.Default.Shield, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(approveLabel)
                        }
                    } else Button(enabled = !busy && ready, onClick = {
                        when {
                            a.kind == "purchase_login" -> {
                                // A link is used when given; then the fields aren't sent at all.
                                val link = opLink.trim().takeIf { it.startsWith("https://share.1password.") }
                                val answer = if (link != null) ApproveEdit(onePasswordLink = link) else ApproveEdit(username = username.trim(), password = password)
                                username = ""
                                password = ""
                                opLink = ""
                                onApprove(answer)
                            }
                            a.kind == "purchase_code" -> {
                                val answer = ApproveEdit(code = code.trim())
                                code = ""
                                onApprove(answer)
                            }
                            isPurchase || a.kind == "browser_submit" || mayHaveGone -> confirming = true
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
    if (humanOpen) {
        val purchaseId = a.field("purchaseId")
        HumanCheckScreen(purchaseId, host, onClose = { humanOpen = false }, onContinued = {
            humanOpen = false
            onHumanDone()
        })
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
