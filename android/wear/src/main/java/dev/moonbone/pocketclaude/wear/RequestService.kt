package dev.moonbone.pocketclaude.wear

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Runs while any request waits on Claude (tens of seconds, sometimes minutes).
 * With the screen off the watch would otherwise doze: the CPU sleeps through
 * the polling delay and the network is cut. A foreground service plus a
 * bounded wake lock keeps the poll going until the reply is in.
 */
class RequestService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null
    private var watcher: Job? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pocketclaude:request")
            .apply { acquire(6 * 60_000L) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ServiceCompat.startForeground(this, Notify.WORKING_ID, Notify.working(this, intent?.getStringExtra(EXTRA_HEARD)), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        // Stops itself rather than being stopped, so it never ends before startForeground.
        if (watcher == null) {
            watcher = AppScope.launch {
                Ask.inFlight.first { it == 0 }
                ServiceCompat.stopForeground(this@RequestService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        watcher?.cancel()
        wakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val EXTRA_HEARD = "heard"
        private var running = false

        /** Starts the service, or redraws its notification, while [Ask.inFlight] is above zero. Main thread only. */
        fun sync(context: Context, heard: String? = null) {
            when {
                Ask.inFlight.value == 0 -> Unit
                // Already in the foreground: a new start from the background could be refused, so just redraw.
                running -> Notify.updateWorking(context, heard)
                else -> try {
                    ContextCompat.startForegroundService(context, Intent(context, RequestService::class.java).putExtra(EXTRA_HEARD, heard))
                } catch (e: Exception) {
                    // The app wasn't in front (it always is when a request starts): the request still runs, less reliably.
                    Log.w("PocketWear", "couldn't start the request service", e)
                }
            }
        }
    }
}
