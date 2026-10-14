package dev.moonbone.pocketclaude.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.moonbone.pocketclaude.wear.Ask
import dev.moonbone.pocketclaude.wear.PhoneRecording
import dev.moonbone.pocketclaude.wear.MeetingActivity
import dev.moonbone.pocketclaude.wear.Phase
import dev.moonbone.pocketclaude.wear.R
import dev.moonbone.pocketclaude.wear.Settings

@Composable
fun HomeScreen(onTalk: () -> Unit, onType: () -> Unit, onOpen: (String) -> Unit) {
    val context = LocalContext.current
    val settingsVersion by Settings.version.collectAsState()
    val settings = remember(settingsVersion) { Settings(context) }
    val state by Ask.state.collectAsState()
    val inFlight by Ask.inFlight.collectAsState()
    val meeting by PhoneRecording.state.collectAsState()
    LaunchedEffect(Unit) {
        PhoneRecording.current(context)
        runCatching { PhoneRecording.pull(context) }
    }

    ScrollScreen(
        edgeButton = {
            EdgeButton(onClick = onTalk, buttonSize = EdgeButtonSize.Medium) {
                Icon(painterResource(R.drawable.ic_mic), contentDescription = "Speak")
            }
        },
    ) { spec ->
        header("Pocket Claude", spec)
        if (!settings.configured) {
            item {
                MenuButton(
                    "Set up",
                    R.drawable.ic_phone,
                    spec,
                    secondary = "Get the token from the phone",
                    colors = ButtonDefaults.buttonColors(),
                ) { onOpen("settings") }
            }
        }
        if (settings.configured) {
            item {
                val since = meeting?.since
                MenuButton(
                    if (since != null) "Stop recording" else "Record meeting",
                    if (since != null) R.drawable.ic_stop else R.drawable.ic_record,
                    spec,
                    secondary = if (since != null) "On the phone since ${DateFormat.getTimeFormat(context).format(since)}" else "Records on the phone",
                    colors = if (since != null) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors(),
                ) { context.startActivity(MeetingActivity.intent(context, start = since == null)) }
            }
        }
        val showLast = inFlight > 0 || state.phase == Phase.Done || state.phase == Phase.Failed
        if (showLast) {
            item {
                TitleCard(
                    onClick = { onOpen("ask") },
                    title = { Text(if (state.phase == Phase.Working) "Thinking…" else state.heard.ifEmpty { "Last reply" }, maxLines = 1) },
                    modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                    transformation = SurfaceTransformation(spec),
                ) {
                    Text(if (state.phase == Phase.Working) state.stage else state.reply, maxLines = 3)
                }
            }
        }
        item { MenuButton("Quick prompts", R.drawable.ic_bolt, spec) { onOpen("prompts") } }
        item { MenuButton("Type or dictate", R.drawable.ic_keyboard, spec, onClick = onType) }
        item { MenuButton("Meeting actions", R.drawable.ic_task, spec) { onOpen("actions") } }
        item { MenuButton("History", R.drawable.ic_history, spec) { onOpen("history") } }
        item {
            MenuButton("Voice language", R.drawable.ic_translate, spec, secondary = if (settings.lang == "en") "English" else "עברית") {
                settings.lang = if (settings.lang == "en") "he" else "en"
            }
        }
        item { MenuButton("Settings", R.drawable.ic_settings, spec) { onOpen("settings") } }
    }
}
