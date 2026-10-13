package dev.moonbone.pocketclaude

import android.content.Context
import android.util.Log
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService

/**
 * Hands the server URL and token to the watch app over the Wearable Data
 * Layer, which only delivers to the same package signed with the same key on
 * a paired watch. That keeps the token out of both APKs and off the watch's
 * tiny keyboard.
 */
object WearSync {
    private const val PATH_CONFIG = "/pocket/config"
    const val PATH_REQUEST = "/pocket/config/request"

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

/** The watch asks when it has no token yet, e.g. the token was saved before the watch app was installed. */
class WearSyncService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WearSync.PATH_REQUEST) WearSync.push(this)
    }
}
