package dev.moonbone.pocketclaude.wear

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/** Outlives the activity, so a reply still lands after the screen goes off. */
object AppScope : CoroutineScope by MainScope()

enum class Phase { Idle, Listening, Working, Done, Failed }

data class AskState(
    val phase: Phase = Phase.Idle,
    val heard: String = "",
    val stage: String = "",
    val reply: String = "",
    val since: Long = 0,
    val historyTime: Long? = null,
)

private sealed interface Request {
    val shown: String

    data class Text(val text: String, val lang: String) : Request {
        override val shown get() = text
    }

    data class Voice(val wav: ByteArray, val lang: String) : Request {
        override val shown get() = ""
    }

    data class Action(val meetingId: String, val index: Int, val text: String) : Request {
        override val shown get() = text
    }
}

/**
 * The one conversation on the watch: listen → send → wait → buzz. Requests
 * run in [AppScope] under [RequestService], so turning the wrist away is fine;
 * the reply then arrives as a notification.
 */
object Ask {
    private val _state = MutableStateFlow(AskState())
    val state: StateFlow<AskState> = _state

    private val _level = MutableStateFlow(0f)

    /** Microphone level, 0..1, while listening. */
    val level: StateFlow<Float> = _level

    private val _inFlight = MutableStateFlow(0)

    /** Requests still waiting on Claude; drives RequestService, the tile and the complication. */
    val inFlight: StateFlow<Int> = _inFlight

    /** Whether the app is on screen. If not, a reply becomes a notification. */
    @Volatile
    var visible = false

    // Only the latest request may update the screen.
    private var seq = 0
    private var recording: Job? = null
    private val stopRecording = AtomicBoolean(false)
    private var last: Request? = null

    fun listen(context: Context) {
        val app = context.applicationContext
        cancelListening()
        last = null
        if (app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return fail("Microphone permission is missing")
        }
        if (!Settings(app).configured) return fail(NOT_SET_UP)
        val mine = ++seq
        stopRecording.set(false)
        _level.value = 0f
        _state.value = AskState(phase = Phase.Listening)
        Buzz.tick(app)
        recording = AppScope.launch {
            val wav = try {
                withContext(Dispatchers.IO) { recordUtterance(stopRecording) { _level.value = it } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("PocketWear", "recording failed", e)
                null
            }
            recording = null
            if (mine != seq) return@launch
            if (wav == null) {
                Buzz.error(app)
                return@launch fail("Didn't catch that")
            }
            Buzz.tick(app)
            submit(app, Request.Voice(wav, Settings(app).lang))
        }
    }

    /** Done talking: send what was said. */
    fun finishListening() = stopRecording.set(true)

    fun cancelListening() {
        stopRecording.set(true)
        recording?.cancel()
        recording = null
        if (_state.value.phase == Phase.Listening) {
            seq++
            _state.value = AskState()
        }
    }

    fun send(context: Context, text: String) {
        val app = context.applicationContext
        if (text.isBlank()) return
        if (!Settings(app).configured) return fail(NOT_SET_UP)
        submit(app, Request.Text(text.trim(), langOf(text, Settings(app).lang)))
    }

    /** "Do it" on a meeting action item, which the owner has just read and confirmed. */
    fun runAction(context: Context, meetingId: String, index: Int, text: String) =
        submit(context.applicationContext, Request.Action(meetingId, index, text))

    fun canRetry(): Boolean = last != null

    fun retry(context: Context) {
        last?.let { submit(context.applicationContext, it) }
    }

    /** Back to the start screen; a request already sent keeps going. */
    fun clear() {
        cancelListening()
        if (_state.value.phase != Phase.Working) _state.value = AskState()
    }

    private fun fail(message: String) {
        _state.value = AskState(phase = Phase.Failed, reply = message)
    }

    private fun submit(app: Context, request: Request) {
        last = request
        val mine = ++seq
        val sending = if (request is Request.Voice) "Sending…" else "Asking Claude…"
        _state.value = AskState(phase = Phase.Working, heard = request.shown, stage = sending, since = System.currentTimeMillis())
        _inFlight.update { it + 1 }
        RequestService.sync(app)
        Surfaces.refresh(app)

        fun progress(stage: String, heard: String? = null) {
            if (mine == seq) _state.update { it.copy(stage = stage, heard = heard ?: it.heard) }
            RequestService.sync(app, heard)
        }

        AppScope.launch {
            val api = Api(app)
            val entry = try {
                val start = when (request) {
                    is Request.Text -> api.command(request.text, request.lang)
                    is Request.Voice -> api.voice(request.wav, request.lang)
                    is Request.Action -> api.runAction(request.meetingId, request.index)
                }
                progress(if (request is Request.Voice && start.text.isNullOrEmpty()) "Transcribing…" else "Claude is working…")
                val cmd = api.poll(start) { heard -> progress("Claude is working…", heard) }
                cmd.agentRun?.let { run -> AppScope.launch { PhoneLink.agentRun(app, run) } }
                val failed = cmd.status != "done"
                HistoryEntry(
                    time = System.currentTimeMillis(),
                    text = cmd.text?.ifEmpty { null } ?: request.shown.ifEmpty { "(voice)" },
                    reply = if (failed) cmd.error ?: "Claude failed" else cmd.reply.orEmpty().ifEmpty { "(no reply)" },
                    error = failed,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                HistoryEntry(System.currentTimeMillis(), request.shown.ifEmpty { "(voice)" }, e.message ?: e.toString(), error = true)
            }
            History(app).add(entry)
            if (!entry.error) last = null
            _inFlight.update { it - 1 }
            if (mine == seq) {
                _state.value = AskState(
                    phase = if (entry.error) Phase.Failed else Phase.Done,
                    heard = entry.text,
                    reply = entry.reply,
                    historyTime = entry.time,
                )
            }
            if (visible) {
                if (entry.error) Buzz.error(app) else Buzz.reply(app)
            } else {
                Notify.reply(app, entry)
            }
            RequestService.sync(app)
            Surfaces.refresh(app)
        }
    }

    private const val NOT_SET_UP = "Not set up yet. Open Settings here and tap \"Get from phone\"."
}
