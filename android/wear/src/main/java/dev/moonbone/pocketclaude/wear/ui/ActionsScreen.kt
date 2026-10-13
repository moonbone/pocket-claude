package dev.moonbone.pocketclaude.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.AlertDialog
import androidx.wear.compose.material3.AlertDialogDefaults
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.moonbone.pocketclaude.wear.ActionItem
import dev.moonbone.pocketclaude.wear.Api
import dev.moonbone.pocketclaude.wear.Ask
import dev.moonbone.pocketclaude.wear.Meeting
import dev.moonbone.pocketclaude.wear.R
import kotlinx.coroutines.flow.MutableStateFlow

/** An open action item and where it came from. [index] is its position in the meeting, as the server numbers it. */
data class OpenAction(val meeting: Meeting, val index: Int, val item: ActionItem)

/** The last list fetched, so the detail screen needs no second round trip. */
private val loaded = MutableStateFlow<List<OpenAction>?>(null)

private fun openActions(meetings: List<Meeting>): List<OpenAction> =
    meetings.sortedByDescending { it.created }.flatMap { m ->
        m.actionItems.mapIndexedNotNull { i, item -> OpenAction(m, i, item).takeIf { item.state != "done" } }
    }

private fun stateLabel(item: ActionItem): String? = when (item.state) {
    "running" -> "Running…"
    "error" -> "Failed last time"
    else -> item.due?.let { "Due $it" }
}

@Composable
fun ActionsScreen(onOpen: (meetingId: String, index: Int) -> Unit) {
    val context = LocalContext.current
    val actions by loaded.collectAsState()
    var error by remember { mutableStateOf<String?>(null) }
    var reload by remember { mutableIntStateOf(0) }
    LaunchedEffect(reload) {
        error = null
        try {
            loaded.value = openActions(Api(context).meetings())
        } catch (e: Exception) {
            error = e.message ?: e.toString()
        }
    }
    ScrollScreen { spec ->
        header("Meeting actions", spec)
        error?.let { message ->
            paragraph(message, dim = true)
            item { MenuButton("Retry", R.drawable.ic_refresh, spec) { reload++ } }
        }
        val list = actions
        when {
            list == null && error == null -> item { CircularProgressIndicator() }
            list != null && list.isEmpty() -> paragraph("Nothing open. Record a meeting on the phone and its follow-ups show up here.", dim = true)
            list != null -> items(list, key = { "${it.meeting.id}/${it.index}" }) { action ->
                TitleCard(
                    onClick = { onOpen(action.meeting.id, action.index) },
                    title = { Text(action.meeting.title?.ifBlank { null } ?: "Meeting", maxLines = 1) },
                    subtitle = stateLabel(action.item)?.let { { Text(it, color = MaterialTheme.colorScheme.primary) } },
                    modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                    transformation = SurfaceTransformation(spec),
                ) {
                    Text(action.item.text, maxLines = 3)
                }
            }
        }
    }
}

@Composable
fun ActionDetailScreen(meetingId: String, index: Int, onStarted: () -> Unit) {
    val context = LocalContext.current
    val actions by loaded.collectAsState()
    val action = actions?.firstOrNull { it.meeting.id == meetingId && it.index == index }
    var confirm by remember { mutableStateOf(false) }
    ScrollScreen { spec ->
        if (action == null) {
            paragraph("This item is gone. Go back and refresh.")
            return@ScrollScreen
        }
        paragraph(action.meeting.title?.ifBlank { null } ?: "Meeting", dim = true, small = true)
        paragraph(action.item.text)
        listOfNotNull(action.item.owner?.let { "Owner: $it" }, action.item.due?.let { "Due: $it" })
            .forEach { paragraph(it, dim = true, small = true) }
        val running = action.item.state == "running"
        item {
            MenuButton(
                if (running) "Already running" else "Do it",
                R.drawable.ic_play,
                spec,
                enabled = !running,
                colors = ButtonDefaults.buttonColors(),
            ) { confirm = true }
        }
    }
    // Do it hands the item to Claude with the owner's calendar; one more tap guards against a stray touch.
    AlertDialog(
        visible = confirm && action != null,
        onDismissRequest = { confirm = false },
        title = { Text("Do it?") },
        text = { Text(action?.item?.text.orEmpty(), maxLines = 4) },
        confirmButton = {
            AlertDialogDefaults.ConfirmButton(onClick = {
                confirm = false
                action ?: return@ConfirmButton
                loaded.value = loaded.value?.map {
                    if (it == action) it.copy(item = it.item.copy(state = "running")) else it
                }
                Ask.runAction(context, meetingId, index, action.item.text)
                onStarted()
            }) { Icon(painterResource(R.drawable.ic_play), contentDescription = "Do it") }
        },
    )
}
