package dev.moonbone.pocketclaude

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody
import dev.moonbone.pocketclaude.agent.AgentAction
import dev.moonbone.pocketclaude.agent.AgentMessageResult
import dev.moonbone.pocketclaude.agent.AgentRun
import dev.moonbone.pocketclaude.agent.AgentSettings
import dev.moonbone.pocketclaude.agent.AgentRunWorker
import dev.moonbone.pocketclaude.agent.AgentState
import dev.moonbone.pocketclaude.agent.AgentReminder
import dev.moonbone.pocketclaude.agent.DepartureResult
import dev.moonbone.pocketclaude.agent.PlaceRef
import dev.moonbone.pocketclaude.agent.ApproveEdit
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

@Serializable
data class Command(
    val id: String,
    val status: String,
    val text: String? = null,
    val reply: String? = null,
    val speak: String? = null,
    val sessionUrl: String? = null,
    val error: String? = null,
    /** How the beta server routed a voice request: quick, assistant or both; null when it wasn't routed. */
    val route: String? = null,
    /** The agent run that will answer a request passed to the agent. */
    val agentRun: String? = null,
)

@Serializable
data class ActionItem(
    val text: String,
    val due: String? = null,
    val state: String? = null,
    val commandId: String? = null,
)

@Serializable
data class Meeting(
    val id: String,
    val status: String,
    val title: String? = null,
    val created: String? = null,
    val recorded: String? = null,
    val progress: JsonElement? = null,
    val summary: String? = null,
    val actionItems: List<ActionItem> = emptyList(),
    val transcript: String? = null,
    val error: String? = null,
)

@Serializable
data class TaskItem(
    val id: String,
    val title: String,
    val notes: String? = null,
    /** todo, doing or done. */
    val status: String,
    val created: String? = null,
    val done: String? = null,
    /** Claude's latest idea for the next step, from the hourly review. */
    val suggestion: String? = null,
    val suggested: String? = null,
    /** Claude's suggestions and the owner's replies, oldest first. */
    val thread: List<TaskMessage> = emptyList(),
    /** The conversation summed up, standing in for the messages up to [TaskSummary.through]. */
    val summary: TaskSummary? = null,
    /** Claude is answering the owner's last message. */
    val replying: Boolean = false,
    val replyError: String? = null,
)

@Serializable
data class TaskMessage(
    /** owner or claude. */
    val from: String,
    val text: String,
    val at: String? = null,
)

@Serializable
data class TaskSummary(val text: String, val at: String? = null, val through: String? = null)

/** One message of a task's stream ([Api.taskEvents]). */
@Serializable
data class TaskEvent(
    /** task (it changed; [task] null: deleted), text or activity. */
    val type: String,
    val task: TaskItem? = null,
    /** The answer being written has [text] from character [from] on. */
    val from: Int = 0,
    val text: String = "",
    /** What Claude is doing right now ("Looking in your mail"), or null while it writes. */
    val activity: String? = null,
)

@Serializable
private data class TaskMessageRequest(val text: String)

@Serializable
data class TaskReview(
    val id: String,
    val status: String,
    /** What to tell the owner now; empty when Claude has nothing worth a notification. */
    val message: String? = null,
    val error: String? = null,
)

@Serializable
data class InboxScan(
    val id: String,
    val status: String,
    /** Proposals this scan added. */
    val found: Int = 0,
    /** Proposals waiting for the owner's choice, this scan's and earlier ones. */
    val pending: Int = 0,
    val error: String? = null,
)

/** A task Claude proposes from an email; the owner adds or dismisses it. */
@Serializable
data class InboxProposal(
    val id: String,
    val title: String,
    val notes: String? = null,
    val from: String? = null,
    val subject: String? = null,
    val due: String? = null,
)

/** Items Claude read from a photo of a list, for a Google Keep note. */
@Serializable
data class KeepList(
    val id: String,
    /** reading, ready (waiting for the owner), adding, done, dismissed or error. */
    val status: String,
    val note: String,
    val items: List<String> = emptyList(),
    /** Items whose handwriting Claude wasn't sure of. */
    val unsure: List<String> = emptyList(),
    val crossedOut: List<String> = emptyList(),
    val result: KeepResult? = null,
    val error: String? = null,
)

@Serializable
data class KeepResult(
    val added: List<String> = emptyList(),
    val skipped: List<String> = emptyList(),
    val message: String? = null,
)

@Serializable
private data class KeepApproval(val skip: List<Int>, val edits: Map<Int, String>)

@Serializable
private data class MintedJwt(val jwt: String, val expires: Long)

/** The fields to change; null ones are left as they are. */
@Serializable
private data class TaskRequest(val title: String? = null, val notes: String? = null, val status: String? = null)

@Serializable
private data class CommandRequest(val text: String, val lang: String, val screen: String? = null)

@Serializable
private data class ScreenRequest(val app: String, val text: String, val image: String?)

@Serializable
private data class ScreenId(val id: String)

@Serializable
private data class PlacesRequest(val places: List<PlaceRef>)

@Serializable
private data class DepartureRequest(val placeId: String)

class ApiException(val code: Int, message: String) : IOException(message)

/** The pocket-claude server. Claude runs take tens of seconds, so every request is post-then-poll. */
class Api(context: Context) {
    private val prefs = Prefs(context)
    private val appContext = context.applicationContext

    /** /pc/api, or /pc/beta/api in the beta build. The JWT is still minted at the stable path ([refreshJwt]). */
    private fun url(path: String): HttpUrl = "${prefs.serverUrl.trimEnd('/')}${BuildConfig.API_PATH}$path".toHttpUrl()

    private fun request(url: HttpUrl) = Request.Builder().url(url)

    /**
     * Every request goes with the day-long JWT, never with the token: the token is only ever
     * sent to the home LAN address, to mint a JWT ([refreshJwt]). With no valid JWT the
     * request fails. A JWT the server turns down (its key rotated) is dropped, and the request
     * goes again only if a new one can be minted. Blocking: always called on an IO thread.
     */
    private fun call(req: Request): String = call(req) { it.string() }

    /** [call] for an answer that isn't text: [read] gets the body of a successful response. */
    private fun <T> call(req: Request, read: (ResponseBody) -> T): T {
        refreshJwt()
        val jwt = validJwt() ?: throw ApiException(401, NO_JWT)
        return try {
            send(req, jwt, read = read)
        } catch (e: ApiException) {
            if (e.code != 401) throw e
            prefs.jwt = ""
            refreshJwt()
            send(req, validJwt() ?: throw ApiException(401, NO_JWT), read = read)
        }
    }

    private fun validJwt(): String? = prefs.jwt.takeIf { it.isNotEmpty() && prefs.jwtExpires > System.currentTimeMillis() / 1000 + 60 }

    /**
     * Mints a new JWT on the home LAN when there's none or the current one is [RENEW_SECONDS]
     * old. Away from home this fails fast and the last minted JWT stays in use until it
     * expires. A renewal isn't tried again for [RETRY_MS]; with no JWT at all, every request
     * tries, since it can't go without one.
     */
    private fun refreshJwt() {
        if (prefs.token.isEmpty()) return
        val now = System.currentTimeMillis()
        val current = validJwt()
        if (current != null && now / 1000 - prefs.jwtMinted < RENEW_SECONDS) return
        if (current != null && now - prefs.jwtLastTry < RETRY_MS) return
        prefs.jwtLastTry = now
        try {
            val target = "${prefs.homeUrl.trimEnd('/')}/pc/api/auth/token".toHttpUrl()
            val minted = json.decodeFromString<MintedJwt>(send(request(target).post("{}".toRequestBody(JSON_TYPE)).build(), prefs.token, mintClient))
            prefs.jwt = minted.jwt
            prefs.jwtExpires = minted.expires
            prefs.jwtMinted = now / 1000
        } catch (e: Exception) {
            // Not on the home network, or the laptop is off: keep the last JWT.
        }
    }

    private fun send(req: Request, bearer: String, using: OkHttpClient = client): String = send(req, bearer, using) { it.string() }

    private fun <T> send(req: Request, bearer: String, using: OkHttpClient = client, read: (ResponseBody) -> T): T =
        using.newCall(req.newBuilder().header("Authorization", "Bearer $bearer").build()).execute().use { res ->
        if (!res.isSuccessful) {
            val body = res.body?.string().orEmpty()
            val message = runCatching { json.parseToJsonElement(body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
            throw ApiException(res.code, message ?: "HTTP ${res.code}")
        }
        val body = res.body ?: throw ApiException(res.code, "Empty response")
        read(body)
    }

    private suspend fun get(path: String) = withContext(Dispatchers.IO) { call(request(url(path)).build()) }

    private suspend fun post(path: String, body: String) = withContext(Dispatchers.IO) {
        call(request(url(path)).post(body.toRequestBody(JSON_TYPE)).build())
    }

    suspend fun health() {
        get("/health")
    }

    suspend fun command(text: String, lang: String, screenId: String? = null): Command =
        followAgent(poll(json.decodeFromString(post("/commands", json.encodeToString(CommandRequest.serializer(), CommandRequest(text, lang, screenId))))))

    /** Hands the server the shared screen; the id goes with the next request, which uses it up. */
    suspend fun uploadScreen(screen: ScreenContext): String {
        val image = screen.jpeg?.let { android.util.Base64.encodeToString(it, android.util.Base64.NO_WRAP) }
        val body = json.encodeToString(ScreenRequest.serializer(), ScreenRequest(screen.app, screen.text, image))
        return json.decodeFromString<ScreenId>(post("/screens", body)).id
    }

    suspend fun runAction(meetingId: String, index: Int): Command =
        poll(json.decodeFromString(post("/meetings/$meetingId/actions/$index", "{}")))

    suspend fun voiceCommand(wav: ByteArray, lang: String, screenId: String? = null, onHeard: (String) -> Unit): Command {
        val target = url("/voice").newBuilder().addQueryParameter("lang", lang)
            .apply { screenId?.let { addQueryParameter("screen", it) } }.build()
        val body = withContext(Dispatchers.IO) { call(request(target).post(wav.toRequestBody(WAV_TYPE)).build()) }
        return followAgent(poll(json.decodeFromString(body), onHeard))
    }

    /** The agent answers a request passed to it in its own run: notify that answer as soon as it's there. */
    private fun followAgent(cmd: Command): Command {
        cmd.agentRun?.let { AgentRunWorker.enqueue(appContext, it) }
        return cmd
    }

    /** Our own transcriber on [wav], nothing else: text for the owner to edit. */
    suspend fun transcribe(wav: ByteArray, lang: String): String {
        val target = url("/transcribe").newBuilder().addQueryParameter("lang", lang).build()
        val body = withContext(Dispatchers.IO) { call(request(target).post(wav.toRequestBody(WAV_TYPE)).build()) }
        return json.parseToJsonElement(body).jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
    }

    /** Waits out a running command. A few failed polls in a row are tolerated: mobile data drops. */
    private suspend fun poll(start: Command, onHeard: ((String) -> Unit)? = null): Command {
        var heard = start.text.orEmpty()
        var cmd = start
        var failures = 0
        val deadline = System.currentTimeMillis() + 5 * 60_000
        while (cmd.status == "running") {
            if (System.currentTimeMillis() > deadline) throw IOException("Timed out waiting for Claude")
            delay(1500)
            try {
                cmd = json.decodeFromString(get("/commands/${cmd.id}"))
                failures = 0
                if (!cmd.text.isNullOrEmpty() && cmd.text != heard) {
                    heard = cmd.text
                    onHeard?.invoke(heard)
                }
            } catch (e: IOException) {
                if (e is ApiException || ++failures >= 5) throw e
            }
        }
        return cmd
    }

    suspend fun meetings(): List<Meeting> = json.decodeFromString(get("/meetings"))

    suspend fun meeting(id: String): Meeting = json.decodeFromString(get("/meetings/$id"))

    suspend fun deleteMeeting(id: String) {
        withContext(Dispatchers.IO) { call(request(url("/meetings/$id")).delete().build()) }
    }

    suspend fun tasks(): List<TaskItem> = json.decodeFromString(get("/tasks"))

    suspend fun task(id: String): TaskItem = json.decodeFromString(get("/tasks/$id"))

    /** Writes on a task. Claude answers in the background: poll [task] until `replying` is false. */
    suspend fun sendTaskMessage(id: String, text: String): TaskItem =
        json.decodeFromString(post("/tasks/$id/messages", json.encodeToString(TaskMessageRequest.serializer(), TaskMessageRequest(text))))

    /** Has the server get Claude ready for a message on this task, so its answer starts sooner. */
    suspend fun openTask(id: String) {
        post("/tasks/$id/open", "{}")
    }

    /** Stops the answer Claude is writing; what's already written stays in the thread. */
    suspend fun stopTaskReply(id: String) {
        post("/tasks/$id/stop", "{}")
    }

    /**
     * The task now, each time it changes, and Claude's answer as it's written. Ends when the
     * server closes it and fails when the connection does; the caller opens it again.
     */
    fun taskEvents(id: String): Flow<TaskEvent> = callbackFlow {
        val call = withContext(Dispatchers.IO) {
            refreshJwt()
            val jwt = validJwt() ?: throw ApiException(401, NO_JWT)
            streamClient.newCall(request(url("/tasks/$id/stream")).header("Authorization", "Bearer $jwt").build())
        }
        launch(Dispatchers.IO) {
            try {
                call.execute().use { res ->
                    if (!res.isSuccessful) throw ApiException(res.code, "HTTP ${res.code}")
                    val source = res.body?.source() ?: throw ApiException(res.code, "Empty response")
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        // Anything else is an empty line or the comment that keeps the connection open.
                        if (line.startsWith("data: ")) this@callbackFlow.send(json.decodeFromString<TaskEvent>(line.removePrefix("data: ")))
                    }
                }
                close()
            } catch (e: Exception) {
                close(e)
            }
        }
        awaitClose { call.cancel() }
    }

    suspend fun addTask(title: String, notes: String): TaskItem =
        json.decodeFromString(post("/tasks", taskJson.encodeToString(TaskRequest.serializer(), TaskRequest(title, notes))))

    suspend fun updateTask(id: String, title: String? = null, notes: String? = null, status: String? = null): TaskItem {
        val body = taskJson.encodeToString(TaskRequest.serializer(), TaskRequest(title, notes, status))
        return json.decodeFromString(withContext(Dispatchers.IO) { call(request(url("/tasks/$id")).patch(body.toRequestBody(JSON_TYPE)).build()) })
    }

    suspend fun deleteTask(id: String) {
        withContext(Dispatchers.IO) { call(request(url("/tasks/$id")).delete().build()) }
    }

    /** Has Claude go over the open tasks; waits for it (a minute or two) like a command. */
    suspend fun reviewTasks(): TaskReview {
        var review: TaskReview = json.decodeFromString(post("/tasks/reviews", "{}"))
        var failures = 0
        val deadline = System.currentTimeMillis() + 6 * 60_000
        while (review.status == "running") {
            if (System.currentTimeMillis() > deadline) throw IOException("Timed out waiting for Claude")
            delay(3000)
            try {
                review = json.decodeFromString(get("/tasks/reviews/${review.id}"))
                failures = 0
            } catch (e: IOException) {
                if (e is ApiException || ++failures >= 5) throw e
            }
        }
        return review
    }

    /**
     * Has Claude go over the Gmail inbox and propose tasks; waits for it. Without [force], a scan
     * the server already made for this 08:00 or 18:00 slot comes back right away.
     */
    suspend fun scanInbox(force: Boolean = false): InboxScan {
        var scan: InboxScan = json.decodeFromString(post(if (force) "/inbox/scans?force=1" else "/inbox/scans", "{}"))
        var failures = 0
        val deadline = System.currentTimeMillis() + 10 * 60_000
        while (scan.status == "running") {
            if (System.currentTimeMillis() > deadline) throw IOException("Timed out waiting for Claude")
            delay(5000)
            try {
                scan = json.decodeFromString(get("/inbox/scans/${scan.id}"))
                failures = 0
            } catch (e: IOException) {
                if (e is ApiException || ++failures >= 5) throw e
            }
        }
        return scan
    }

    suspend fun inboxProposals(): List<InboxProposal> = json.decodeFromString(get("/inbox/proposals"))

    /** [add] puts the proposal on the task list; otherwise it's dismissed. */
    suspend fun decideProposal(id: String, add: Boolean) {
        post("/inbox/proposals/$id/${if (add) "add" else "dismiss"}", "{}")
    }

    /** Sends a photo of a list (JPEG); Claude reads it into items. Poll [keepList] until it's not "reading". */
    suspend fun uploadKeepPhoto(jpeg: ByteArray): KeepList =
        json.decodeFromString(withContext(Dispatchers.IO) { call(request(url("/keep/lists")).post(jpeg.toRequestBody(JPEG_TYPE)).build()) })

    suspend fun keepList(id: String): KeepList = json.decodeFromString(get("/keep/lists/$id"))

    /** Adds the read items to the Keep note, except the [skip] indexes; [edits] are the owner's corrections, by index. */
    suspend fun approveKeepList(id: String, skip: List<Int>, edits: Map<Int, String>): KeepList =
        json.decodeFromString(post("/keep/lists/$id/approve", json.encodeToString(KeepApproval.serializer(), KeepApproval(skip, edits))))

    suspend fun dismissKeepList(id: String) {
        post("/keep/lists/$id/dismiss", "{}")
    }

    /**
     * The agent: its feed since [since] (everything recent without it), and what waits for the
     * owner. A server without the agent answers 404 ([ApiException.code]).
     */
    suspend fun agent(since: Long? = null): AgentState =
        agentJson.decodeFromString(get(if (since != null) "/agent?since=$since" else "/agent"))

    /** Blocking, for the sync worker. */
    fun agentBlocking(since: Long?): AgentState =
        agentJson.decodeFromString(call(request(url(if (since != null) "/agent?since=$since" else "/agent")).build()))

    suspend fun setAgentEnabled(enabled: Boolean) {
        val body = agentJson.encodeToString(AgentSettings.serializer(), AgentSettings(enabled))
        withContext(Dispatchers.IO) { call(request(url("/agent/settings")).patch(body.toRequestBody(JSON_TYPE)).build()) }
    }

    /** Starts a cycle (or gets the running one); 409 while the agent is switched off. */
    suspend fun startAgentRun(): AgentRun = agentJson.decodeFromString(post("/agent/runs", "{}"))

    suspend fun agentRun(id: String): AgentRun = agentJson.decodeFromString(get("/agent/runs/$id"))

    /** The answer comes later, as a `reply` feed item, when the returned run is done. */
    suspend fun sendAgentMessage(text: String): AgentMessageResult =
        agentJson.decodeFromString(post("/agent/messages", agentJson.encodeToString(TaskMessageRequest.serializer(), TaskMessageRequest(text))))

    suspend fun agentAction(id: String): AgentAction = agentJson.decodeFromString(get("/agent/actions/$id"))

    /** What the assistant bought or paid, newest first. */
    suspend fun purchases(): List<dev.moonbone.pocketclaude.agent.PurchaseRecord> = agentJson.decodeFromString(get("/agent/purchases"))

    /** The model and effort every Claude run on the server uses, with what it offers. */
    suspend fun claudeSettings(): ClaudeSettings = agentJson.decodeFromString(get("/settings/claude"))

    /** Changes only what's given; a kind set to null goes back to its recommended model. A bad value is a 400 whose message is the exception's. */
    suspend fun setClaudeSettings(effort: String? = null, kinds: Map<String, String?>? = null): ClaudeSettings {
        val body = claudePatchJson.encodeToString(ClaudeSettingsPatch.serializer(), ClaudeSettingsPatch(effort, kinds))
        return agentJson.decodeFromString(withContext(Dispatchers.IO) { call(request(url("/settings/claude")).patch(body.toRequestBody(JSON_TYPE)).build()) })
    }

    /** What the server's Claude runs cost over the last [days] days (1..30). */
    suspend fun usage(days: Int): UsageReport = agentJson.decodeFromString(get("/usage?days=$days"))

    /** [edit]'s text only when the owner changed it; the server then sends that instead of its draft. */
    suspend fun approveAgentAction(id: String, edit: ApproveEdit): AgentAction {
        val body = agentJson.encodeToString(ApproveEdit.serializer(), edit)
        return agentJson.decodeFromString(post("/agent/actions/$id/approve", body))
    }

    suspend fun dismissAgentAction(id: String): AgentAction = agentJson.decodeFromString(post("/agent/actions/$id/dismiss", "{}"))

    /**
     * A screenshot the assistant's browser took while buying ([name] from the purchase action's
     * payload): PNG or JPEG bytes. The name goes in as one path segment, so it can't reach
     * anything but that job's shots. [dir] is "purchases" or "browser" (a form the assistant filled in).
     */
    suspend fun agentShot(dir: String, id: String, name: String): ByteArray = withContext(Dispatchers.IO) {
        val target = url("/agent/$dir").newBuilder().addPathSegment(id).addPathSegment("shots").addPathSegment(name).build()
        call(request(target).build()) { it.bytes() }
    }

    /**
     * What the laptop's browser tab shows while a purchase waits for the owner to pass a "not a
     * robot" check: JPEG bytes and the shot's size in pixels. The size is read from the JPEG's own
     * header, which is what the server's X-Shot-* headers say too. Never saved anywhere.
     */
    suspend fun humanScreen(purchaseId: String): Pair<ByteArray, Pair<Int, Int>> = withContext(Dispatchers.IO) {
        val target = url("/agent/purchases").newBuilder().addPathSegment(purchaseId).addPathSegment("human").addPathSegment("screen").build()
        val bytes = call(request(target).build()) { it.bytes() }
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw ApiException(500, "The server sent no picture")
        bytes to (bounds.outWidth to bounds.outHeight)
    }

    /** Taps (normalized 0..1 over the shot), then a scroll, then text, then the saved username or password (`secret`), then a key, in that order; null parts are left out. */
    suspend fun humanAct(purchaseId: String, clicks: List<Pair<Float, Float>> = emptyList(), scroll: String? = null, text: String? = null, key: String? = null, secret: String? = null) {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("clicks", kotlinx.serialization.json.JsonArray(clicks.map { (x, y) ->
                kotlinx.serialization.json.buildJsonObject {
                    put("x", kotlinx.serialization.json.JsonPrimitive(x))
                    put("y", kotlinx.serialization.json.JsonPrimitive(y))
                }
            }))
            scroll?.let { put("scroll", kotlinx.serialization.json.JsonPrimitive(it)) }
            text?.let { put("text", kotlinx.serialization.json.JsonPrimitive(it)) }
            key?.let { put("key", kotlinx.serialization.json.JsonPrimitive(it)) }
            secret?.let { put("secret", kotlinx.serialization.json.JsonPrimitive(it)) }
        }.toString()
        post("/agent/purchases/$purchaseId/human/act", body)
    }

    /** The owner solved the check: the assistant carries on with the page. */
    suspend fun humanContinue(purchaseId: String) {
        post("/agent/purchases/$purchaseId/human/continue", "{}")
    }

    suspend fun routines(): List<dev.moonbone.pocketclaude.agent.Routine> =
        agentJson.decodeFromString<dev.moonbone.pocketclaude.agent.RoutineList>(get("/agent/routines")).routines

    /** Pauses or resumes a routine ([state] is "paused" or "active"). */
    suspend fun setRoutineState(id: String, state: String) {
        val body = agentJson.encodeToString(dev.moonbone.pocketclaude.agent.RoutineStateRequest.serializer(), dev.moonbone.pocketclaude.agent.RoutineStateRequest(state))
        withContext(Dispatchers.IO) { call(request(url("/agent/routines/$id")).patch(body.toRequestBody(JSON_TYPE)).build()) }
    }

    suspend fun deleteRoutine(id: String) {
        withContext(Dispatchers.IO) { call(request(url("/agent/routines/$id")).delete().build()) }
    }

    /** Runs a routine now, besides its schedule; the server answers at once and the result comes into the feed. */
    suspend fun runRoutine(id: String) {
        post("/agent/routines/$id/run", "{}")
    }

    suspend fun deleteAgentReminder(id: String) {
        withContext(Dispatchers.IO) { call(request(url("/agent/reminders/$id")).delete().build()) }
    }

    /** Replaces the server's list of places: ids, names and "update me when I leave", never coordinates. */
    suspend fun putAgentPlaces(places: List<PlaceRef>) {
        val body = agentJson.encodeToString(PlacesRequest.serializer(), PlacesRequest(places))
        withContext(Dispatchers.IO) { call(request(url("/agent/places")).put(body.toRequestBody(JSON_TYPE)).build()) }
    }

    /** Lines from the phone's record of geofence events, for the server's log: fence ids and times, never where. */
    suspend fun placeEvents(lines: List<String>) {
        val body = kotlinx.serialization.json.buildJsonObject {
            put("lines", kotlinx.serialization.json.JsonArray(lines.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        }.toString()
        post("/agent/places/events", body)
    }

    /** The phone rang a place reminder. 404 unknown, 409 no longer scheduled: both mean done. */
    suspend fun reminderFired(id: String): AgentReminder = agentJson.decodeFromString(post("/agent/reminders/$id/fired", "{}"))

    /** The phone left [placeId]: the run that writes the "on the way" update, or null when it isn't due. */
    suspend fun departure(placeId: String): AgentRun? =
        agentJson.decodeFromString<DepartureResult>(post("/agent/departures", agentJson.encodeToString(DepartureRequest.serializer(), DepartureRequest(placeId)))).run

    suspend fun deleteAgentMemory(id: String) {
        withContext(Dispatchers.IO) { call(request(url("/agent/memory/$id")).delete().build()) }
    }

    /** Blocking; called from UploadWorker. The body is the raw m4a, as the server expects. */
    fun uploadMeeting(file: File, title: String, lang: String, recorded: String): Meeting {
        val target = url("/meetings").newBuilder()
            .addQueryParameter("title", title)
            .addQueryParameter("lang", lang)
            .addQueryParameter("recorded", recorded)
            .build()
        return json.decodeFromString(call(request(target).post(file.asRequestBody(AUDIO_TYPE)).build()))
    }

    companion object {
        val json = Json { ignoreUnknownKeys = true }
        /** Leaves out null fields, so a PATCH only names what changes. */
        private val taskJson = Json { explicitNulls = false }
        /**
         * The agent's server is new: a null where a value has a default takes the default, and
         * an edit leaves out the fields the owner didn't touch.
         */
        private val agentJson = Json { ignoreUnknownKeys = true; coerceInputValues = true; explicitNulls = false }
        /** Unlike [agentJson] it writes nulls: inside `kinds` a null means "recommended". Absent top-level fields are left at their default. */
        private val claudePatchJson = Json { explicitNulls = true; encodeDefaults = false }
        private val JSON_TYPE = "application/json".toMediaType()
        private val AUDIO_TYPE = "audio/mp4".toMediaType()
        private val WAV_TYPE = "audio/wav".toMediaType()
        private val JPEG_TYPE = "image/jpeg".toMediaType()
        private val client = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.MINUTES)
            .build()
        /** The server writes something every 10 seconds, so a longer silence means the connection is gone. */
        private val streamClient = client.newBuilder().readTimeout(25, TimeUnit.SECONDS).build()
        /** Short timeouts: away from home the LAN address just doesn't answer. */
        private val mintClient = client.newBuilder()
            .connectTimeout(2, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
        /** Renew every 4 hours while on the home LAN; a JWT lasts 24. */
        private const val RENEW_SECONDS = 4 * 3600L
        private const val RETRY_MS = 10 * 60_000L
        private const val NO_JWT = "No valid day pass. Connect to home Wi-Fi so the app can get one."
    }
}
