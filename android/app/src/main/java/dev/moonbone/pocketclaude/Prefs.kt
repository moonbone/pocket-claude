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

fun localeTag(lang: String) = if (lang == "en") "en-US" else "he-IL"
