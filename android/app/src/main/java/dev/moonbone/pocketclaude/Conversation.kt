package dev.moonbone.pocketclaude

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import dev.moonbone.pocketclaude.agent.AgentNotifier
import dev.moonbone.pocketclaude.assistant.RequestKeeper
import kotlin.coroutines.cancellation.CancellationException

/** Outlives any one screen, so a reply still lands in History after the overlay closes. */
object AppScope : CoroutineScope by MainScope()

enum class Phase { Idle, Listening, Thinking, Speaking }

data class TalkState(
    val phase: Phase = Phase.Idle,
    val heard: String = "",
    val reply: String = "",
    val sessionUrl: String? = null,
    val error: String? = null,
)

/** Listen → send to the server → speak and show the reply. Shared by the app and the assistant overlay. */
class Conversation(context: Context) {
    private val app = context.applicationContext
    private val prefs = Prefs(app)
    private val api = Api(app)
    private val history = History(app)

    private val _state = MutableStateFlow(TalkState())
    val state: StateFlow<TalkState> = _state

    // Only the latest request may update the screen.
    private var requestSeq = 0

    /** False while the assistant overlay is closed: a reply that comes then is notified instead. */
    var visible = true

    // What was on screen when the overlay opened, and whether the owner chose to share it.
    private val _screen = MutableStateFlow<ScreenContext?>(null)
    val screen: StateFlow<ScreenContext?> = _screen
    private val _shareScreen = MutableStateFlow(false)
    val shareScreen: StateFlow<Boolean> = _shareScreen

    /** A new overlay: whatever was captured before is gone, and sharing starts off. */
    fun resetScreen() {
        _screen.value = null
        _shareScreen.value = false
    }

    fun onScreenText(app: String, text: String) = _screen.update { (it ?: ScreenContext()).copy(app = app, text = text) }

    fun onScreenshot(jpeg: ByteArray) = _screen.update { (it ?: ScreenContext()).copy(jpeg = jpeg) }

    fun setShareScreen(share: Boolean) {
        _shareScreen.value = share
    }

    private val speaker = Speaker(app).also {
        it.onDone = { _state.update { s -> if (s.phase == Phase.Speaking) s.copy(phase = Phase.Idle) else s } }
    }

    private val listener = Listener(
        context,
        onPartial = { text -> _state.update { it.copy(heard = text) } },
        onResult = { text -> submit(text) },
        onAudio = { wav -> submitAudio(wav) },
        onError = { message -> _state.update { it.copy(phase = Phase.Idle, error = message) } },
    )

    fun listen() {
        speaker.stop()
        requestSeq++
        _state.value = TalkState(phase = Phase.Listening)
        listener.start(prefs.lang)
    }

    fun submit(text: String) = send(text) { lang, _, screenId -> api.command(text, lang, screenId) }

    /** A recorded request, for the laptop's Whisper; what it heard shows up while Claude works. */
    private fun submitAudio(wav: ByteArray) = send("") { lang, seq, screenId ->
        api.voiceCommand(wav, lang, screenId) { heard -> if (seq == requestSeq) _state.update { it.copy(heard = heard) } }
    }

    private fun send(text: String, request: suspend (lang: String, seq: Int, screenId: String?) -> Command) {
        listener.cancel()
        speaker.stop()
        val seq = ++requestSeq
        val lang = prefs.lang
        _state.value = TalkState(phase = Phase.Thinking, heard = text)
        val shared = _screen.value?.takeIf { _shareScreen.value && !it.isEmpty }
        RequestKeeper.begin(app)
        AppScope.launch {
            try {
                deliver(text, lang, seq, shared, request)
            } finally {
                RequestKeeper.end(app)
            }
        }
    }

    private suspend fun deliver(
        text: String,
        lang: String,
        seq: Int,
        shared: ScreenContext?,
        request: suspend (lang: String, seq: Int, screenId: String?) -> Command,
    ) {
        val result = try {
            request(lang, seq, shared?.let { api.uploadScreen(it) })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            history.add(HistoryEntry(System.currentTimeMillis(), text.ifEmpty { "(voice)" }, e.message ?: e.toString(), error = true))
            if (!visible) AgentNotifier.commandReply(app, e.message ?: e.toString(), failed = true)
            if (seq == requestSeq) _state.update { it.copy(phase = Phase.Idle, error = e.message ?: e.toString()) }
            return
        }
        val failed = result.status != "done"
        val reply = if (failed) result.error ?: "Claude failed" else result.reply.orEmpty()
        history.add(HistoryEntry(System.currentTimeMillis(), result.text?.ifEmpty { null } ?: text.ifEmpty { "(voice)" }, reply, result.sessionUrl, failed))
        // The overlay closed while it worked: the answer comes as a notification. Not a hand-off
        // to the agent ("the answer will come in a notification"): the agent's answer notifies itself.
        if (!visible) {
            if (failed || result.agentRun == null) AgentNotifier.commandReply(app, reply, failed)
            return
        }
        if (seq != requestSeq) return
        if (failed) {
            _state.update { it.copy(phase = Phase.Idle, error = reply) }
        } else if (prefs.speakReplies) {
            _state.update { it.copy(phase = Phase.Speaking, reply = reply, sessionUrl = result.sessionUrl) }
            speaker.speak(result.speak ?: reply, lang)
        } else {
            _state.update { it.copy(phase = Phase.Idle, reply = reply, sessionUrl = result.sessionUrl) }
        }
    }

    /** The mic button while listening: done talking, send what was said. */
    fun finishListening() = listener.finish()

    /** Stops listening and speaking; a request already sent keeps going. */
    fun stop() {
        listener.cancel()
        speaker.stop()
        _state.update { if (it.phase == Phase.Listening || it.phase == Phase.Speaking) it.copy(phase = Phase.Idle) else it }
    }

    fun close() {
        stop()
        speaker.shutdown()
    }
}
