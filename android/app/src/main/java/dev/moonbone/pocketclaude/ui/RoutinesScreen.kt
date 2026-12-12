package dev.moonbone.pocketclaude.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Email
import androidx.compose.material.icons.filled.Language
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Savings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.agent.Routine
import dev.moonbone.pocketclaude.agent.RoutineScope
import dev.moonbone.pocketclaude.agent.parseInstant
import dev.moonbone.pocketclaude.agent.text
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val DAY_TIME = DateTimeFormatter.ofPattern("EEE d MMM HH:mm", Locale.getDefault())

/** An instant as local date and time, always with the day (unlike localTime, which drops it for today). */
private fun dayTime(iso: String?): String =
    parseInstant(iso)?.atZone(ZoneId.systemDefault())?.format(DAY_TIME) ?: iso.orEmpty()

/** The icon for a tool the server names by id; a generic one for an id this app doesn't know yet. */
private fun scopeIcon(id: String): ImageVector = when (id) {
    "mail" -> Icons.Default.Email
    "calendar" -> Icons.Default.CalendarMonth
    "drive" -> Icons.Default.Description
    "kids" -> Icons.Default.Savings
    "web" -> Icons.Default.Language
    else -> Icons.Default.Repeat
}

/** The scopes of an approval card's payload, read leniently: a malformed entry is skipped. */
internal fun routineScopes(value: JsonElement?): List<RoutineScope> =
    (value as? JsonArray)?.mapNotNull { e ->
        val o = e as? JsonObject ?: return@mapNotNull null
        val id = o["id"].text()
        RoutineScope(id, o["label"].text().ifBlank { id })
    }.orEmpty()

/** The tools a routine may use, one chip each; "no extra tools" when there are none. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ScopeChips(scopes: List<RoutineScope>) {
    if (scopes.isEmpty()) {
        Text("בלי כלים נוספים", style = MaterialTheme.typography.bodyMedium)
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        scopes.forEach { s ->
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = MaterialTheme.shapes.small) {
                Row(Modifier.padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(scopeIcon(s.id), null, Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(s.label, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
    }
}

private fun stateLabel(state: String) = when (state) {
    "pending" -> "ממתינה לאישור"
    "active" -> "פעילה"
    "paused" -> "מושהית"
    "done" -> "הסתיימה"
    else -> state
}

/** What the owner asked the assistant to do on a schedule: pause, resume, run now or delete each. */
@Composable
fun RoutinesScreen() {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    var routines by remember { mutableStateOf<List<Routine>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    // The routine an action is on its way for; its buttons wait meanwhile.
    var busyId by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<Routine?>(null) }

    suspend fun reload() {
        loading = true
        try {
            routines = api.routines()
            error = null
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
        loading = false
    }

    fun act(r: Routine, call: suspend () -> Unit) {
        busyId = r.id
        scope.launch {
            try {
                call()
                error = null
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            reload()
            busyId = null
        }
    }

    LaunchedEffect(Unit) { reload() }

    deleting?.let { r ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("למחוק את המשימה הקבועה?") },
            text = { Text(r.title, style = contentDirection(MaterialTheme.typography.bodyMedium)) },
            confirmButton = {
                TextButton(onClick = {
                    deleting = null
                    act(r) { api.deleteRoutine(r.id) }
                }) { Text("מחק") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("ביטול") } },
        )
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f)) }
                ?: Spacer(Modifier.weight(1f))
            IconButton(enabled = !loading, onClick = { scope.launch { reload() } }) {
                if (loading) CircularProgressIndicator(Modifier.size(20.dp)) else Icon(Icons.Default.Refresh, "רענן")
            }
        }
        val list = routines
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            when {
                list == null -> item { if (error == null) CircularProgressIndicator() }
                list.isEmpty() -> item {
                    Text(
                        "אין משימות קבועות. אפשר לבקש מהעוזר, למשל: \"כל בוקר ב-7 תסכם לי את המיילים החדשים\".",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                else -> items(list, key = { it.id }) { r ->
                    RoutineCard(
                        r,
                        busy = busyId == r.id,
                        onPause = { act(r) { api.setRoutineState(r.id, "paused") } },
                        onResume = { act(r) { api.setRoutineState(r.id, "active") } },
                        onRun = { act(r) { api.runRoutine(r.id) } },
                        onDelete = { deleting = r },
                    )
                }
            }
        }
    }
}

@Composable
private fun RoutineCard(r: Routine, busy: Boolean, onPause: () -> Unit, onResume: () -> Unit, onRun: () -> Unit, onDelete: () -> Unit) {
    var expanded by remember(r.id) { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(r.title, style = contentDirection(MaterialTheme.typography.titleSmall), modifier = Modifier.weight(1f))
                Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = MaterialTheme.shapes.small) {
                    Text(stateLabel(r.state), style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                }
            }
            Text(r.`when`, style = MaterialTheme.typography.bodyMedium)
            ScopeChips(r.scopes)
            Text(
                r.instruction,
                style = contentDirection(MaterialTheme.typography.bodyMedium),
                maxLines = if (expanded) Int.MAX_VALUE else 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().clickable { expanded = !expanded }.animateContentSize(),
            )
            r.nextRun?.let { Text("הרצה הבאה: ${dayTime(it)}", style = MaterialTheme.typography.bodySmall) }
            r.lastRun?.let { last ->
                val color = if (last.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
                Column {
                    Text(
                        "הרצה אחרונה: ${dayTime(last.at)}" + if (last.ok) "" else " (נכשלה)",
                        style = MaterialTheme.typography.bodySmall,
                        color = color,
                    )
                    if (!last.text.isNullOrBlank()) {
                        Text(last.text, style = contentDirection(MaterialTheme.typography.bodySmall), color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                when (r.state) {
                    "active", "paused" -> {
                        OutlinedButton(enabled = !busy, onClick = if (r.state == "active") onPause else onResume) {
                            Text(if (r.state == "active") "השהה" else "המשך")
                        }
                        OutlinedButton(enabled = !busy, onClick = onRun) {
                            Icon(Icons.Default.PlayArrow, null, Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("הרץ עכשיו")
                        }
                    }
                    "pending" -> Text("יש לאשר בכרטיס בעוזר", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Spacer(Modifier.weight(1f))
                if (busy) CircularProgressIndicator(Modifier.size(20.dp))
                IconButton(enabled = !busy, onClick = onDelete) { Icon(Icons.Default.Delete, "מחק") }
            }
        }
    }
}
