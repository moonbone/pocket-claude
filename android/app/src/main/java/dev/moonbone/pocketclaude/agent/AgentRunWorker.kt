package dev.moonbone.pocketclaude.agent

import android.content.Context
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
import kotlinx.coroutines.delay
import java.io.IOException

/**
 * A voice request the server passed to the agent is answered by an agent run a minute or two
 * later. The 15-minute [AgentSyncWorker] would bring that answer late, so this waits for the one
 * run to finish and then syncs right away, through the same [AgentSyncWorker.sync] and so the
 * same record of what was already notified.
 */
class AgentRunWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_RUN) ?: return Result.success()
        val api = Api(applicationContext)
        // WorkManager stops a worker at 10 minutes; a run still going by then is left to the schedule.
        val deadline = System.currentTimeMillis() + 9 * 60_000
        while (System.currentTimeMillis() < deadline) {
            val status = try {
                api.agentRun(id).status
            } catch (e: ApiException) {
                // The server doesn't know the run (restarted, or never had it): sync once and stop.
                break
            } catch (e: IOException) {
                // Mobile data drops; try again on the next round.
                "running"
            }
            if (status != "running") break
            delay(10_000)
        }
        AgentSyncWorker.sync(applicationContext)
        return Result.success()
    }

    companion object {
        private const val KEY_RUN = "run"

        /** Unique per run, so the phone and the watch asking about the same run start one wait. */
        fun enqueue(context: Context, runId: String) {
            val request = OneTimeWorkRequestBuilder<AgentRunWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setInputData(workDataOf(KEY_RUN to runId))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("agent-run-$runId", ExistingWorkPolicy.KEEP, request)
        }
    }
}
