package dev.moonbone.pocketclaude.wear

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataEventBuffer
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.PutDataRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val TAG = "PocketWear"

/**
 * The phone app publishes its server URL and token as a Data Layer item
 * (dev.moonbone.pocketclaude.WearSync). Only an app with the same package and
 * signing key on a paired device can read it, so the token never has to be
 * typed on the watch or built into the APK.
 */
object PhoneLink {
    const val PATH_CONFIG = "/pocket/config"
    const val PATH_REQUEST = "/pocket/config/request"
    private const val PATH_AGENT_RUN = "/pocket/agent-run"

    private val configUri: Uri = Uri.Builder().scheme(PutDataRequest.WEAR_URI_SCHEME).path(PATH_CONFIG).build()

    fun save(context: Context, map: DataMap): Boolean {
        val token = map.getString("token").orEmpty()
        if (token.isEmpty()) return false
        Settings(context).saveFromPhone(map.getString("serverUrl").orEmpty(), token)
        Surfaces.refresh(context)
        return true
    }

    /** Reads whatever the phone last published. */
    suspend fun pull(context: Context): Boolean = withContext(Dispatchers.IO) {
        val items = Tasks.await(Wearable.getDataClient(context).getDataItems(configUri))
        try {
            items.any { save(context, DataMapItem.fromDataItem(it).dataMap) }
        } finally {
            items.release()
        }
    }

    /**
     * Asks the phone to publish again (for a token saved before the watch app
     * existed), then waits for it to arrive. False if no phone answered.
     */
    suspend fun fetch(context: Context): Boolean {
        if (runCatching { pull(context) }.getOrDefault(false)) return true
        val nodes = withContext(Dispatchers.IO) { Tasks.await(Wearable.getNodeClient(context).connectedNodes) }
        if (nodes.isEmpty()) return false
        withContext(Dispatchers.IO) {
            for (node in nodes) {
                runCatching { Tasks.await(Wearable.getMessageClient(context).sendMessage(node.id, PATH_REQUEST, null)) }
                    .onFailure { Log.w(TAG, "config request to ${node.displayName} failed", it) }
            }
        }
        repeat(10) {
            delay(1000)
            if (runCatching { pull(context) }.getOrDefault(false)) return true
        }
        return false
    }

    /**
     * The server passed a request to the agent, which answers in a run a minute or two later.
     * The phone is where that answer is notified, and it only syncs every 15 minutes unless it
     * knows a run to wait for, so tell it. No phone in reach: the answer comes with its next sync.
     */
    suspend fun agentRun(context: Context, runId: String) = withContext(Dispatchers.IO) {
        val nodes = runCatching { Tasks.await(Wearable.getNodeClient(context).connectedNodes) }.getOrDefault(emptyList())
        for (node in nodes) {
            runCatching { Tasks.await(Wearable.getMessageClient(context).sendMessage(node.id, PATH_AGENT_RUN, runId.toByteArray(Charsets.UTF_8))) }
                .onFailure { Log.w(TAG, "agent run to ${node.displayName} failed", it) }
        }
    }
}

class PhoneLinkService : WearableListenerService() {
    override fun onDataChanged(events: DataEventBuffer) {
        for (event in events) {
            if (event.type != DataEvent.TYPE_CHANGED) continue
            when (event.dataItem.uri.path) {
                PhoneLink.PATH_CONFIG -> PhoneLink.save(this, DataMapItem.fromDataItem(event.dataItem).dataMap)
                PhoneRecording.PATH_STATE -> PhoneRecording.save(this, DataMapItem.fromDataItem(event.dataItem).dataMap)
            }
        }
    }
}
