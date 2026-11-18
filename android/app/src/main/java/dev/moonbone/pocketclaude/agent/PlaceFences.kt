package dev.moonbone.pocketclaude.agent

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.ApiException
import dev.moonbone.pocketclaude.Prefs
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Android geofences for the place reminders ("r:<reminder id>", the reminder's place and radius,
 * ENTER for arrive and EXIT for leave) and for the places that want an update when the owner
 * leaves ("d:<place id>", 300 m, EXIT). The phone rings a place reminder itself the moment the
 * fence is crossed, then tells the server.
 *
 * Only fences that are new or changed are added: adding one again resets what Play services knows
 * of it, and with no initial trigger a crossing in the minutes before its first fix would be lost.
 * Geofences are gone after a reboot, and when location is switched off; [restore] and the error
 * event put them back.
 */
object PlaceFences {
    private const val TAG = "PlaceFences"
    /** Android allows 100 per app. */
    private const val LIMIT = 100
    private const val DEPARTURE_RADIUS = 300f
    private const val REMINDER = "r:"
    private const val DEPARTURE = "d:"

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private class Fence(val id: String, val lat: Double, val lng: Double, val radius: Float, val transition: Int) {
        // "2": leaving fences are registered for entering too (see apply); bumping it re-adds the old ones.
        val signature get() = "$lat,$lng,$radius,$transition,2"
        val leaving get() = transition == Geofence.GEOFENCE_TRANSITION_EXIT
    }

    private const val MAX_EVENTS = 60

    /** One line in the phone's record of geofence events ([Prefs.placeEvents]). Ids and times only, never where. */
    fun note(context: Context, line: String) {
        Log.i(TAG, line)
        synchronized(this) {
            val prefs = Prefs(context)
            val stamp = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            val lines = prefs.placeEvents.lines().filter { it.isNotBlank() } + "$stamp $line"
            val dropped = (lines.size - MAX_EVENTS).coerceAtLeast(0)
            prefs.placeEvents = lines.drop(dropped).joinToString("\n")
            prefs.placeEventsSent = (prefs.placeEventsSent - dropped).coerceAtLeast(0)
        }
    }

    fun events(context: Context): List<String> = Prefs(context).placeEvents.lines().filter { it.isNotBlank() }

    /** The lines the server hasn't had yet, and marks them sent once [send] succeeds. */
    suspend fun reportEvents(context: Context, send: suspend (List<String>) -> Unit) {
        val prefs = Prefs(context)
        val all = events(context)
        val fresh = all.drop(prefs.placeEventsSent.coerceAtMost(all.size))
        if (fresh.isEmpty()) return
        send(fresh)
        synchronized(this) { prefs.placeEventsSent = (prefs.placeEventsSent + fresh.size).coerceAtMost(events(context).size) }
    }

    /**
     * Sets the fences for [reminders] (the server's scheduled ones; time reminders are ignored)
     * and [places] (the phone's), and caches the place reminders for [refresh] and the receiver.
     */
    fun sync(context: Context, reminders: List<AgentReminder>, places: List<Place>) {
        val prefs = Prefs(context)
        val byId = places.associateBy { it.id }
        val pending = if (!prefs.agentNotifications) emptyList() else reminders.filter {
            it.state == "scheduled" && it.place != null && it.id.isNotEmpty() && !AgentNotifier.reminderNotified(context, it.id)
        }
        prefs.placeReminders = json.encodeToString(pending)

        val departures = if (!prefs.agentNotifications) emptyList() else places.filter { it.updates }.map {
            Fence(DEPARTURE + it.id, it.lat, it.lng, DEPARTURE_RADIUS, Geofence.GEOFENCE_TRANSITION_EXIT)
        }
        val reminderFences = pending.mapNotNull { r ->
            val target = r.place ?: return@mapNotNull null
            // A place the owner deleted or never added on this phone: the list says so.
            val place = byId[target.id] ?: return@mapNotNull null
            val transition = if (target.leave) Geofence.GEOFENCE_TRANSITION_EXIT else Geofence.GEOFENCE_TRANSITION_ENTER
            Fence(REMINDER + r.id, place.lat, place.lng, target.meters.toFloat(), transition)
        }
        // Play services can drop fences without telling the app. Once a day, at the first sync
        // after 03:00, every fence is added again, when the owner is most likely home and still.
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
        val hour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
        if (hour >= 3 && prefs.placeFencesRenewed != today) {
            prefs.placeFencesRenewed = today
            forget(context)
        }
        apply(context, (departures + reminderFences).take(LIMIT))
    }

    /** Sets the fences again from the reminders cached at the last sync: after a place changes, and offline. */
    fun refresh(context: Context) = sync(context, cachedReminders(context), Places.load(context))

    /** After a reboot or an app update Play services has none of them: register all again. */
    fun restore(context: Context) {
        forget(context)
        refresh(context)
    }

    /** Play services dropped every fence (location was switched off): the next sync adds them all again. */
    fun forget(context: Context) {
        note(context, "forgot all fences")
        synchronized(this) { Prefs(context).placeFences = emptySet() }
    }

    fun cachedReminders(context: Context): List<AgentReminder> =
        runCatching { json.decodeFromString<List<AgentReminder>>(Prefs(context).placeReminders) }.getOrDefault(emptyList())

    @SuppressLint("MissingPermission")
    private fun apply(context: Context, wanted: List<Fence>) {
        val prefs = Prefs(context)
        val client = LocationServices.getGeofencingClient(context)
        val registered = synchronized(this) { prefs.placeFences.associate { it.substringBefore('|') to it.substringAfter('|') } }
        val wantedIds = wanted.map { it.id }.toSet()

        val gone = registered.keys - wantedIds
        if (gone.isNotEmpty()) {
            note(context, "removed ${gone.joinToString(" ")}")
            // Recorded as gone right away: a fence that outlives this (the call failed) is ignored by the receiver.
            client.removeGeofences(gone.toList())
            synchronized(this) { prefs.placeFences = prefs.placeFences.filter { it.substringBefore('|') !in gone }.toSet() }
        }

        val added = wanted.filter { registered[it.id] != it.signature }
        if (added.isEmpty()) {
            if (wanted.isEmpty() || Places.hasFine(context)) prefs.placeFenceError = ""
            return
        }
        if (!Places.hasFine(context)) {
            prefs.placeFenceError = "No location permission."
            return
        }
        // A fence for leaving is registered for entering too, with entering as its initial trigger:
        // Play services then knows the owner is inside (an event the receiver only records), and
        // leaving is a real transition. Registered for leaving alone, with no initial trigger,
        // the fence stayed in an unknown state all day and leaving work never rang.
        // A fence for arriving has no initial trigger: one made while already there waits for
        // the next time the owner arrives.
        val (leaving, arriving) = added.partition { it.leaving }
        register(context, client, leaving, GeofencingRequest.INITIAL_TRIGGER_ENTER, Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
        register(context, client, arriving, 0, Geofence.GEOFENCE_TRANSITION_ENTER)
    }

    @SuppressLint("MissingPermission")
    private fun register(context: Context, client: com.google.android.gms.location.GeofencingClient, fences: List<Fence>, initial: Int, transitions: Int) {
        if (fences.isEmpty()) return
        val prefs = Prefs(context)
        val request = GeofencingRequest.Builder()
            .setInitialTrigger(initial)
            .addGeofences(fences.map {
                Geofence.Builder()
                    .setRequestId(it.id)
                    .setCircularRegion(it.lat, it.lng, it.radius)
                    .setExpirationDuration(Geofence.NEVER_EXPIRE)
                    .setTransitionTypes(transitions)
                    .build()
            })
            .build()
        val names = fences.joinToString(" ") { "${it.id}(${it.radius.toInt()}m)" }
        try {
            client.addGeofences(request, pendingIntent(context))
                .addOnSuccessListener {
                    synchronized(this) {
                        val ids = fences.map { it.id }.toSet()
                        prefs.placeFences = prefs.placeFences.filter { it.substringBefore('|') !in ids }.toSet() +
                            fences.map { "${it.id}|${it.signature}" }
                    }
                    prefs.placeFenceError = ""
                    note(context, "added $names")
                }
                .addOnFailureListener { e ->
                    Log.w(TAG, "addGeofences failed", e)
                    prefs.placeFenceError = describe(e)
                    note(context, "adding $names failed: ${describe(e)}")
                }
        } catch (e: SecurityException) {
            prefs.placeFenceError = "No location permission."
            note(context, "adding $names failed: no location permission")
        }
    }

    private fun describe(e: Exception): String {
        val code = (e as? com.google.android.gms.common.api.ApiException)?.statusCode
        return when (code) {
            GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE -> "Location is off, or Google location accuracy is off."
            GeofenceStatusCodes.GEOFENCE_TOO_MANY_GEOFENCES -> "Too many places and place reminders."
            GeofenceStatusCodes.GEOFENCE_INSUFFICIENT_LOCATION_PERMISSION -> "Location isn't allowed all the time."
            else -> e.message ?: e.toString()
        }
    }

    /** One PendingIntent for all fences; Play services fills in which fence, so it must be mutable. */
    private fun pendingIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, PlaceFenceReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0),
    )

    internal fun onEvent(context: Context, intent: Intent) {
        val event = GeofencingEvent.fromIntent(intent) ?: return
        if (event.hasError()) {
            note(context, "error ${event.errorCode}")
            if (event.errorCode == GeofenceStatusCodes.GEOFENCE_NOT_AVAILABLE) forget(context)
            return
        }
        val entered = event.geofenceTransition == Geofence.GEOFENCE_TRANSITION_ENTER
        val cached = cachedReminders(context)
        for (fence in event.triggeringGeofences.orEmpty()) {
            val id = fence.requestId
            val leaveFence = id.startsWith(DEPARTURE) ||
                (id.startsWith(REMINDER) && cached.firstOrNull { it.id == id.removePrefix(REMINDER) }?.place?.leave == true)
            note(context, "${if (entered) "entered" else "left"} $id")
            // Entering a fence that is there for leaving only tells Play services the owner is inside.
            if (entered && leaveFence) continue
            when {
                id.startsWith(REMINDER) -> arrived(context, id.removePrefix(REMINDER))
                id.startsWith(DEPARTURE) -> departed(context, id.removePrefix(DEPARTURE))
            }
        }
    }

    private fun arrived(context: Context, reminderId: String) {
        val cached = cachedReminders(context)
        val reminder = cached.firstOrNull { it.id == reminderId }
        // Rings once: the fence goes, and the next sync won't add it back (it's claimed).
        LocationServices.getGeofencingClient(context).removeGeofences(listOf(REMINDER + reminderId))
        synchronized(this) {
            val prefs = Prefs(context)
            prefs.placeFences = prefs.placeFences.filter { it.substringBefore('|') != REMINDER + reminderId }.toSet()
        }
        // A fence left from a reminder that was dismissed meanwhile.
        if (reminder == null) return
        Prefs(context).placeReminders = json.encodeToString(cached - reminder)
        if (Prefs(context).agentNotifications && AgentNotifier.claimReminder(context, reminderId)) {
            AgentNotifier.reminder(context, reminderId, reminder.text)
        }
        ReminderFiredWorker.enqueue(context, reminderId)
    }

    private fun departed(context: Context, placeId: String) {
        if (Places.load(context).none { it.id == placeId && it.updates }) return
        DepartureWorker.enqueue(context, placeId)
    }
}

/** Play services' geofence transitions. */
class PlaceFenceReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = PlaceFences.onEvent(context, intent)
}

/**
 * Geofences don't survive a reboot or an app update: register them again, a minute later. Play
 * services clears an updated app's fences on its own schedule, and fences added at once were
 * wiped right after (seen on the phone: "added", then none left).
 */
class PlaceBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED) {
            PlaceFences.note(context, if (intent.action == Intent.ACTION_BOOT_COMPLETED) "boot" else "app updated")
            PlaceRestoreWorker.enqueue(context)
        }
    }
}

class PlaceRestoreWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        PlaceFences.restore(applicationContext)
        return Result.success()
    }

    companion object {
        fun enqueue(context: Context) {
            val request = OneTimeWorkRequestBuilder<PlaceRestoreWorker>().setInitialDelay(1, TimeUnit.MINUTES).build()
            WorkManager.getInstance(context).enqueueUniqueWork("place-restore", ExistingWorkPolicy.REPLACE, request)
        }
    }
}

/** Tells the server a place reminder rang, until it hears it. */
class ReminderFiredWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val id = inputData.getString(KEY_ID) ?: return Result.success()
        return try {
            Api(applicationContext).reminderFired(id)
            Result.success()
        } catch (e: ApiException) {
            // Unknown, or no longer scheduled (dismissed, or fired already): nothing left to tell.
            if (e.code == 404 || e.code == 409) Result.success() else Result.retry()
        } catch (e: IOException) {
            Result.retry()
        }
    }

    companion object {
        private const val KEY_ID = "id"

        fun enqueue(context: Context, reminderId: String) {
            val request = OneTimeWorkRequestBuilder<ReminderFiredWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .setInputData(workDataOf(KEY_ID to reminderId))
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork("reminder-fired-$reminderId", ExistingWorkPolicy.KEEP, request)
        }
    }
}

/**
 * The owner left a place that wants an update: asks the server for one, and follows the run that
 * writes it so it's notified as soon as it's there. Given up after half an hour: an "on the way"
 * update that comes later is no use.
 */
class DepartureWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val placeId = inputData.getString(KEY_PLACE) ?: return Result.success()
        if (System.currentTimeMillis() - inputData.getLong(KEY_LEFT, 0) > STALE_MS) return Result.success()
        return try {
            Api(applicationContext).departure(placeId)?.let { AgentRunWorker.enqueue(applicationContext, it.id) }
            Result.success()
        } catch (e: ApiException) {
            // 404 unknown place, 409 no updates for it: the server's list heals at the next sync.
            if (e.code == 404 || e.code == 409) Result.success() else Result.retry()
        } catch (e: IOException) {
            Result.retry()
        }
    }

    companion object {
        private const val KEY_PLACE = "place"
        private const val KEY_LEFT = "left"
        private const val STALE_MS = 30 * 60_000L

        fun enqueue(context: Context, placeId: String) {
            val builder = OneTimeWorkRequestBuilder<DepartureWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(KEY_PLACE to placeId, KEY_LEFT to System.currentTimeMillis()))
            // Before Android 12 an expedited CoroutineWorker would need a foreground notification of its own.
            if (Build.VERSION.SDK_INT >= 31) builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            WorkManager.getInstance(context).enqueueUniqueWork("departure-$placeId", ExistingWorkPolicy.KEEP, builder.build())
        }
    }
}
