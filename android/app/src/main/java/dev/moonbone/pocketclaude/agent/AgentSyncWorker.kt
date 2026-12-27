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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Every 15 minutes, asks the agent what's new since the last seq the phone saw, notifies what it
 * flagged, and sets the reminders' alarms and geofences. At night only reminders notify; the rest is held (the
 * stored seq stays) and comes with the first sync of the morning.
 */
class AgentSyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        sync(applicationContext)
        return Result.success()
    }

    companion object {
        private const val TAG = "agent-sync"
        private const val STALE_REMINDER_MS = 60 * 60_000L
        private val lock = Mutex()

        /**
         * One sync, from the schedule or from [AgentRunWorker] after a voice request the agent
         * answers. The lock keeps two of them from both reading the same stored seq and notifying
         * the same items twice. Returns whether a purchase is going on, null when the server wasn't
         * asked or didn't answer; [watch] then starts [PurchaseWatchWorker] for it.
         */
        suspend fun sync(context: Context, watch: Boolean = true): Boolean? = lock.withLock {
            val prefs = Prefs(context)
            if (!prefs.agentNotifications) {
                ReminderAlarms.sync(context, emptyList())
                PlaceFences.sync(context, emptyList(), emptyList())
                return@withLock null
            }
            val state = try {
                withContext(Dispatchers.IO) { Api(context).agentBlocking(prefs.agentSeq.takeIf { it >= 0 }) }
            } catch (e: IOException) {
                // Offline, no day pass, or a server without the agent (404): the next run tries again.
                return@withLock null
            }
            if (watch && state.purchaseRunning) PurchaseWatchWorker.ensure(context)
            ReminderAlarms.sync(context, state.reminders)
            syncPlaces(context, state)

            // Read after the request: the screen may have moved it on meanwhile.
            val seen = prefs.agentSeq
            // First sync ever, or the server's data started over: nothing counts as new.
            if (seen < 0 || state.seq < seen) {
                prefs.agentSeq = state.seq
                return@withLock state.purchaseRunning
            }
            val fresh = state.feed.filter { it.seq > seen && it.notify }
            val now = System.currentTimeMillis()
            for (item in fresh.filter { it.kind == "reminder" }) {
                // A reminder that came due long ago (the phone was offline) is only in the feed.
                val late = (epochMillis(item.at) ?: now) < now - STALE_REMINDER_MS
                val id = item.reminderId ?: item.id
                if (AgentNotifier.claimReminder(context, id) && !late) AgentNotifier.reminder(context, id, item.text.orEmpty())
            }
            // An answer to what the owner just asked, or a question that can't wait (a code while
            // paying), is wanted now, night or not; the rest waits
            // for the morning. Claimed like a reminder, so the morning sync doesn't ring it again.
            val wantedNow = { item: FeedItem -> item.kind == "reply" || item.urgent }
            val answered = { item: FeedItem -> wantedNow(item) && AgentNotifier.reminderNotified(context, "reply-${item.seq}") }
            if (!TaskReviewWorker.awake()) {
                val answers = fresh.filter { wantedNow(it) && AgentNotifier.claimReminder(context, "reply-${it.seq}") }
                if (!AgentNotifier.screenVisible) AgentNotifier.items(context, answers)
                return@withLock state.purchaseRunning
            }
            if (!AgentNotifier.screenVisible) AgentNotifier.items(context, fresh.filter { it.kind != "reminder" && !answered(it) })
            prefs.agentSeq = maxOf(prefs.agentSeq, state.seq)
            state.purchaseRunning
        }

        /**
         * The phone's places are the real list: if the server's differs (a change made offline,
         * or a failed request) it gets the phone's again. Then the geofences follow the reminders.
         */
        private suspend fun syncPlaces(context: Context, state: AgentState) {
            val places = Places.load(context)
            val server = state.places
            // A phone with no places at all is a fresh install or cleared data, not the owner
            // deleting them (that is sent at once, by Places.update): it must not wipe the server's.
            if (server != null && places.isNotEmpty() && !Places.sameAsServer(places, server)) {
                try {
                    Api(context).putAgentPlaces(Places.refs(places))
                } catch (e: IOException) {
                    // Offline or refused: the next sync tries again.
                }
            }
            PlaceFences.sync(context, state.reminders, places)
            try {
                PlaceFences.reportEvents(context) { Api(context).placeEvents(it) }
            } catch (e: IOException) {
                // Sent with the next sync.
            }
        }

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
