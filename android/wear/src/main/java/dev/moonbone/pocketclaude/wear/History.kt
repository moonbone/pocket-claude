package dev.moonbone.pocketclaude.wear

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

@Serializable
data class HistoryEntry(
    val time: Long,
    val text: String,
    val reply: String,
    val error: Boolean = false,
)

/** Requests made from the watch, newest first, as one small JSON file. */
class History(context: Context) {
    private val file = File(context.applicationContext.filesDir, "history.json")

    fun list(): List<HistoryEntry> = synchronized(lock) {
        runCatching { Api.json.decodeFromString(serializer, file.readText()) }.getOrDefault(emptyList())
    }

    fun get(time: Long): HistoryEntry? = list().firstOrNull { it.time == time }

    fun add(entry: HistoryEntry) {
        synchronized(lock) {
            file.writeText(Api.json.encodeToString(serializer, (listOf(entry) + list()).take(MAX)))
        }
        _version.value++
    }

    companion object {
        private const val MAX = 100
        private val lock = Any()
        private val serializer = ListSerializer(HistoryEntry.serializer())
        private val _version = MutableStateFlow(0)
        val version: StateFlow<Int> = _version
    }
}
