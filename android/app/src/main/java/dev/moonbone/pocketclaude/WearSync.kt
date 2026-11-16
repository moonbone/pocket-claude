package dev.moonbone.pocketclaude

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import dev.moonbone.pocketclaude.agent.AgentRunWorker
import dev.moonbone.pocketclaude.meetings.MeetingRecorderService

/**
 * Hands the server URL and token to the watch app over the Wearable Data
 * Layer, which only delivers to the same package signed with the same key on
 * a paired watch. That keeps the token out of both APKs and off the watch's
 * tiny keyboard.
 */
object WearSync {
    private const val PATH_CONFIG = "/pocket/config"
    const val PATH_REQUEST = "/pocket/config/request"

    // Meeting recording, driven from the watch but recorded here.
    const val PATH_MEETING_START = "/pocket/meeting/start"
    const val PATH_MEETING_STOP = "/pocket/meeting/stop"
    private const val PATH_MEETING_STATE = "/pocket/meeting/state"

    // The watch asked something the agent will answer; the payload is the agent run's id.
    const val PATH_AGENT_RUN = "/pocket/agent-run"

    /** Tells the watch whether a meeting is being recorded (since, or 0) and why a start failed. */
    fun pushMeeting(context: Context, since: Long?, error: String? = null) {
        val request = PutDataMapRequest.create(PATH_MEETING_STATE).apply {
            dataMap.putLong("since", since ?: 0)
            dataMap.putString("error", error.orEmpty())
            // Always a change, so the watch hears about a repeated failure too.
            dataMap.putLong("at", System.currentTimeMillis())
        }.asPutDataRequest().setUrgent()
        Wearable.getDataClient(context).putDataItem(request)
            .addOnFailureListener { Log.i("PocketWear", "no watch to sync to: ${it.message}") }
    }

    fun push(context: Context) {
        val prefs = Prefs(context)
        if (prefs.token.isEmpty()) return
        val request = PutDataMapRequest.create(PATH_CONFIG).apply {
            dataMap.putString("serverUrl", prefs.serverUrl)
            dataMap.putString("token", prefs.token)
        }.asPutDataRequest().setUrgent()
        // Fails harmlessly on a phone with no watch (or no Wear OS app).
        Wearable.getDataClient(context).putDataItem(request)
            .addOnFailureListener { Log.i("PocketWear", "no watch to sync to: ${it.message}") }
    }
}

/**
 * Requests from the watch: the token (when it has none yet, e.g. it was saved
 * before the watch app was installed), starting or stopping a meeting
 * recording on the phone, and an agent run to wait for. The watch talks to the
 * server directly, so only it knows the run; the phone is where the answer is
 * notified.
 */
class WearSyncService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            WearSync.PATH_REQUEST -> WearSync.push(this)
            WearSync.PATH_MEETING_START -> try {
                MeetingRecorderService.start(this, "")
            } catch (e: Exception) {
                // Android can refuse a microphone service started from the background.
                Log.w("PocketWear", "meeting start refused", e)
                WearSync.pushMeeting(this, null, "The phone refused to start recording. Open Pocket Claude on the phone and try again.")
            }
            WearSync.PATH_MEETING_STOP -> {
                if (MeetingRecorderService.recordingSince.value == null) WearSync.pushMeeting(this, null)
                else MeetingRecorderService.stop(this)
            }
            WearSync.PATH_AGENT_RUN -> {
                val id = String(event.data, Charsets.UTF_8)
                if (id.isNotBlank()) AgentRunWorker.enqueue(this, id)
            }
        }
    }
}
