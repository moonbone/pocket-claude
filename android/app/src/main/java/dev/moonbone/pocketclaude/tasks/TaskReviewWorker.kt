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
import java.io.IOException
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * About once an hour, between 08:00 and 21:00, asks the server to have Claude go over the open
 * tasks. Claude refreshes its suggestion on each task, and when it has something worth saying
 * now, that becomes a notification.
 */
class TaskReviewWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // The widget is refreshed every hour, day and night; the review only by day.
        TasksWidget.refresh(applicationContext)
        if (!Prefs(applicationContext).taskSuggestions || !awake()) return Result.success()
        return try {
            val review = Api(applicationContext).reviewTasks()
            TasksWidget.refresh(applicationContext)
            // A review started at 20:59 can finish after 21:00.
            if (review.status == "done" && !review.message.isNullOrBlank() && awake()) notify(review.message)
            Result.success()
        } catch (e: IOException) {
            // The next hourly run tries again; a retry would only bunch them up.
            Result.success()
        }
    }

    private fun notify(message: String) {
        val context = applicationContext
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Task suggestions", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_TAB, MainActivity.TAB_TASKS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Your tasks")
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        // One notification, replaced each hour, rather than a pile of them.
        NotificationManagerCompat.from(context).notify(TAG, 0, notification)
    }

    companion object {
        private const val TAG = "task-review"
        private const val CHANNEL = "task-suggestions"

        fun awake(now: LocalTime = LocalTime.now()) = now.hour in 8..20

        /** Idempotent: called on every app start, keeps the existing schedule. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<TaskReviewWorker>(1, TimeUnit.HOURS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(TAG, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
