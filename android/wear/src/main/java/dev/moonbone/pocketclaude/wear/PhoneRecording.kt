package dev.moonbone.pocketclaude.wear

import android.content.Context
import android.net.Uri
import androidx.core.content.edit
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Meetings are recorded by the phone app (its mic, its upload); the watch is
 * a remote control. It sends start/stop as Data Layer messages, and the phone
 * publishes the recording state back as a data item, which lands here.
 */
object PhoneRecording {
    const val PATH_STATE = "/pocket/meeting/state"
    private const val PATH_START = "/pocket/meeting/start"
    private const val PATH_STOP = "/pocket/meeting/stop"

    /** since: when the phone started recording, or null. error: why the last start failed. */
    data class State(val since: Long? = null, val error: String = "", val at: Long = 0)

    private val _state = MutableStateFlow<State?>(null)
    val state: StateFlow<State?> = _state

    private val stateUri: Uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(PATH_STATE).build()

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences("meeting", Context.MODE_PRIVATE)

    /** The last state the phone published, kept for the tile and complication. */
    fun current(context: Context): State = _state.value ?: prefs(context).let {
        State(it.getLong("since", 0).takeIf { s -> s > 0 }, it.getString("error", null).orEmpty(), it.getLong("at", 0))
    }.also { _state.value = it }

    fun save(context: Context, map: DataMap) {
        val state = State(map.getLong("since").takeIf { it > 0 }, map.getString("error").orEmpty(), map.getLong("at"))
        prefs(context).edit {
            putLong("since", state.since ?: 0)
            putString("error", state.error)
            putLong("at", state.at)
        }
        _state.value = state
        Surfaces.refresh(context)
    }

    /** Catches up with what the phone published while the app wasn't listening. */
    suspend fun pull(context: Context) = withContext(Dispatchers.IO) {
        val items = Tasks.await(Wearable.getDataClient(context).getDataItems(stateUri))
        try {
            items.firstOrNull()?.let { save(context, DataMapItem.fromDataItem(it).dataMap) }
        } finally {
            items.release()
        }
    }

    /**
     * Asks the phone to start or stop, then waits for its answer: the new state,
     * or an error. Null if no phone is reachable or it didn't answer in time.
     */
    suspend fun send(context: Context, start: Boolean): State? {
        val before = current(context).at
        val sent = withContext(Dispatchers.IO) {
            val nodes = runCatching { Tasks.await(Wearable.getNodeClient(context).connectedNodes) }.getOrDefault(emptyList())
            nodes.count { node ->
                runCatching { Tasks.await(Wearable.getMessageClient(context).sendMessage(node.id, if (start) PATH_START else PATH_STOP, null)) }.isSuccess
            }
        }
        if (sent == 0) return null
        // The phone answers a start once it hears real sound, or after 5 s of silence with an error.
        return withTimeoutOrNull(if (start) 15_000 else 8_000) {
            state.first { it != null && it.at > before }
        }
    }
}
