package dev.moonbone.pocketclaude.ui

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Map
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.RadioButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import dev.moonbone.pocketclaude.Prefs
import dev.moonbone.pocketclaude.agent.FoundPlace
import dev.moonbone.pocketclaude.agent.Place
import dev.moonbone.pocketclaude.agent.PlaceFences
import dev.moonbone.pocketclaude.agent.Places
import kotlinx.coroutines.launch

/** What the place dialog is doing: adding the place the phone is at, or renaming [place]. */
private data class PlaceEdit(val place: Place?, val name: String)

/**
 * Adding a place by address, or editing [place] (its name, and where it is: by address or where
 * the phone is now): what was typed, what was found, and which one is picked.
 */
private data class AddressEdit(
    val place: Place? = null,
    val name: String = "",
    val address: String = "",
    val found: List<FoundPlace>? = null,
    val picked: Int = 0,
    val searching: Boolean = false,
    val error: String? = null,
)

/**
 * The owner's places for place reminders: added where the phone is, renamed, deleted, and marked
 * "update me when I leave". Where they are stays on the phone; the server gets ids and names.
 */
@Composable
fun PlacesSection(places: List<Place>, onPlaces: (List<Place>) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Bumped on every resume: the owner comes back from the settings screen with a permission changed.
    var resumed by remember { mutableIntStateOf(0) }
    LaunchedEffect(lifecycle) { lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { resumed++ } }
    val fine = remember(resumed) { Places.hasFine(context) }
    val background = remember(resumed) { Places.hasBackground(context) }
    val fenceError = remember(resumed, places) { Prefs(context).placeFenceError }

    var edit by remember { mutableStateOf<PlaceEdit?>(null) }
    var byAddress by remember { mutableStateOf<AddressEdit?>(null) }
    var deleting by remember { mutableStateOf<Place?>(null) }
    var locating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    // A permission just granted: the fences that couldn't be registered without it go in now.
    LaunchedEffect(fine, background) { if (fine) PlaceFences.refresh(context) }

    val askFine = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        resumed++
        if (result[Manifest.permission.ACCESS_FINE_LOCATION] == true) edit = PlaceEdit(null, "")
        else error = "Without precise location the phone can't tell where you are."
    }
    // Asked from the note above, for places added by address: nothing to open afterwards.
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { resumed++ }
    // Android 11+ sends this request to the app's location settings, where "Allow all the time" is.
    val askBackground = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { resumed++ }
    fun openAppSettings() = context.startActivity(
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)),
    )

    fun save(updated: List<Place>) {
        onPlaces(updated)
        error = null
        scope.launch {
            try {
                Places.update(context, updated)
            } catch (e: Exception) {
                error = "Saved on the phone; the server gets it at the next sync. (${e.message ?: e})"
            }
        }
    }

    fun nameProblem(name: String, self: Place?): String? = when {
        name.isBlank() -> "Give it a name."
        name.length > Places.MAX_NAME -> "At most ${Places.MAX_NAME} characters."
        places.any { it.id != self?.id && it.name.equals(name, ignoreCase = true) } -> "There's already a place by that name."
        else -> null
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            !fine -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Place reminders need location.",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }) { Text("Allow location") }
            }
            !background -> {
                Text(
                    "Place reminders won't work yet: to notice you arriving or leaving while the app is closed, " +
                        "Android needs location set to \"Allow all the time\".",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { askBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) }) {
                        Text("Allow all the time")
                    }
                    TextButton(onClick = { openAppSettings() }) { Text("App settings") }
                }
            }
            fenceError.isNotEmpty() && places.isNotEmpty() -> Text(
                "Place reminders aren't set: $fenceError",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        for (p in places) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).clickable { error = null; byAddress = AddressEdit(place = p, name = p.name) }) {
                    Text(p.name, style = contentDirection(MaterialTheme.typography.bodyLarge))
                    Text("Tap to edit", style = MaterialTheme.typography.labelSmall)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Switch(
                        checked = p.updates,
                        onCheckedChange = { on -> save(places.map { if (it.id == p.id) it.copy(updates = on) else it }) },
                    )
                    Text("Update when I leave", style = MaterialTheme.typography.labelSmall)
                }
                // To check the place is where the owner meant: a wrong point never rings.
                IconButton(onClick = {
                    val uri = Uri.parse("geo:${p.lat},${p.lng}?q=${p.lat},${p.lng}(${Uri.encode(p.name)})")
                    runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                }) { Icon(Icons.Default.Map, "Show on map") }
                IconButton(onClick = { deleting = p }) { Icon(Icons.Default.Delete, "Delete place") }
            }
        }

        if (places.size < Places.MAX) {
            OutlinedButton(
                enabled = !locating,
                onClick = {
                    error = null
                    if (Places.hasFine(context)) {
                        edit = PlaceEdit(null, "")
                    } else {
                        askFine.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                },
            ) {
                if (locating) CircularProgressIndicator(Modifier.size(18.dp)) else Icon(Icons.Default.AddLocationAlt, null)
                Spacer(Modifier.width(8.dp))
                Text(if (locating) "Finding where you are…" else "Add the place I'm at")
            }
            OutlinedButton(onClick = { error = null; byAddress = AddressEdit() }) {
                Icon(Icons.Default.Search, null)
                Spacer(Modifier.width(8.dp))
                Text("Add by address")
            }
        }
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }

        // What the phone saw of the fences, for when a reminder didn't ring.
        var showEvents by remember { mutableStateOf(false) }
        val events = remember(resumed, showEvents) { PlaceFences.events(context).takeLast(20).reversed() }
        if (places.isNotEmpty()) {
            TextButton(onClick = { showEvents = !showEvents }) { Text(if (showEvents) "Hide recent place events" else "Recent place events") }
            if (showEvents) {
                if (events.isEmpty()) Text("None yet.", style = MaterialTheme.typography.bodySmall)
                for (line in events) Text(line, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    edit?.let { e ->
        val name = e.name.trim()
        val problem = nameProblem(name, e.place)
        AlertDialog(
            onDismissRequest = { edit = null },
            title = { Text(if (e.place == null) "Add the place you're at" else "Rename place") },
            text = {
                OutlinedTextField(
                    value = e.name,
                    onValueChange = { edit = e.copy(name = it) },
                    label = { Text("Name, e.g. בית or עבודה") },
                    singleLine = true,
                    isError = e.name.isNotEmpty() && problem != null,
                    supportingText = { if (e.name.isNotEmpty() && problem != null) Text(problem) },
                    textStyle = contentDirection(MaterialTheme.typography.bodyLarge),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(enabled = problem == null, onClick = {
                    edit = null
                    val place = e.place
                    if (place != null) {
                        save(places.map { if (it.id == place.id) it.copy(name = name) else it })
                        return@TextButton
                    }
                    locating = true
                    scope.launch {
                        val here = try {
                            Places.currentLocation(context)
                        } catch (ex: Exception) {
                            null
                        }
                        locating = false
                        if (here == null) {
                            error = "Couldn't get your location. Check that location is on, and try again."
                        } else {
                            save(places + Place(Places.newId(), name, here.latitude, here.longitude))
                        }
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { edit = null }) { Text("Cancel") } },
        )
    }

    byAddress?.let { a ->
        val name = a.name.trim()
        val problem = nameProblem(name, a.place)
        val found = a.found
        val editing = a.place
        fun useHere() {
            byAddress = a.copy(searching = true, found = null, error = null)
            scope.launch {
                val here = try {
                    Places.currentLocation(context)
                } catch (ex: Exception) {
                    null
                }
                byAddress = if (here == null) {
                    byAddress?.copy(searching = false, error = "Couldn't get your location. Check that location is on and allowed, and try again.")
                } else {
                    byAddress?.copy(searching = false, picked = 0, found = listOf(FoundPlace("Where you are now (within ${here.accuracy.toInt()} m)", here.latitude, here.longitude)))
                }
            }
        }
        fun search() {
            val query = a.address.trim()
            if (query.isEmpty()) return
            byAddress = a.copy(searching = true, found = null, error = null)
            scope.launch {
                byAddress = try {
                    val results = Places.search(context, query)
                    byAddress?.copy(searching = false, found = results, picked = results.indexOfFirst { it.precise }.coerceAtLeast(0), error = if (results.isEmpty()) "No place found for that address." else null)
                } catch (ex: Exception) {
                    byAddress?.copy(searching = false, error = "Address search failed: ${ex.message ?: ex}")
                }
            }
        }
        AlertDialog(
            onDismissRequest = { byAddress = null },
            title = { Text(if (editing == null) "Add a place by address" else "Edit ${editing.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = a.name,
                        onValueChange = { byAddress = a.copy(name = it) },
                        label = { Text("Name, e.g. בית or עבודה") },
                        singleLine = true,
                        isError = a.name.isNotEmpty() && problem != null,
                        supportingText = { if (a.name.isNotEmpty() && problem != null) Text(problem) },
                        textStyle = contentDirection(MaterialTheme.typography.bodyLarge),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = a.address,
                            onValueChange = { byAddress = a.copy(address = it, found = null, error = null) },
                            label = { Text("Address") },
                            singleLine = true,
                            textStyle = contentDirection(MaterialTheme.typography.bodyLarge),
                            modifier = Modifier.weight(1f),
                        )
                        if (a.searching) {
                            CircularProgressIndicator(Modifier.padding(start = 8.dp).size(24.dp))
                        } else {
                            IconButton(enabled = a.address.isNotBlank(), onClick = { search() }) { Icon(Icons.Default.Search, "Search") }
                        }
                    }
                    // Several matches: the owner picks the one they meant, since a wrong one would ring in the wrong town.
                    // A town-only match can't be picked: its fence would sit at the town's center.
                    found?.forEachIndexed { i, f ->
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().clickable(enabled = f.precise) { byAddress = a.copy(picked = i) },
                        ) {
                            RadioButton(selected = a.picked == i, enabled = f.precise, onClick = { byAddress = a.copy(picked = i) })
                            Column {
                                Text(f.label, style = contentDirection(MaterialTheme.typography.bodyMedium))
                                if (!f.precise) Text("Only the town was found, not the address.", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                    if (found != null && found.none { it.precise }) {
                        Text("Try the address another way, or paste coordinates from Google Maps (long-press the spot, copy the numbers).", style = MaterialTheme.typography.bodySmall)
                    }
                    if (editing != null && found == null && !a.searching) {
                        Text("Search an address, or use where you are now, to move it. Otherwise only the name changes.", style = MaterialTheme.typography.bodySmall)
                    }
                    TextButton(enabled = !a.searching, onClick = {
                        if (Places.hasFine(context)) useHere()
                        else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }) { Text("Use where I am now") }
                    a.error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = {
                // Editing: saving without a new location keeps where it was (a rename).
                val canSave = problem == null && !a.searching && (found.orEmpty().any { it.precise } || editing != null)
                TextButton(enabled = canSave, onClick = {
                    val f = found?.getOrNull(a.picked)?.takeIf { it.precise }
                    byAddress = null
                    if (editing == null) {
                        if (f != null) save(places + Place(Places.newId(), name, f.lat, f.lng))
                    } else {
                        // Same id: the server's reminders for it stay; a new location moves its fences.
                        save(places.map { if (it.id == editing.id) it.copy(name = name, lat = f?.lat ?: it.lat, lng = f?.lng ?: it.lng) else it })
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { byAddress = null }) { Text("Cancel") } },
        )
    }

    deleting?.let { p ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete ${p.name}?") },
            text = { Text("Reminders for this place won't ring on this phone.") },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    save(places.filter { it.id != p.id })
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}
