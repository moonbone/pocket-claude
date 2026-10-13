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

/**
 * Records one utterance as 16 kHz mono WAV for the server's Whisper (the watch
 * has no Hebrew recognizer either). Same end-pointing as the phone: ends after
 * ~1.2 s of quiet once speech started, at 20 s, or when [stop] is set. Returns
 * null if nobody spoke within 6 s. [level] gets 0..1 every 100 ms for the UI.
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
    try {
        rec.startRecording()
        while (!stop.get() && chunks < 200) {
            val n = rec.read(buf, 0, chunk)
            if (n <= 0) break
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
            // The quietest of the first 300 ms is the room's noise level.
            if (chunks <= 3) {
                noiseFloor = minOf(noiseFloor, rms)
                continue
            }
            val loud = rms > maxOf(noiseFloor * 2.5, 400.0)
            if (loud) {
                spoke = true
                quietChunks = 0
            } else if (spoke && ++quietChunks >= 12) {
                break
            }
            if (!spoke && chunks >= 60) break
        }
    } finally {
        rec.stop()
        rec.release()
        Log.i(TAG, "recorded ${chunks * 100} ms, noise=${noiseFloor.toInt()} peak=${peak.toInt()} spoke=$spoke stopped=${stop.get()}")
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
