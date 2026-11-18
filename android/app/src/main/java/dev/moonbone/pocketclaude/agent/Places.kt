package dev.moonbone.pocketclaude.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Task
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A named place with where it is. Only [id], [name] and [updates] are ever sent to the server. */
@Serializable
data class Place(
    val id: String,
    val name: String,
    val lat: Double,
    val lng: Double,
    /** "Update me when I leave": leaving it asks the agent for an "on the way" update. */
    val updates: Boolean = false,
)

/** A place found for an address: [label] is the address as the geocoder wrote it. */
data class FoundPlace(val label: String, val lat: Double, val lng: Double)

/** The owner's places, kept on the phone only (in [Prefs.places]). */
object Places {
    /** The server's limits on the list. */
    const val MAX = 20
    const val MAX_NAME = 40

    private val json = Json { ignoreUnknownKeys = true }

    fun load(context: Context): List<Place> =
        runCatching { json.decodeFromString<List<Place>>(Prefs(context).places) }.getOrDefault(emptyList())

    fun save(context: Context, places: List<Place>) {
        Prefs(context).places = json.encodeToString(places)
    }

    fun newId(): String {
        val chars = ('a'..'z') + ('0'..'9')
        return "p_" + (1..12).map { chars.random() }.joinToString("")
    }

    fun refs(places: List<Place>) = places.map { PlaceRef(it.id, it.name, it.updates) }

    /** Whether the server's list matches the phone's; [PlaceRef.updates] only counts when the server sent it. */
    fun sameAsServer(local: List<Place>, server: List<PlaceRef>): Boolean =
        local.size == server.size && local.zip(server).all { (l, s) ->
            l.id == s.id && l.name == s.name && (s.updates == null || s.updates == l.updates)
        }

    /**
     * Stores [places], tells the server (ids and names only) and sets the geofences again from
     * the reminders cached at the last sync. If the server can't be reached the change stays on
     * the phone and the next sync sends it; the exception is passed on so the screen can say so.
     */
    suspend fun update(context: Context, places: List<Place>) {
        save(context, places)
        PlaceFences.refresh(context)
        Api(context).putAgentPlaces(refs(places))
    }

    fun hasFine(context: Context) = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)

    fun hasBackground(context: Context) = granted(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION)

    private fun granted(context: Context, permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /**
     * Places for an [address], best first, at most [MAX_FOUND]: in Israel first, anywhere if
     * nothing is found there. Android's geocoder (Google's, on this phone) sees the address; the
     * server never does. Throws [java.io.IOException] when the geocoder can't be reached.
     */
    suspend fun search(context: Context, address: String): List<FoundPlace> {
        if (!Geocoder.isPresent()) throw java.io.IOException("This phone has no address search.")
        val geocoder = Geocoder(context)
        val near = geocode(geocoder, address, ISRAEL)
        return (near.ifEmpty { geocode(geocoder, address, null) })
            .filter { it.hasLatitude() && it.hasLongitude() }
            .map { a -> FoundPlace(a.getAddressLine(0) ?: address, a.latitude, a.longitude) }
    }

    private suspend fun geocode(geocoder: Geocoder, address: String, box: DoubleArray?): List<Address> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            suspendCancellableCoroutine { cont ->
                val listener = object : Geocoder.GeocodeListener {
                    override fun onGeocode(addresses: MutableList<Address>) = cont.resume(addresses.toList())
                    override fun onError(message: String?) =
                        cont.resumeWithException(java.io.IOException(message ?: "Address search failed."))
                }
                if (box == null) geocoder.getFromLocationName(address, MAX_FOUND, listener)
                else geocoder.getFromLocationName(address, MAX_FOUND, box[0], box[1], box[2], box[3], listener)
            }
        } else {
            withContext(Dispatchers.IO) {
                @Suppress("DEPRECATION")
                (if (box == null) geocoder.getFromLocationName(address, MAX_FOUND)
                else geocoder.getFromLocationName(address, MAX_FOUND, box[0], box[1], box[2], box[3])).orEmpty()
            }
        }

    private const val MAX_FOUND = 5

    /** Lower-left and upper-right corners around Israel, for addresses typed without a country. */
    private val ISRAEL = doubleArrayOf(29.4, 34.2, 33.4, 35.9)

    /** One high-accuracy fix, or null if the phone couldn't get one (location off, no signal). */
    @SuppressLint("MissingPermission")
    suspend fun currentLocation(context: Context): Location? {
        if (!hasFine(context)) return null
        val tokens = CancellationTokenSource()
        return try {
            LocationServices.getFusedLocationProviderClient(context)
                .getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, tokens.token)
                .await()
        } finally {
            tokens.cancel()
        }
    }
}

/** Waits for a Play services task without pulling in kotlinx-coroutines-play-services for one call. */
internal suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
    addOnCompleteListener { task ->
        val error = task.exception
        when {
            error != null -> cont.resumeWithException(error)
            task.isCanceled -> cont.cancel()
            else -> cont.resume(task.result)
        }
    }
}
