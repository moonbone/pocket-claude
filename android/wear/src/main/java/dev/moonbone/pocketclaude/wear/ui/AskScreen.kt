package dev.moonbone.pocketclaude.wear.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import dev.moonbone.pocketclaude.wear.Ask
import dev.moonbone.pocketclaude.wear.AskState
import dev.moonbone.pocketclaude.wear.Phase
import dev.moonbone.pocketclaude.wear.R
import kotlinx.coroutines.delay

/** The conversation: listening → working → the reply (or what went wrong). */
@Composable
fun AskScreen(onTalk: () -> Unit) {
    val state by Ask.state.collectAsState()
    when (state.phase) {
        Phase.Listening -> Listening()
        Phase.Working -> Working(state)
        Phase.Done, Phase.Failed -> Reply(state, onTalk)
        Phase.Idle -> Reply(state.copy(reply = "Tap the mic and speak."), onTalk)
    }
}

@Composable
private fun Listening() {
    KeepScreenOn()
    val level by Ask.level.collectAsState()
    val scale by animateFloatAsState(1f + level * 0.6f, label = "level")
    ScreenScaffold {
        Column(
            Modifier.fillMaxSize().clickable { Ask.finishListening() },
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Box(Modifier.size(64.dp).scale(scale).background(MaterialTheme.colorScheme.primaryContainer, CircleShape))
                Icon(painterResource(R.drawable.ic_mic), contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(32.dp))
            }
            Text("Listening…", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
            Text("Tap when done", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            FilledTonalIconButton(onClick = { Ask.cancelListening() }, modifier = Modifier.padding(top = 8.dp)) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = "Cancel")
            }
        }
    }
}

@Composable
private fun Working(state: AskState) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(1000)
            now = System.currentTimeMillis()
        }
    }
    ScreenScaffold {
        CircularProgressIndicator(Modifier.fillMaxSize().padding(2.dp))
        Column(
            Modifier.fillMaxSize().padding(horizontal = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(state.stage, style = MaterialTheme.typography.titleSmall, textAlign = TextAlign.Center)
            if (state.heard.isNotEmpty()) {
                Text(
                    "“${state.heard}”",
                    style = MaterialTheme.typography.bodyMedium,
                    textAlign = TextAlign.Center,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(vertical = 6.dp),
                )
            }
            Text(
                "${(now - state.since).coerceAtLeast(0) / 1000} s · I'll buzz",
                style = MaterialTheme.typography.bodyExtraSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Reply(state: AskState, onTalk: () -> Unit) {
    val context = LocalContext.current
    val failed = state.phase == Phase.Failed
    ScrollScreen(
        edgeButton = {
            EdgeButton(onClick = onTalk, buttonSize = EdgeButtonSize.Medium) {
                Icon(painterResource(R.drawable.ic_mic), contentDescription = "Speak again")
            }
        },
    ) { spec ->
        if (state.heard.isNotEmpty()) paragraph(state.heard, dim = true, small = true)
        if (failed) header("Didn't work", spec)
        paragraphs(state.reply).forEach { paragraph(it) }
        if (failed && Ask.canRetry()) {
            item {
                MenuButton("Try again", R.drawable.ic_refresh, spec, colors = ButtonDefaults.buttonColors()) { Ask.retry(context) }
            }
        }
    }
}
