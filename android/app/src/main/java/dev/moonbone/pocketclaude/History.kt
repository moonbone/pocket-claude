package dev.moonbone.pocketclaude

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import java.io.File

@Serializable
data class HistoryEntry(
    val time: Long,
    val text: String,
    val reply: String,
    val sessionUrl: String? = null,
    val error: Boolean = false,
)

/** Past commands, newest first, as one small JSON file. */
class History(context: Context) {
    private val file = File(context.applicationContext.filesDir, "history.json")

    fun list(): List<HistoryEntry> = synchronized(lock) {
        runCatching { Api.json.decodeFromString<List<HistoryEntry>>(file.readText()) }.getOrDefault(emptyList())
    }

    fun add(entry: HistoryEntry) {
        synchronized(lock) {
            file.writeText(Api.json.encodeToString((listOf(entry) + list()).take(MAX)))
        }
        _version.value++
    }

    companion object {
        private const val MAX = 500
        private val lock = Any()
        private val _version = MutableStateFlow(0)

        /** Bumped on every add, so an open History screen reloads. */
        val version: StateFlow<Int> = _version
    }
}
