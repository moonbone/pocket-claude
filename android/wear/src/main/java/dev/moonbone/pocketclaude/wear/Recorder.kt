package dev.moonbone.pocketclaude.wear

import android.Manifest
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.annotation.RequiresPermission
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

private const val TAG = "PocketWear"
private const val RATE = 16_000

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
 * Records one utterance as 16 kHz mono WAV for the server's Whisper (the watch
 * has no Hebrew recognizer either). Same end-pointing as the phone: ends after
 * a 2 s pause once speech started, at 30 s, or when [stop] is set. Returns
 * null if nobody spoke within 8 s. [level] gets 0..1 every 100 ms for the UI.
 */
@RequiresPermission(Manifest.permission.RECORD_AUDIO)
fun recordUtterance(stop: AtomicBoolean, level: (Float) -> Unit): ByteArray? {
    val chunk = RATE / 10
    val minBuffer = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, chunk * 4))
    if (rec.state != AudioRecord.STATE_INITIALIZED) {
        rec.release()
        throw IllegalStateException("Microphone unavailable")
    }
    val pcm = ByteArrayOutputStream()
    val buf = ShortArray(chunk)
    var noiseFloor = Double.MAX_VALUE
    var peak = 0.0
    var spoke = false
    var quietChunks = 0
    var chunks = 0
    var ended = "max length"
    try {
        rec.startRecording()
        while (!stop.get() && chunks < MAX_CHUNKS) {
            val n = rec.read(buf, 0, chunk)
            if (n <= 0) {
                ended = "read error"
                break
            }
            chunks++
            val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            var sum = 0.0
            for (i in 0 until n) {
                bytes.putShort(buf[i])
                sum += buf[i].toDouble() * buf[i]
            }
            pcm.write(bytes.array())
            val rms = sqrt(sum / n)
            peak = maxOf(peak, rms)
            level((rms / 3000.0).coerceIn(0.0, 1.0).toFloat())
            // The first 100 ms can hold the start buzz or the tap; skip it. Until
            // speech starts, the quietest moment so far is the room's noise level,
            // capped so that talking straight away can't pass for background noise.
            if (chunks == 1) continue
            if (!spoke) noiseFloor = minOf(noiseFloor, rms, MAX_FLOOR)
            if (chunks <= 4) continue
            // Hysteresis: speech must be clearly loud to start, but softer words
            // and trailing syllables still count as talking once it has.
            val talking = if (spoke) rms > maxOf(noiseFloor * KEEP_FACTOR, MIN_KEEP) else rms > maxOf(noiseFloor * START_FACTOR, MIN_START)
            if (talking) {
                spoke = true
                quietChunks = 0
            } else if (spoke && ++quietChunks >= END_QUIET_CHUNKS) {
                ended = "pause"
                break
            }
            if (!spoke && chunks >= NO_SPEECH_CHUNKS) {
                ended = "no speech"
                break
            }
        }
        if (stop.get()) ended = "stopped"
    } finally {
        rec.stop()
        rec.release()
        Log.i(TAG, "recorded ${chunks * 100} ms, ended=$ended noise=${noiseFloor.toInt()} peak=${peak.toInt()} spoke=$spoke")
    }
    if (!spoke && !stop.get()) return null
    return wav(pcm.toByteArray())
}

private fun wav(pcm: ByteArray): ByteArray {
    val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(36 + pcm.size); put("WAVE".toByteArray())
        put("fmt ".toByteArray()); putInt(16); putShort(1); putShort(1); putInt(RATE); putInt(RATE * 2); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(pcm.size)
    }
    return header.array() + pcm
}
