package dev.moonbone.pocketclaude.agent

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.Prefs
import dev.moonbone.pocketclaude.tasks.TaskReviewWorker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Every 15 minutes, asks the agent what's new since the last seq the phone saw, notifies what it
 * flagged, and sets the reminders' alarms. At night only reminders notify; the rest is held (the
 * stored seq stays) and comes with the first sync of the morning.
 */
class AgentSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val prefs = Prefs(context)
        if (!prefs.agentNotifications) {
            ReminderAlarms.sync(context, emptyList())
            return Result.success()
        }
        val state = try {
            withContext(Dispatchers.IO) { Api(context).agentBlocking(prefs.agentSeq.takeIf { it >= 0 }) }
        } catch (e: IOException) {
            // Offline, no day pass, or a server without the agent (404): the next run tries again.
            return Result.success()
        }
        ReminderAlarms.sync(context, state.reminders)

        // Read after the request: the screen may have moved it on meanwhile.
        val seen = prefs.agentSeq
        // First sync ever, or the server's data started over: nothing counts as new.
        if (seen < 0 || state.seq < seen) {
            prefs.agentSeq = state.seq
            return Result.success()
        }
        val fresh = state.feed.filter { it.seq > seen && it.notify }
        val now = System.currentTimeMillis()
        for (item in fresh.filter { it.kind == "reminder" }) {
            // A reminder that came due long ago (the phone was offline) is only in the feed.
            val late = (epochMillis(item.at) ?: now) < now - STALE_REMINDER_MS
            val id = item.reminderId ?: item.id
            if (AgentNotifier.claimReminder(context, id) && !late) AgentNotifier.reminder(context, id, item.text.orEmpty())
        }
        if (!TaskReviewWorker.awake()) return Result.success()
        if (!AgentNotifier.screenVisible) AgentNotifier.items(context, fresh.filter { it.kind != "reminder" })
        prefs.agentSeq = maxOf(prefs.agentSeq, state.seq)
        return Result.success()
    }

    companion object {
        private const val TAG = "agent-sync"
        private const val STALE_REMINDER_MS = 60 * 60_000L

        /** Idempotent: called on every app start, keeps the existing schedule. */
        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<AgentSyncWorker>(15, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .addTag(TAG)
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(TAG, ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }
}
