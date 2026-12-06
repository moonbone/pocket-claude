package dev.moonbone.pocketclaude.tasks

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.MainActivity
import dev.moonbone.pocketclaude.Prefs
import dev.moonbone.pocketclaude.R
import dev.moonbone.pocketclaude.ui.INBOX
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The server scans the Gmail inbox for tasks at 07:55 and 17:55. Every 15 minutes this asks it
 * for the current slot's scan, and the first time a scan has new proposals, notifies; the
 * notification opens the screen where the owner adds or dismisses them.
 *
 * Asking is cheap: the server returns the slot's scan, and only starts one if it missed the slot.
 */
class InboxScanWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val prefs = Prefs(applicationContext)
        if (!prefs.inboxScan) return Result.success()
        return try {
            val scan = Api(applicationContext).scanInbox()
            if (scan.status == "done" && scan.id != prefs.lastInboxScan) {
                prefs.lastInboxScan = scan.id
                if (scan.found > 0) notify(scan.found, scan.pending)
            }
            Result.success()
        } catch (e: IOException) {
            // The next run tries again.
            Result.success()
        }
    }

    private fun notify(found: Int, pending: Int) {
        val context = applicationContext
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Tasks from email", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_TASKS)
                .putExtra(MainActivity.EXTRA_TASK, INBOX)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = if (found == 1) "1 new task from your email. Tap to add or dismiss it." else "$found new tasks from your email. Tap to choose which to add."
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Tasks from your inbox")
            .setContentText(text)
            .setNumber(pending)
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(TAG, 0, notification)
    }

    companion object {
        private const val TAG = "inbox-scan"
        private const val CHANNEL = "inbox-tasks"

        fun cancelNotification(context: Context) = NotificationManagerCompat.from(context).cancel(TAG, 0)

        /** Idempotent: called on every app start, keeps the existing schedule. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<InboxScanWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(TAG, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
