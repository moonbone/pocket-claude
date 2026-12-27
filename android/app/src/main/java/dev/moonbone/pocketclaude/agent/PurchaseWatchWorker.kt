package dev.moonbone.pocketclaude.agent

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.delay

/**
 * While the server is buying something in the browser, asks it what's new every few seconds. The
 * card company may send a code in the middle of paying, and the page waits for it only a few
 * minutes: the 15-minute [AgentSyncWorker] would bring that card too late.
 */
class PurchaseWatchWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        // WorkManager stops a worker at 10 minutes; a purchase still going by then gets another one.
        val deadline = System.currentTimeMillis() + 9 * 60_000
        var misses = 0
        while (System.currentTimeMillis() < deadline) {
            // null: offline, or notifications are off. Mobile data drops, so not at the first one.
            when (AgentSyncWorker.sync(applicationContext, watch = false)) {
                true -> misses = 0
                false -> return Result.success()
                null -> if (++misses >= 12) return Result.success()
            }
            delay(5_000)
        }
        start(applicationContext, ExistingWorkPolicy.APPEND_OR_REPLACE)
        return Result.success()
    }

    companion object {
        private const val NAME = "purchase-watch"

        /** Called whenever the server says a purchase is going on; one watch at a time. */
        fun ensure(context: Context) = start(context, ExistingWorkPolicy.KEEP)

        private fun start(context: Context, policy: ExistingWorkPolicy) {
            val request = OneTimeWorkRequestBuilder<PurchaseWatchWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(NAME, policy, request)
        }
    }
}
