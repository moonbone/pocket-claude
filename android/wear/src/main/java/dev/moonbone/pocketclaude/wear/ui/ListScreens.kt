package dev.moonbone.pocketclaude.wear.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TitleCard
import androidx.wear.compose.material3.lazy.transformedHeight
import dev.moonbone.pocketclaude.wear.History
import dev.moonbone.pocketclaude.wear.Prompts
import dev.moonbone.pocketclaude.wear.R
import dev.moonbone.pocketclaude.wear.Settings

@Composable
fun PromptsScreen(onSend: (String) -> Unit) {
    val context = LocalContext.current
    val version by Settings.version.collectAsState()
    val prompts = remember(version) { Prompts.all(context) }
    ScrollScreen { spec ->
        header("Quick prompts", spec)
        items(prompts) { prompt ->
            MenuButton(
                prompt.label,
                if (prompt.pinned) R.drawable.ic_pin else R.drawable.ic_send,
                spec,
                secondary = prompt.text.takeIf { it != prompt.label },
                colors = if (prompt.pinned) ButtonDefaults.filledVariantButtonColors() else ButtonDefaults.filledTonalButtonColors(),
                // Pinned prompts come from History; a long press takes one off again.
                onLongClick = if (prompt.pinned) ({ Settings(context).let { it.pinned = it.pinned - prompt.text } }) else null,
            ) { onSend(prompt.text) }
        }
        if (prompts.any { it.pinned }) paragraph("Long-press a pinned prompt to remove it.", dim = true, small = true)
        else paragraph("Pin your own from History.", dim = true, small = true)
    }
}

@Composable
fun HistoryScreen(onOpen: (Long) -> Unit) {
    val context = LocalContext.current
    val version by History.version.collectAsState()
    val entries = remember(version) { History(context).list() }
    ScrollScreen { spec ->
        header("History", spec)
        if (entries.isEmpty()) paragraph("Nothing asked from the watch yet.", dim = true)
        items(entries, key = { it.time }) { entry ->
            TitleCard(
                onClick = { onOpen(entry.time) },
                title = { Text(entry.text, maxLines = 1) },
                time = { Text(ago(entry.time)) },
                modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
                transformation = SurfaceTransformation(spec),
            ) {
                Text(
                    entry.reply,
                    maxLines = 2,
                    color = if (entry.error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
fun HistoryDetailScreen(time: Long, onAskAgain: (String) -> Unit) {
    val context = LocalContext.current
    val version by Settings.version.collectAsState()
    val entry = remember { History(context).get(time) }
    val settings = remember(version) { Settings(context) }
    ScrollScreen { spec ->
        if (entry == null) {
            paragraph("Not found.")
            return@ScrollScreen
        }
        paragraph(entry.text, dim = true, small = true)
        paragraph(ago(entry.time), dim = true, small = true)
        paragraphs(entry.reply).forEach { paragraph(it) }
        if (entry.text != "(voice)") {
            item { MenuButton("Ask again", R.drawable.ic_refresh, spec, colors = ButtonDefaults.buttonColors()) { onAskAgain(entry.text) } }
            val pinned = entry.text in settings.pinned
            item {
                MenuButton(if (pinned) "Unpin" else "Pin to quick prompts", R.drawable.ic_pin, spec) {
                    settings.pinned = if (pinned) settings.pinned - entry.text else listOf(entry.text) + settings.pinned
                }
            }
        }
    }
}
