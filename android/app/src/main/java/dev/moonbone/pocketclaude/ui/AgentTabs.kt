package dev.moonbone.pocketclaude.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.agent.AgentReminder
import dev.moonbone.pocketclaude.agent.AgentState
import dev.moonbone.pocketclaude.agent.MemoryEntry
import dev.moonbone.pocketclaude.agent.Place
import dev.moonbone.pocketclaude.agent.Places
import dev.moonbone.pocketclaude.agent.ReminderAlarms
import dev.moonbone.pocketclaude.agent.ReminderPlace
import dev.moonbone.pocketclaude.agent.localTime
import kotlinx.coroutines.launch

/**
 * A tab that shows a part of the agent's state: loaded from [AgentStore] when the tab opens and
 * on the refresh action, with the same "no assistant", error and loading states everywhere.
 */
@Composable
private fun AgentPartTab(title: String, deleteError: String?, content: LazyListScope.(AgentState) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by AgentStore.state
    val noAgent by AgentStore.noAgent
    val error by AgentStore.error
    var loading by remember { mutableStateOf(false) }
    fun load() {
        if (loading) return
        loading = true
        scope.launch {
            AgentStore.refresh(context)
            loading = false
        }
    }
    LaunchedEffect(Unit) { load() }

    Column(Modifier.fillMaxSize()) {
        TabTopBar(title) {
            IconButton(enabled = !loading, onClick = { load() }) {
                if (loading) CircularProgressIndicator(Modifier.size(20.dp)) else Icon(Icons.Default.Refresh, "Refresh")
            }
        }
        LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (noAgent) {
                item { Text("This server has no assistant. Check the server URL in Settings.") }
                return@LazyColumn
            }
            (deleteError ?: error)?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
            val s = state
            if (s == null) {
                if (error == null) item { CircularProgressIndicator() }
                return@LazyColumn
            }
            content(s)
        }
    }
}

/** The assistant's scheduled reminders, by time and by place, each deletable. */
@Composable
fun RemindersScreen() {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    // Read on every visit: places are added and changed in Settings.
    val places = remember { Places.load(context) }
    val busy = remember { mutableStateListOf<String>() }
    var error by remember { mutableStateOf<String?>(null) }

    fun delete(r: AgentReminder) {
        if (r.id in busy) return
        busy += r.id
        error = null
        scope.launch {
            try {
                api.deleteAgentReminder(r.id)
                AgentStore.update { s -> s.copy(reminders = s.reminders.filter { it.id != r.id }) }
                AgentStore.state.value?.let { ReminderAlarms.sync(context, it.reminders) }
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            busy -= r.id
        }
    }

    AgentPartTab("Reminders", error) { s ->
        if (s.reminders.isEmpty()) {
            item(key = "empty") { Text("No reminders. Ask the assistant to remind you of something.") }
        }
        items(s.reminders, key = { it.id }) { r ->
            ReminderRow(r, places, busy = r.id in busy, onDelete = { delete(r) })
        }
    }
}

/** What the assistant remembers about the owner, each entry deletable. */
@Composable
fun MemoryScreen() {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    val busy = remember { mutableStateListOf<String>() }
    var error by remember { mutableStateOf<String?>(null) }

    fun delete(m: MemoryEntry) {
        if (m.id in busy) return
        busy += m.id
        error = null
        scope.launch {
            try {
                api.deleteAgentMemory(m.id)
                AgentStore.update { s -> s.copy(memory = s.memory.filter { it.id != m.id }) }
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
            busy -= m.id
        }
    }

    AgentPartTab("Memory", error) { s ->
        s.talk?.takeIf { it.text.isNotBlank() }?.let { talk ->
            item(key = "talk") {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("What we talked about", style = MaterialTheme.typography.titleMedium)
                        talk.at?.let { Text(localTime(it), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        SelectionContainer {
                            Text(talk.text, style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
        if (s.memory.isEmpty()) {
            item(key = "empty") { Text("The assistant remembers what you tell it about yourself.") }
        }
        items(s.memory, key = { it.id }) { m ->
            MemoryRow(m, busy = m.id in busy, onDelete = { delete(m) })
        }
    }
}

@Composable
private fun ReminderRow(r: AgentReminder, places: List<Place>, busy: Boolean, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(if (r.place != null) Icons.Default.Place else Icons.Default.Alarm, null, Modifier.size(18.dp))
        Column(Modifier.weight(1f)) {
            val place = r.place
            if (place == null) {
                Text(localTime(r.at), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            } else {
                Text(placeWhen(place), style = contentDirection(MaterialTheme.typography.labelMedium), color = MaterialTheme.colorScheme.primary)
                // Its geofence needs the coordinates, which only the phone has.
                if (places.none { it.id == place.id }) {
                    Text("Place not on this phone", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
            SelectionContainer { Text(r.text, style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth()) }
        }
        IconButton(enabled = !busy, onClick = onDelete) { Icon(Icons.Default.Delete, "Delete reminder") }
    }
}

/** "When you get within 1 km of בית", "When you leave עבודה". */
internal fun placeWhen(p: ReminderPlace): String {
    if (p.leave) return "When you leave ${p.name}"
    val m = p.meters
    val distance = if (m >= 1000) "${if (m % 1000 == 0) (m / 1000).toString() else "%.1f".format(m / 1000.0)} km" else "$m m"
    return "When you get within $distance of ${p.name}"
}

@Composable
private fun MemoryRow(m: MemoryEntry, busy: Boolean, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SelectionContainer(Modifier.weight(1f)) {
            Text(m.text, style = contentDirection(MaterialTheme.typography.bodyMedium), modifier = Modifier.fillMaxWidth())
        }
        IconButton(enabled = !busy, onClick = onDelete) { Icon(Icons.Default.Delete, "Forget this") }
    }
}
