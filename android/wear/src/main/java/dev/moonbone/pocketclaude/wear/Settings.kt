package dev.moonbone.pocketclaude.wear

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The watch's own settings. The URL and token only ever come from the phone (see PhoneLink). */
class Settings(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)

    val serverUrl: String get() = prefs.getString("serverUrl", null) ?: DEFAULT_SERVER_URL
    val token: String get() = prefs.getString("token", null).orEmpty()
    val configured: Boolean get() = token.isNotEmpty()

    /** When the phone last handed over its settings, or 0. */
    val syncedAt: Long get() = prefs.getLong("syncedAt", 0)

    fun saveFromPhone(serverUrl: String, token: String) {
        prefs.edit {
            putString("serverUrl", serverUrl.trim().trimEnd('/').ifEmpty { DEFAULT_SERVER_URL })
            putString("token", token.trim())
            putLong("syncedAt", System.currentTimeMillis())
        }
        _version.value++
    }

    /** Spoken requests: "he" or "en". */
    var lang: String
        get() = prefs.getString("lang", null) ?: "he"
        set(value) {
            prefs.edit { putString("lang", value) }
            _version.value++
        }

    /** Requests pinned from History, shown with the built-in quick prompts. */
    var pinned: List<String>
        get() = prefs.getString("pinned", null)?.split('\n')?.filter { it.isNotBlank() }.orEmpty()
        set(value) {
            prefs.edit { putString("pinned", value.distinct().joinToString("\n")) }
            _version.value++
        }

    companion object {
        const val DEFAULT_SERVER_URL = "https://xxxxxxxx.cloudfront.net"
        private val _version = MutableStateFlow(0)

        /** Bumped on every change, so open screens pick up a token that just arrived. */
        val version: StateFlow<Int> = _version
    }
}

/** Typed text is Hebrew if it has any Hebrew letters; the server words its reply to match. */
fun langOf(text: String, fallback: String): String = when {
    text.any { it in '֐'..'׿' } -> "he"
    text.any { it.isLetter() } -> "en"
    else -> fallback
}
