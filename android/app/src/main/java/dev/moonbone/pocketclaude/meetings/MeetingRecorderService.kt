package dev.moonbone.pocketclaude.meetings

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.moonbone.pocketclaude.MainActivity
import dev.moonbone.pocketclaude.Prefs
import dev.moonbone.pocketclaude.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.DateFormat
import java.util.Date

/**
 * Records a meeting as mono 16 kHz AAC (about 15 MB an hour) under a
 * foreground notification with a Stop button, then queues the upload.
 */
class MeetingRecorderService : Service() {
    private var recorder: MediaRecorder? = null
    private var file: File? = null
    private var title = ""
    private var lang = "he"
    private var started = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> start(intent.getStringExtra(EXTRA_TITLE).orEmpty())
            ACTION_STOP -> finish()
        }
        return START_NOT_STICKY
    }

    private fun start(requestedTitle: String) {
        if (recorder != null) return
        started = System.currentTimeMillis()
        title = requestedTitle.ifBlank { "Meeting " + DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(started)) }
        lang = Prefs(this).lang
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)

        val out = File(File(filesDir, "meetings").apply { mkdirs() }, "meeting-$started.m4a")
        file = out
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(16_000)
            r.setAudioEncodingBitRate(32_000)
            r.setOutputFile(out.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            r.release()
            out.delete()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        recorder = r
        _recordingSince.value = started
    }

    private fun finish() {
        val r = recorder
        recorder = null
        _recordingSince.value = null
        if (r != null) {
            val stopped = runCatching { r.stop() }.isSuccess
            r.release()
            val out = file
            if (stopped && out != null && out.length() > 0) {
                UploadWorker.enqueue(this, out, title, lang, started)
            } else {
                out?.delete()
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (recorder != null) finish()
        super.onDestroy()
    }

    private fun notification(): android.app.Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Meeting recording", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, MeetingRecorderService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("Recording: $title")
            .setUsesChronometer(true)
            .setWhen(started)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    companion object {
        private const val ACTION_START = "start"
        private const val ACTION_STOP = "stop"
        private const val EXTRA_TITLE = "title"
        private const val CHANNEL = "recording"
        private const val NOTIFICATION_ID = 1

        private val _recordingSince = MutableStateFlow<Long?>(null)

        /** Start time of the recording in progress, or null. */
        val recordingSince: StateFlow<Long?> = _recordingSince

        fun start(context: Context, title: String) {
            ContextCompat.startForegroundService(
                context,
                Intent(context, MeetingRecorderService::class.java).setAction(ACTION_START).putExtra(EXTRA_TITLE, title),
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, MeetingRecorderService::class.java).setAction(ACTION_STOP))
        }
    }
}
