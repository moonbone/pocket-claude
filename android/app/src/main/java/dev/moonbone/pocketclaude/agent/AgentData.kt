package dev.moonbone.pocketclaude.agent

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// The shapes of docs/agent-design.md. The server is new and changes alongside the app, so every
// field has a default: a missing or null field must never fail a whole refresh.

/** `GET /agent`: the switch, the feed since a seq, and what waits for the owner. */
@Serializable
data class AgentState(
    val enabled: Boolean = false,
    val running: Boolean = false,
    /** A purchase is being prepared or paid in the browser; it may need the owner at any moment. */
    val purchaseRunning: Boolean = false,
    val lastRun: String? = null,
    val nextRun: String? = null,
    /** The highest seq on the server; the next refresh asks `since` it. */
    val seq: Long = 0,
    /** Oldest first. */
    val feed: List<FeedItem> = emptyList(),
    /** pending, running and failed ones (a failed one stays until dismissed or it expires), oldest first. */
    val actions: List<AgentAction> = emptyList(),
    /** scheduled ones: time ones soonest first, then place ones. */
    val reminders: List<AgentReminder> = emptyList(),
    val memory: List<MemoryEntry> = emptyList(),
    /** The places the phone last sent; null from a server that doesn't know places. */
    val places: List<PlaceRef>? = null,
    /** The conversation summed up at the last tidy; null before the first one, or from an older server. */
    val talk: TalkSummary? = null,
)

@Serializable
data class FeedItem(
    val id: String = "",
    val seq: Long = 0,
    val at: String? = null,
    /** brief, note, task, reminder, work, action, result, owner, reply or error; anything else shows as a note. */
    val kind: String = "note",
    val title: String? = null,
    val text: String? = null,
    val taskId: String? = null,
    val actionId: String? = null,
    val reminderId: String? = null,
    val notify: Boolean = false,
    /** Something waits for the owner right now (a code while paying): notified at once, at night too. */
    val urgent: Boolean = false,
)

/** Something that leaves the machine (mail, a calendar change), waiting for the owner's approval. */
@Serializable
data class AgentAction(
    val id: String = "",
    val at: String? = null,
    /** email, email_reply, event, event_update, purchase, purchase_login, purchase_code, purchase_confirm or purchase_human. */
    val kind: String = "",
    val title: String? = null,
    val why: String? = null,
    /** pending, running, done, failed or dismissed. */
    val state: String = "pending",
    val taskId: String? = null,
    val payload: JsonObject = JsonObject(emptyMap()),
    /** What the executor said; text or an object, so kept as JSON. */
    val result: JsonElement? = null,
    val error: String? = null,
    /**
     * A failed action that may have gone out anyway (the tool was called, or the server restarted
     * while it ran). Approving it again needs [ApproveEdit.confirmRetry].
     */
    val needsCheck: Boolean = false,
) {
    /** Pending or failed: a failed one can be approved again. */
    val approvable get() = state == "pending" || state == "failed"

    fun field(name: String): String = payload[name].text()
}

@Serializable
data class AgentReminder(
    val id: String = "",
    /** ISO instant; null for a place reminder. */
    val at: String? = null,
    val text: String = "",
    val taskId: String? = null,
    val state: String = "scheduled",
    /** Set for a reminder that rings on arriving at or leaving a place instead of at a time. */
    val place: ReminderPlace? = null,
)

@Serializable
data class ReminderPlace(
    val id: String = "",
    val name: String = "",
    /** arrive or leave. */
    val on: String = "arrive",
    /** Meters; 0 when the server left it out (the phone then uses the server's default). */
    val radius: Int = 0,
) {
    val leave get() = on == "leave"
    val meters get() = (if (radius > 0) radius else if (leave) 300 else 1000).coerceIn(100, 20_000)
}

/**
 * What the server knows of a place: its id and name, never where it is. [updates] is "update me
 * when I leave"; null when the server didn't say.
 */
@Serializable
data class PlaceRef(val id: String = "", val name: String = "", val updates: Boolean? = null)

@Serializable
data class DepartureResult(val run: AgentRun? = null)

@Serializable
data class TalkSummary(val text: String = "", val at: String? = null)

@Serializable
data class MemoryEntry(val id: String = "", val text: String = "", val at: String? = null)

/** One cycle of the agent. */
@Serializable
data class AgentRun(
    val id: String = "",
    /** slot, manual or message. */
    val kind: String = "",
    /** running, done or error. */
    val status: String = "running",
    val created: String? = null,
    val finished: String? = null,
    val error: String? = null,
    val summary: String? = null,
)

@Serializable
data class AgentMessageResult(val item: FeedItem? = null, val run: AgentRun? = null)

/**
 * The approve request: the owner's edit of an email, and [confirmRetry] once the owner has agreed
 * to send again an action that may already have gone out. [username] and [password] answer a
 * purchase_login, [code] a purchase_code; they only ever live in this request, never in a log or
 * on the phone's storage. Null fields are left out of the request.
 */
@Serializable
data class ApproveEdit(
    val subject: String? = null,
    val body: String? = null,
    val confirmRetry: Boolean? = null,
    val username: String? = null,
    val password: String? = null,
    val code: String? = null,
    /** A 1Password share link instead of the two above: the server reads the login from it. */
    val onePasswordLink: String? = null,
) {
    // A data class prints its fields: keep the secrets out of any string made of it.
    override fun toString() = "ApproveEdit(subject=$subject, confirmRetry=$confirmRetry, credentials=${username != null || onePasswordLink != null}, code=${code != null})"
}

@Serializable
data class AgentSettings(val enabled: Boolean)

/** A payload value as display text: a list becomes "a, b", an object its JSON, null nothing. */
fun JsonElement?.text(): String = when (this) {
    null, is JsonNull -> ""
    is JsonPrimitive -> content
    is JsonArray -> joinToString(", ") { it.text() }
    is JsonObject -> toString()
}

fun parseInstant(iso: String?): Instant? = iso?.let { runCatching { Instant.parse(it) }.getOrNull() }

/** Epoch millis of an ISO instant, or null. */
fun epochMillis(iso: String?): Long? = parseInstant(iso)?.toEpochMilli()

private val TIME = DateTimeFormatter.ofPattern("HH:mm")
private val DAY_TIME = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.getDefault())
private val DAY = DateTimeFormatter.ofPattern("EEE d MMM", Locale.getDefault())

/** An instant as local time: "14:05" today, "Sun 15 Nov 14:05" on another day. */
fun localTime(iso: String?): String {
    val instant = parseInstant(iso) ?: return iso.orEmpty()
    val t = instant.atZone(ZoneId.systemDefault())
    return if (t.toLocalDate() == LocalDate.now()) t.format(TIME) else t.format(DAY_TIME)
}

/**
 * A calendar time from a payload, which is local wall time without a zone ("2026-11-15T10:00",
 * or a date for an all-day event). Anything else is shown as the server wrote it.
 */
fun calendarTime(value: String): String {
    runCatching { return LocalDateTime.parse(value).format(DAY_TIME) }
    runCatching { return LocalDate.parse(value).format(DAY) }
    runCatching { return Instant.parse(value).atZone(ZoneId.systemDefault()).format(DAY_TIME) }
    return value
}

/** "Sun 15 Nov 10:00–11:00", with the end's day only when it differs from the start's. */
fun calendarSpan(start: String, end: String): String {
    if (end.isBlank()) return calendarTime(start)
    val s = runCatching { LocalDateTime.parse(start) }.getOrNull()
    val e = runCatching { LocalDateTime.parse(end) }.getOrNull()
    if (s != null && e != null && s.toLocalDate() == e.toLocalDate()) return "${s.format(DAY_TIME)}–${e.format(TIME)}"
    return "${calendarTime(start)} – ${calendarTime(end)}"
}

/** One purchase or bill payment in the history (GET /agent/purchases). */
@Serializable
data class PurchaseRecord(
    val id: String,
    val host: String = "",
    val request: String? = null,
    /** ordered, or failed (only failures that got as far as paying are listed). */
    val status: String = "",
    val summary: PurchaseSummary? = null,
    val bill: PurchaseBill? = null,
    val result: PurchaseResult? = null,
    val shots: List<String> = emptyList(),
    val orderShots: List<String> = emptyList(),
    val needsCheck: Boolean = false,
    val error: String? = null,
    val created: String? = null,
    val updated: String? = null,
)

@Serializable
data class PurchaseSummary(val total: String? = null, val currency: String? = null)

@Serializable
data class PurchaseBill(val payee: String? = null, val invoice: String? = null, val from: String? = null, val subject: String? = null)

@Serializable
data class PurchaseResult(val orderNumber: String? = null, val total: String? = null, val message: String? = null)
