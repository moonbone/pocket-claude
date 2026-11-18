package dev.moonbone.pocketclaude.agent

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.os.Build
import okhttp3.HttpUrl.Companion.toHttpUrl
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

/**
 * A place found for an address: [label] is the address as the search wrote it. Not [precise]
 * when the search only found the town: a fence around a town's center rings nowhere useful.
 */
data class FoundPlace(val label: String, val lat: Double, val lng: Double, val precise: Boolean = true)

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
        // Coordinates, as copied from a long press in Google Maps: "32.0692, 34.7945".
        COORDINATES.matchEntire(address.trim())?.let { m ->
            val lat = m.groupValues[1].toDouble()
            val lng = m.groupValues[2].toDouble()
            if (lat in -90.0..90.0 && lng in -180.0..180.0) return listOf(FoundPlace("$lat, $lng", lat, lng))
        }
        val android = if (Geocoder.isPresent()) {
            val geocoder = Geocoder(context)
            runCatching { geocode(geocoder, address, ISRAEL).ifEmpty { geocode(geocoder, address, null) } }.getOrDefault(emptyList())
                .filter { it.hasLatitude() && it.hasLongitude() }
                // No street: the town (or the country) only.
                .map { a -> FoundPlace(a.getAddressLine(0) ?: address, a.latitude, a.longitude, precise = a.thoroughfare != null) }
        } else {
            emptyList()
        }
        if (android.any { it.precise }) return android
        // Android's search doesn't know many Israeli streets (it gave Tel Aviv's center for a
        // street there); OpenStreetMap does. Only the typed address goes there.
        val osm = openStreetMap(address)
        return (osm + android).distinctBy { "${it.label}|${it.precise}" }.sortedByDescending { it.precise }.take(MAX_FOUND)
    }

    private val COORDINATES = Regex("""(-?\d{1,2}(?:\.\d+)?)\s*,\s*(-?\d{1,3}(?:\.\d+)?)""")

    private val http by lazy { okhttp3.OkHttpClient.Builder().callTimeout(15, java.util.concurrent.TimeUnit.SECONDS).build() }

    @Serializable
    private data class OsmPlace(val lat: String, val lon: String, val display_name: String = "", val addresstype: String = "")

    /** Nominatim, in Israel first and then anywhere. Its policy asks for a named client and one request a second at most. */
    private suspend fun openStreetMap(address: String): List<FoundPlace> = withContext(Dispatchers.IO) {
        fun ask(israel: Boolean): List<FoundPlace> {
            val url = "https://nominatim.openstreetmap.org/search".toHttpUrl().newBuilder()
                .addQueryParameter("format", "jsonv2")
                .addQueryParameter("limit", MAX_FOUND.toString())
                .addQueryParameter("accept-language", "he")
                .addQueryParameter("q", address)
                .apply { if (israel) addQueryParameter("countrycodes", "il") }
                .build()
            val request = okhttp3.Request.Builder().url(url).header("User-Agent", "pocket-claude (personal assistant app)").build()
            http.newCall(request).execute().use { res ->
                if (!res.isSuccessful) throw java.io.IOException("OpenStreetMap answered ${res.code}")
                return json.decodeFromString<List<OsmPlace>>(res.body?.string().orEmpty()).mapNotNull { p ->
                    val lat = p.lat.toDoubleOrNull() ?: return@mapNotNull null
                    val lng = p.lon.toDoubleOrNull() ?: return@mapNotNull null
                    FoundPlace(p.display_name.ifBlank { address }, lat, lng, precise = p.addresstype !in COARSE)
                }
            }
        }
        ask(israel = true).ifEmpty {
            Thread.sleep(1000)
            ask(israel = false)
        }
    }

    /** OpenStreetMap's kinds of result that are an area, not a spot. */
    private val COARSE = setOf("country", "state", "region", "province", "district", "county", "municipality", "city", "town", "village", "suburb", "city_district")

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
