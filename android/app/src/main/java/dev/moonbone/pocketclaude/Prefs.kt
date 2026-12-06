package dev.moonbone.pocketclaude

import android.content.Context
import androidx.core.content.edit

class Prefs(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("serverUrl", null) ?: BuildConfig.DEFAULT_SERVER_URL
        set(value) = prefs.edit { putString("serverUrl", value.trim().trimEnd('/')) }

    var token: String
        get() = prefs.getString("token", null).orEmpty()
        set(value) = prefs.edit { putString("token", value.trim()) }

    /** The laptop on the home LAN. Day-long JWTs can only be minted there, never through CloudFront. */
    var homeUrl: String
        get() = prefs.getString("homeUrl", null) ?: DEFAULT_HOME_URL
        set(value) = prefs.edit { putString("homeUrl", value.trim().trimEnd('/')) }

    /** The current day-long JWT, sent instead of [token] while it's valid. */
    var jwt: String
        get() = prefs.getString("jwt", null).orEmpty()
        set(value) = prefs.edit { putString("jwt", value) }

    /** When [jwt] expires, in epoch seconds. */
    var jwtExpires: Long
        get() = prefs.getLong("jwtExpires", 0)
        set(value) = prefs.edit { putLong("jwtExpires", value) }

    /** When [jwt] was minted, in epoch seconds (phone clock). */
    var jwtMinted: Long
        get() = prefs.getLong("jwtMinted", 0)
        set(value) = prefs.edit { putLong("jwtMinted", value) }

    /** The last try at minting a JWT, in epoch milliseconds, so off the home network it isn't retried on every request. */
    var jwtLastTry: Long
        get() = prefs.getLong("jwtLastTry", 0)
        set(value) = prefs.edit { putLong("jwtLastTry", value) }

    /** "he" or "en": the recognizer language, the TTS voice, and what the server is told. */
    var lang: String
        get() = prefs.getString("lang", null) ?: "he"
        set(value) = prefs.edit { putString("lang", value) }

    /**
     * Hourly task suggestions from Claude, 08:00–21:00. Off by default in the beta: the stable
     * app on the same phone already asks for them, on the same tasks.
     */
    var taskSuggestions: Boolean
        get() = prefs.getBoolean("taskSuggestions", BuildConfig.BACKGROUND_DEFAULT)
        set(value) = prefs.edit { putBoolean("taskSuggestions", value) }

    /** Tasks proposed from the Gmail inbox, with a notification at 08:00 and 18:00. Off by default in the beta, as above. */
    var inboxScan: Boolean
        get() = prefs.getBoolean("inboxScan", BuildConfig.BACKGROUND_DEFAULT)
        set(value) = prefs.edit { putBoolean("inboxScan", value) }

    /** The last inbox scan the phone saw, so each one notifies once. */
    var lastInboxScan: String
        get() = prefs.getString("lastInboxScan", null).orEmpty()
        set(value) = prefs.edit { putString("lastInboxScan", value) }

    /** Notifications from the agent: approvals waiting, reminders, notes it flagged. */
    var agentNotifications: Boolean
        get() = prefs.getBoolean("agentNotifications", true)
        set(value) = prefs.edit { putBoolean("agentNotifications", value) }

    /** The highest agent feed seq already seen (notified or shown on screen); -1 before the first sync. */
    var agentSeq: Long
        get() = prefs.getLong("agentSeq", -1)
        set(value) = prefs.edit { putLong("agentSeq", value) }

    /** Reminder ids already notified, as "id@epochMillis", so the alarm and the feed item don't both ring. */
    var agentNotifiedReminders: Set<String>
        get() = prefs.getStringSet("agentNotifiedReminders", null).orEmpty()
        set(value) = prefs.edit { putStringSet("agentNotifiedReminders", value) }

    /** Reminder ids with an alarm set, so the alarms of deleted reminders can be cancelled. */
    var agentAlarms: Set<String>
        get() = prefs.getStringSet("agentAlarms", null).orEmpty()
        set(value) = prefs.edit { putStringSet("agentAlarms", value) }

    /** The owner's places as JSON ([dev.moonbone.pocketclaude.agent.Places]); their coordinates never leave the phone. */
    var places: String
        get() = prefs.getString("places", null).orEmpty()
        set(value) = prefs.edit { putString("places", value) }

    /** The scheduled place reminders at the last sync, as JSON, so a crossing can ring one offline and after a reboot. */
    var placeReminders: String
        get() = prefs.getString("placeReminders", null).orEmpty()
        set(value) = prefs.edit { putString("placeReminders", value) }

    /** Geofences registered with Play services, as "id|signature", so only what changed is added or removed. */
    var placeFences: Set<String>
        get() = prefs.getStringSet("placeFences", null).orEmpty()
        set(value) = prefs.edit { putStringSet("placeFences", value) }

    /** The last geofence events, one line each, newest last: what happened when a place reminder didn't ring. */
    var placeEvents: String
        get() = prefs.getString("placeEvents", null).orEmpty()
        set(value) = prefs.edit { putString("placeEvents", value) }

    /** The day (yyyy-MM-dd) every geofence was last added again from scratch. */
    var placeFencesRenewed: String
        get() = prefs.getString("placeFencesRenewed", null).orEmpty()
        set(value) = prefs.edit { putString("placeFencesRenewed", value) }

    /** How many of [placeEvents]' lines the server has been sent (they're logged there too). */
    var placeEventsSent: Int
        get() = prefs.getInt("placeEventsSent", 0)
        set(value) = prefs.edit { putInt("placeEventsSent", value) }

    /** Why the last geofence registration failed (location off, no permission); empty when it worked. */
    var placeFenceError: String
        get() = prefs.getString("placeFenceError", null).orEmpty()
        set(value) = prefs.edit { putString("placeFenceError", value) }

    /** Read replies aloud. Off for now: replies are shown as text only. */
    var speakReplies: Boolean
        get() = prefs.getBoolean("speakReplies", false)
        set(value) = prefs.edit { putBoolean("speakReplies", value) }
}

val DEFAULT_HOME_URL: String = BuildConfig.DEFAULT_HOME_URL

fun localeTag(lang: String) = if (lang == "en") "en-US" else "he-IL"
