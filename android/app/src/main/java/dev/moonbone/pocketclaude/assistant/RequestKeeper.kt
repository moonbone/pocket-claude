package dev.moonbone.pocketclaude.assistant

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dev.moonbone.pocketclaude.R

/**
 * Keeps the app running while a request to Claude is on its way. Once the
 * assistant overlay closes the app is in the background, and Android freezes
 * it within seconds: a request with a screenshot, still uploading, never
 * reached the server. A short foreground service (a quiet notification) keeps
 * it going until the answer is back; Android ends it after a few minutes,
 * by which time the request is on the server anyway.
 */
class RequestKeeper : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "Sending to the assistant", NotificationManager.IMPORTANCE_MIN))
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("שולח לעוזר…")
            .setSilent(true)
            .setOngoing(true)
            .build()
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE else 0
        try {
            ServiceCompat.startForeground(this, ID, notification, type)
        } catch (e: Exception) {
            Log.w(TAG, "could not keep the request going", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // A short service must stop when its time is up, or the app is killed.
    override fun onTimeout(startId: Int) = stopSelf()
    override fun onTimeout(startId: Int, fgsType: Int) = stopSelf()

    companion object {
        private const val TAG = "RequestKeeper"
        private const val CHANNEL = "request-keeper"
        private const val ID = 7301
        // Main thread only (AppScope), so a plain counter.
        private var inFlight = 0

        fun begin(context: Context) {
            if (inFlight++ > 0) return
            try {
                context.startForegroundService(Intent(context, RequestKeeper::class.java))
            } catch (e: Exception) {
                // Not allowed from the background; the request still goes while the app runs.
                Log.w(TAG, "could not start", e)
            }
        }

        fun end(context: Context) {
            if (inFlight == 0 || --inFlight > 0) return
            context.stopService(Intent(context, RequestKeeper::class.java))
        }
    }
}
