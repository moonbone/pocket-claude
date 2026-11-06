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

    /** Hourly task suggestions from Claude, 08:00–21:00. */
    var taskSuggestions: Boolean
        get() = prefs.getBoolean("taskSuggestions", true)
        set(value) = prefs.edit { putBoolean("taskSuggestions", value) }

    /** Tasks proposed from the Gmail inbox, with a notification at 08:00 and 18:00. */
    var inboxScan: Boolean
        get() = prefs.getBoolean("inboxScan", true)
        set(value) = prefs.edit { putBoolean("inboxScan", value) }

    /** The last inbox scan the phone saw, so each one notifies once. */
    var lastInboxScan: String
        get() = prefs.getString("lastInboxScan", null).orEmpty()
        set(value) = prefs.edit { putString("lastInboxScan", value) }

    /** Read replies aloud. Off for now: replies are shown as text only. */
    var speakReplies: Boolean
        get() = prefs.getBoolean("speakReplies", false)
        set(value) = prefs.edit { putBoolean("speakReplies", value) }
}

const val DEFAULT_HOME_URL = "http://192.168.1.x:8788"

fun localeTag(lang: String) = if (lang == "en") "en-US" else "he-IL"
