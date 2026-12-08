package dev.moonbone.pocketclaude.car

import android.Manifest
import android.content.pm.PackageManager
import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.media.CarAudioRecord
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.coroutineScope
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.Endpointer
import dev.moonbone.pocketclaude.RATE
import dev.moonbone.pocketclaude.pcmRms
import dev.moonbone.pocketclaude.recordDictation
import dev.moonbone.pocketclaude.wav
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/** Record a message to the assistant, send it as a voice request, and say the answer aloud. */
class RecordCarScreen(carContext: CarContext, private val session: PocketCarSession) : Screen(carContext) {
    private enum class Step { ASKING, RECORDING, SENDING, DONE, FAILED }

    private var step = Step.ASKING
    private var text = ""
    private val stop = AtomicBoolean(false)
    private var cancelled = false

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                cancelled = true
                stop.set(true)
            }
        })
        begin()
    }

    private fun granted() =
        carContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun begin() {
        if (granted()) return start()
        // The prompt appears on the phone; the car screen waits.
        carContext.requestPermissions(listOf(Manifest.permission.RECORD_AUDIO)) { allowed, _ ->
            if (allowed.isNotEmpty()) start() else fail("אין הרשאת מיקרופון. אפשר לענות מההתראה.")
        }
    }

    private fun start() {
        step = Step.RECORDING
        invalidate()
        lifecycle.coroutineScope.launch {
            val audio = try {
                withContext(Dispatchers.IO) { capture() }
            } catch (e: Exception) {
                null
            }
            if (cancelled) return@launch
            if (audio == null) return@launch fail("לא שמעתי כלום")
            send(audio)
        }
    }

    /**
     * The car's own microphone where the host can give it (car API 5); otherwise the phone's, which
     * is next to the driver anyway. Null if nobody spoke.
     */
    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun capture(): ByteArray? {
        if (carContext.carAppApiLevel < 5) return recordDictation(stop)
        val rec = CarAudioRecord.create(carContext)
        val pcm = ByteArrayOutputStream()
        val chunkBytes = RATE / 10 * 2 // 100 ms of 16-bit samples
        val buf = ByteArray(chunkBytes)
        val end = Endpointer()
        try {
            rec.startRecording()
            while (!stop.get()) {
                // A read can return less than asked: fill the 100 ms the endpointer works in.
                var got = 0
                while (got < chunkBytes) {
                    val n = rec.read(buf, got, chunkBytes - got)
                    if (n <= 0) return if (pcm.size() > RATE) wav(pcm.toByteArray()) else null
                    got += n
                }
                pcm.write(buf, 0, chunkBytes)
                if (end.feed(pcmRms(buf, chunkBytes / 2)) != null) break
            }
        } finally {
            rec.stopRecording()
        }
        // Stopped by the driver: send what there is if it is longer than half a second.
        return if (end.spoke || (stop.get() && pcm.size() > RATE)) wav(pcm.toByteArray()) else null
    }

    private suspend fun send(audio: ByteArray) {
        step = Step.SENDING
        text = "שולח…"
        invalidate()
        try {
            val cmd = Api(carContext).voiceCommand(audio, "he") { heard ->
                text = "שמעתי: $heard"
                invalidate()
            }
            if (cancelled) return
            // If the assistant answers later, Api.voiceCommand has already queued AgentRunWorker for
            // it: that answer arrives as a messaging notification, which the car reads out.
            cmd.speak?.takeIf { it.isNotBlank() }?.let { session.speaker.speak(it, "he") }
            text = cmd.reply?.takeIf { it.isNotBlank() } ?: cmd.error ?: "נשלח"
            step = Step.DONE
            invalidate()
        } catch (e: Exception) {
            if (!cancelled) fail(e.message ?: "אין חיבור לשרת")
        }
    }

    private fun fail(message: String) {
        text = message
        step = Step.FAILED
        invalidate()
    }

    private fun action(title: String, onClick: () -> Unit) = Action.Builder().setTitle(title).setOnClickListener(onClick).build()

    override fun onGetTemplate(): Template {
        val builder = when (step) {
            Step.ASKING -> MessageTemplate.Builder("מבקש הרשאת מיקרופון בטלפון…").setLoading(true)
            Step.RECORDING -> MessageTemplate.Builder("מקליט… דבר עכשיו")
                .addAction(action("שלח") { stop.set(true) })
                .addAction(action("ביטול") {
                    cancelled = true
                    stop.set(true)
                    screenManager.pop()
                })
            Step.SENDING -> MessageTemplate.Builder(text).setLoading(true)
            Step.DONE, Step.FAILED -> MessageTemplate.Builder(text)
                .addAction(action("אישור") { screenManager.pop() })
        }
        builder.setTitle("הודעה לעוזר")
        if (step == Step.DONE || step == Step.FAILED) builder.setHeaderAction(Action.BACK)
        return builder.build()
    }
}
