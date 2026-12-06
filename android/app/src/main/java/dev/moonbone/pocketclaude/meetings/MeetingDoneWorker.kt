package dev.moonbone.pocketclaude.meetings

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
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.ApiException
import dev.moonbone.pocketclaude.MainActivity
import dev.moonbone.pocketclaude.Meeting
import dev.moonbone.pocketclaude.R
import kotlinx.coroutines.delay
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Waits for the server to finish transcribing and summarizing an uploaded meeting, then notifies. */
class MeetingDoneWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.failure()
        val api = Api(applicationContext)
        // WorkManager stops a run after 10 minutes; poll for most of that, then come back later.
        val until = System.currentTimeMillis() + 8 * 60_000L
        try {
            while (System.currentTimeMillis() < until) {
                val meeting = api.meeting(id)
                if (meeting.status == "done" || meeting.status == "error") {
                    notify(meeting)
                    return Result.success()
                }
                delay(30_000)
            }
        } catch (e: ApiException) {
            if (e.code == 404) return Result.failure()
        } catch (e: IOException) {
        }
        return Result.retry()
    }

    private fun notify(m: Meeting) {
        val context = applicationContext
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Meeting results", NotificationManager.IMPORTANCE_DEFAULT))
        val title = m.title?.ifBlank { null } ?: "Meeting"
        val open = PendingIntent.getActivity(
            context,
            m.id.hashCode(),
            Intent(context, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_MEETING, m.id)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(open)
            .setAutoCancel(true)
        if (m.status == "error") {
            builder.setContentTitle("Meeting failed: $title").setContentText(m.error ?: "unknown error")
        } else {
            val items = m.actionItems
            val count = when (items.size) {
                0 -> "No action items"
                1 -> "1 action item"
                else -> "${items.size} action items"
            }
            val body = buildString {
                append(count)
                items.forEach { append("\n• ").append(it.text) }
                if (!m.summary.isNullOrBlank()) append("\n\n").append(m.summary)
            }
            builder.setContentTitle("Meeting ready: $title")
                .setContentText(count)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
        }
        NotificationManagerCompat.from(context).notify(TAG, m.id.hashCode(), builder.build())
    }

    companion object {
        private const val TAG = "meeting-done"
        private const val KEY_ID = "id"
        private const val CHANNEL = "meeting-results"

        fun enqueue(context: Context, id: String) {
            val request = OneTimeWorkRequestBuilder<MeetingDoneWorker>()
                .setInputData(workDataOf(KEY_ID to id))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("$TAG-$id", ExistingWorkPolicy.KEEP, request)
        }
    }
}
