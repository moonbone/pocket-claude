package dev.moonbone.pocketclaude.meetings

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.ApiException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.concurrent.TimeUnit

/** Uploads a finished recording, retrying until the server has it; the local file goes only then. */
class UploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val file = File(inputData.getString(KEY_PATH) ?: return Result.failure())
        if (!file.exists()) return Result.failure()
        return try {
            val meeting = withContext(Dispatchers.IO) {
                Api(applicationContext).uploadMeeting(
                    file,
                    inputData.getString(KEY_TITLE).orEmpty(),
                    inputData.getString(KEY_LANG) ?: "he",
                    Instant.ofEpochMilli(inputData.getLong(KEY_RECORDED, System.currentTimeMillis())).toString(),
                )
            }
            file.delete()
            MeetingDoneWorker.enqueue(applicationContext, meeting.id)
            Result.success()
        } catch (e: ApiException) {
            // 4xx other than auth means the server will never take this file; keep it on disk anyway.
            if (e.code in 400..499 && e.code != 401 && e.code != 408 && e.code != 429) Result.failure() else Result.retry()
        } catch (e: IOException) {
            Result.retry()
        }
    }

    companion object {
        const val TAG = "meeting-upload"
        private const val KEY_PATH = "path"
        private const val KEY_TITLE = "title"
        private const val KEY_LANG = "lang"
        private const val KEY_RECORDED = "recorded"

        fun enqueue(context: Context, file: File, title: String, lang: String, recorded: Long) {
            val request = OneTimeWorkRequestBuilder<UploadWorker>()
                .setInputData(workDataOf(KEY_PATH to file.absolutePath, KEY_TITLE to title, KEY_LANG to lang, KEY_RECORDED to recorded))
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}
