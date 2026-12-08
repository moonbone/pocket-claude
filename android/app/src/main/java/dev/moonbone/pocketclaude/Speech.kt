package dev.moonbone.pocketclaude

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionSupport
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import androidx.annotation.RequiresPermission
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

private const val TAG = "PocketSpeech"

/**
 * Turns speech into a request. Must be used from the main thread.
 *
 * The phone's on-device recognizer is used when it has the language
 * installed. Otherwise (Hebrew, on a Pixel with no Hebrew pack) the request
 * is recorded and handed over as WAV for the laptop's Whisper to transcribe;
 * Google's other recognizers here are offline-only too and lack Hebrew.
 */
class Listener(
    private val context: Context,
    private val onPartial: (String) -> Unit,
    private val onResult: (String) -> Unit,
    private val onAudio: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    private var recognizer: SpeechRecognizer? = null
    private var recording: Job? = null
    private val stopRecording = AtomicBoolean(false)

    fun start(lang: String) {
        cancel()
        val locale = localeTag(lang)
        if (Build.VERSION.SDK_INT < 31 || !SpeechRecognizer.isOnDeviceRecognitionAvailable(context)) return record()
        if (Build.VERSION.SDK_INT < 33) return recognize(locale)
        // Each support check runs in Google's speech service, which then keeps
        // the mic open on our behalf long after the overlay closes. So check
        // at most once a day and otherwise go by the cached answer.
        val cached = support.getStringSet(KEY_INSTALLED, null)
        if (cached != null && System.currentTimeMillis() - support.getLong(KEY_CHECKED, 0) < CHECK_EVERY_MS) {
            return if (cached.any { sameLanguage(it, locale) }) recognize(locale) else record()
        }
        checkOnDevice(locale)
    }

    private val support = context.applicationContext.getSharedPreferences("speech", Context.MODE_PRIVATE)

    /** Done talking: whatever was heard so far is sent. */
    fun finish() {
        stopRecording.set(true)
        recognizer?.stopListening()
    }

    /** Ends listening and discards whatever was heard. */
    fun cancel() {
        stopRecording.set(true)
        recording?.cancel()
        recording = null
        recognizer?.destroy()
        recognizer = null
    }

    private fun intent(locale: String) = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
    }

    @androidx.annotation.RequiresApi(33)
    private fun checkOnDevice(locale: String) {
        val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = r
        r.checkRecognitionSupport(intent(locale), context.mainExecutor, object : RecognitionSupportCallback {
            override fun onSupportResult(support: RecognitionSupport) {
                if (recognizer !== r) return
                Log.i(TAG, "on-device installed=${support.installedOnDeviceLanguages} pending=${support.pendingOnDeviceLanguages} supported=${support.supportedOnDeviceLanguages}")
                this@Listener.support.edit()
                    .putStringSet(KEY_INSTALLED, support.installedOnDeviceLanguages.toSet())
                    .putLong(KEY_CHECKED, System.currentTimeMillis())
                    .apply()
                r.destroy()
                recognizer = null
                when {
                    support.installedOnDeviceLanguages.any { sameLanguage(it, locale) } -> recognize(locale)
                    else -> {
                        // Ask for the language pack once it exists, so later requests stay on the phone.
                        if (support.supportedOnDeviceLanguages.any { sameLanguage(it, locale) }) {
                            SpeechRecognizer.createOnDeviceSpeechRecognizer(context).apply {
                                triggerModelDownload(intent(locale))
                                destroy()
                            }
                        }
                        record()
                    }
                }
            }

            override fun onError(error: Int) {
                if (recognizer !== r) return
                Log.i(TAG, "on-device support check failed: $error")
                r.destroy()
                recognizer = null
                record()
            }
        })
    }

    private fun recognize(locale: String) {
        val r = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        recognizer = r
        r.setRecognitionListener(object : RecognitionListener {
            override fun onPartialResults(results: Bundle) {
                results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial)
            }

            override fun onResults(results: Bundle) {
                val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
                cancel()
                if (text.isBlank()) onError("Didn't catch that") else onResult(text)
            }

            override fun onError(error: Int) {
                if (recognizer !== r) return
                Log.i(TAG, "on-device recognition failed: $error")
                cancel()
                when (error) {
                    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> onError("Didn't catch that")
                    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> onError(NO_MIC)
                    else -> record()
                }
            }

            override fun onReadyForSpeech(params: Bundle?) {}
            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {}
            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        r.startListening(intent(locale))
    }

    private fun record() {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            return onError(NO_MIC)
        }
        stopRecording.set(false)
        recording = AppScope.launch {
            val wav = try {
                withContext(Dispatchers.IO) { recordUtterance(stopRecording) }
            } catch (e: Exception) {
                Log.w(TAG, "recording failed", e)
                null
            }
            if (!isActive) return@launch
            recording = null
            if (wav == null) onError("Didn't catch that") else onAudio(wav)
        }
    }

    private companion object {
        const val NO_MIC = "Microphone permission is missing — open the app once to grant it"
        const val KEY_INSTALLED = "installedOnDevice"
        const val KEY_CHECKED = "checkedAt"
        const val CHECK_EVERY_MS = 24 * 60 * 60 * 1000L

        fun sameLanguage(a: String, b: String): Boolean {
            fun lang(tag: String) = Locale.forLanguageTag(tag).language.let { if (it == "iw") "he" else it }
            return lang(a) == lang(b)
        }
    }
}

const val RATE = 16_000

// End-pointing, in 100 ms chunks. A 2 s pause ends the request: shorter cut
// people off while they thought mid-sentence.
private const val END_QUIET_CHUNKS = 20
private const val NO_SPEECH_CHUNKS = 80
private const val MAX_CHUNKS = 300
private const val START_FACTOR = 2.5
private const val KEEP_FACTOR = 1.5
private const val MIN_START = 400.0
private const val MIN_KEEP = 250.0
private const val MAX_FLOOR = 1500.0

/**
 * Decides when an utterance is over, from the loudness of each 100 ms chunk. Shared by the
 * phone's microphone ([recordUtterance]) and the car's (the car screen).
 */
class Endpointer {
    var chunks = 0
        private set
    var noiseFloor = Double.MAX_VALUE
        private set
    var peak = 0.0
        private set
    var spoke = false
        private set
    private var quietChunks = 0

    /** The reason to stop after this chunk, or null to go on. */
    fun feed(rms: Double): String? = step(rms) ?: if (chunks >= MAX_CHUNKS) "max length" else null

    private fun step(rms: Double): String? {
        chunks++
        peak = maxOf(peak, rms)
        // The first 100 ms can hold the start buzz or the tap; skip it. Until
        // speech starts, the quietest moment so far is the room's noise level,
        // capped so that talking straight away can't pass for background noise.
        if (chunks == 1) return null
        if (!spoke) noiseFloor = minOf(noiseFloor, rms, MAX_FLOOR)
        if (chunks <= 4) return null
        // Hysteresis: speech must be clearly loud to start, but softer words
        // and trailing syllables still count as talking once it has.
        val talking = if (spoke) rms > maxOf(noiseFloor * KEEP_FACTOR, MIN_KEEP) else rms > maxOf(noiseFloor * START_FACTOR, MIN_START)
        if (talking) {
            spoke = true
            quietChunks = 0
        } else if (spoke && ++quietChunks >= END_QUIET_CHUNKS) {
            return "pause"
        }
        if (!spoke && chunks >= NO_SPEECH_CHUNKS) return "no speech"
        return null
    }
}

/** Loudness (RMS) of [count] little-endian 16-bit samples held in [bytes]. */
fun pcmRms(bytes: ByteArray, count: Int): Double {
    var sum = 0.0
    for (i in 0 until count) {
        val v = ((bytes[2 * i + 1].toInt() shl 8) or (bytes[2 * i].toInt() and 0xff)).toShort().toDouble()
        sum += v * v
    }
    return if (count == 0) 0.0 else sqrt(sum / count)
}

/**
 * Records one utterance as 16 kHz mono WAV. Ends after a 2 s pause once
 * speech has started, at 30 s, or when [stop] is set. Returns null if nobody
 * spoke within 8 s.
 */
@RequiresPermission(Manifest.permission.RECORD_AUDIO)
private fun recordUtterance(stop: AtomicBoolean): ByteArray? {
    val chunk = RATE / 10 // 100 ms of samples
    val minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, chunk * 4))
    val pcm = ByteArrayOutputStream()
    val buf = ShortArray(chunk)
    val end = Endpointer()
    var ended = "max length"
    try {
        rec.startRecording()
        while (!stop.get()) {
            val n = rec.read(buf, 0, chunk)
            if (n <= 0) {
                ended = "read error"
                break
            }
            val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            var sum = 0.0
            for (i in 0 until n) {
                bytes.putShort(buf[i])
                sum += buf[i].toDouble() * buf[i]
            }
            pcm.write(bytes.array())
            ended = end.feed(sqrt(sum / n)) ?: continue
            break
        }
        if (stop.get()) ended = "stopped"
    } finally {
        rec.stop()
        rec.release()
        Log.i(TAG, "recorded ${end.chunks * 100} ms, ended=$ended noise=${end.noiseFloor.toInt()} peak=${end.peak.toInt()} spoke=${end.spoke}")
    }
    if (!end.spoke && !stop.get()) return null
    return wav(pcm.toByteArray())
}

/**
 * One utterance for dictation (the assistant's message box): the same recording as a voice
 * request, until a pause, [stop], or 30 s. Null if nobody spoke.
 */
@RequiresPermission(Manifest.permission.RECORD_AUDIO)
suspend fun recordDictation(stop: AtomicBoolean): ByteArray? = withContext(Dispatchers.IO) { recordUtterance(stop) }

/** 16 kHz mono 16-bit [pcm] with a WAV header, which is what the server's `/voice` takes. */
fun wav(pcm: ByteArray): ByteArray {
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
        put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(RATE); putInt(RATE * 2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(pcm.size)
    }
    return header.array() + pcm
}

/** TextToSpeech that queues the first utterance until the engine is ready. */
class Speaker(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var ready = false
    private var pending: Pair<String, String>? = null
    var onDone: (() -> Unit)? = null

    private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
        ready = status == TextToSpeech.SUCCESS
        pending?.let { (text, lang) -> speak(text, lang) }
        pending = null
    }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) {
                main.post { onDone?.invoke() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { onDone?.invoke() }
            }
        })
    }

    fun speak(text: String, lang: String) {
        if (text.isBlank()) return onDone?.invoke() ?: Unit
        if (!ready) {
            pending = text to lang
            return
        }
        tts.language = Locale.forLanguageTag(localeTag(lang))
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "reply")
    }

    fun stop() {
        pending = null
        tts.stop()
    }

    fun shutdown() = tts.shutdown()
}
