package dev.moonbone.pocketclaude.keep

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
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
import dev.moonbone.pocketclaude.KeepList
import dev.moonbone.pocketclaude.R
import kotlinx.coroutines.delay
import java.io.IOException

/** Waits for the computer to finish adding an approved list to Keep, then notifies with the result. */
class KeepAddWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.failure()
        val api = Api(applicationContext)
        // WorkManager stops a run after 10 minutes; poll for most of that, then come back later.
        val until = System.currentTimeMillis() + 8 * 60_000L
        try {
            while (System.currentTimeMillis() < until) {
                val list = api.keepList(id)
                if (list.status != "adding") {
                    notify(list)
                    return Result.success()
                }
                delay(15_000)
            }
        } catch (e: ApiException) {
            if (e.code == 404) return Result.failure()
        } catch (e: IOException) {
        }
        return Result.retry()
    }

    private fun notify(list: KeepList) {
        val context = applicationContext
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        context.getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "Google Keep", NotificationManager.IMPORTANCE_DEFAULT))
        val result = list.result
        val (title, text) = if (list.status == "done" && result != null) {
            val added = if (result.added.isEmpty()) "Nothing new to add" else "Added: ${result.added.joinToString(", ")}"
            val skipped = if (result.skipped.isEmpty()) "" else "\nAlready there: ${result.skipped.joinToString(", ")}"
            "Added to “${list.note}”" to (added + skipped)
        } else {
            "Couldn't add to “${list.note}”" to (list.error ?: "unknown error")
        }
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        NotificationManagerCompat.from(context).notify(list.id, 0, notification)
    }

    companion object {
        private const val KEY_ID = "id"
        private const val CHANNEL = "keep"

        fun start(context: Context, id: String) {
            val request = OneTimeWorkRequestBuilder<KeepAddWorker>()
                .setInputData(workDataOf(KEY_ID to id))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("keep-$id", ExistingWorkPolicy.KEEP, request)
        }
    }
}
