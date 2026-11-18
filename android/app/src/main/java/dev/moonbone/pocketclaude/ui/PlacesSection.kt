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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AddLocationAlt
import androidx.compose.material.icons.filled.Delete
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
import dev.moonbone.pocketclaude.agent.Place
import dev.moonbone.pocketclaude.agent.PlaceFences
import dev.moonbone.pocketclaude.agent.Places
import kotlinx.coroutines.launch

/** What the place dialog is doing: adding the place the phone is at, or renaming [place]. */
private data class PlaceEdit(val place: Place?, val name: String)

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
            !fine -> Text(
                "Place reminders need location. Add a place to allow it.",
                style = MaterialTheme.typography.bodySmall,
            )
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
                Column(Modifier.weight(1f).clickable { edit = PlaceEdit(p, p.name) }) {
                    Text(p.name, style = contentDirection(MaterialTheme.typography.bodyLarge))
                    Text("Tap to rename", style = MaterialTheme.typography.labelSmall)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Switch(
                        checked = p.updates,
                        onCheckedChange = { on -> save(places.map { if (it.id == p.id) it.copy(updates = on) else it }) },
                    )
                    Text("Update when I leave", style = MaterialTheme.typography.labelSmall)
                }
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
        }
        error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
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
