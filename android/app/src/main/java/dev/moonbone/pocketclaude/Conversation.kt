package dev.moonbone.pocketclaude

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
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

    fun submit(text: String) = send(text) { lang, _ -> api.command(text, lang) }

    /** A recorded request, for the laptop's Whisper; what it heard shows up while Claude works. */
    private fun submitAudio(wav: ByteArray) = send("") { lang, seq ->
        api.voiceCommand(wav, lang) { heard -> if (seq == requestSeq) _state.update { it.copy(heard = heard) } }
    }

    private fun send(text: String, request: suspend (lang: String, seq: Int) -> Command) {
        listener.cancel()
        speaker.stop()
        val seq = ++requestSeq
        val lang = prefs.lang
        _state.value = TalkState(phase = Phase.Thinking, heard = text)
        AppScope.launch {
            val result = try {
                request(lang, seq)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                history.add(HistoryEntry(System.currentTimeMillis(), text.ifEmpty { "(voice)" }, e.message ?: e.toString(), error = true))
                if (seq == requestSeq) _state.update { it.copy(phase = Phase.Idle, error = e.message ?: e.toString()) }
                return@launch
            }
            val failed = result.status != "done"
            val reply = if (failed) result.error ?: "Claude failed" else result.reply.orEmpty()
            history.add(HistoryEntry(System.currentTimeMillis(), result.text?.ifEmpty { null } ?: text.ifEmpty { "(voice)" }, reply, result.sessionUrl, failed))
            if (seq != requestSeq) return@launch
            if (failed) {
                _state.update { it.copy(phase = Phase.Idle, error = reply) }
            } else if (prefs.speakReplies) {
                _state.update { it.copy(phase = Phase.Speaking, reply = reply, sessionUrl = result.sessionUrl) }
                speaker.speak(result.speak ?: reply, lang)
            } else {
                _state.update { it.copy(phase = Phase.Idle, reply = reply, sessionUrl = result.sessionUrl) }
            }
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
