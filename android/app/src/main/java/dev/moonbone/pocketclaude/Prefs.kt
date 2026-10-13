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

    /** Read replies aloud. Off for now: replies are shown as text only. */
    var speakReplies: Boolean
        get() = prefs.getBoolean("speakReplies", false)
        set(value) = prefs.edit { putBoolean("speakReplies", value) }
}

fun localeTag(lang: String) = if (lang == "en") "en-US" else "he-IL"
