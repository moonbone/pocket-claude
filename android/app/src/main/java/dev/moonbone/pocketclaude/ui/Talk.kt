package dev.moonbone.pocketclaude.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Conversation
import dev.moonbone.pocketclaude.Phase
import dev.moonbone.pocketclaude.Prefs

@Composable
fun PocketTheme(content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val context = LocalContext.current
    val scheme = when {
        Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }
    MaterialTheme(colorScheme = scheme, content = content)
}

@Composable
fun TalkScreen(conversation: Conversation) {
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.padding(20.dp), contentAlignment = Alignment.BottomCenter) {
            ConversationView(conversation)
        }
    }
}

/** The long-press-power overlay: a sheet at the bottom; tapping above it dismisses. */
@Composable
fun SessionOverlay(conversation: Conversation, onDismiss: () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.35f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp), tonalElevation = 6.dp) {
            ConversationView(conversation, Modifier.padding(20.dp).navigationBarsPadding(), screenChip = true)
        }
    }
}

@Composable
fun ConversationView(conversation: Conversation, modifier: Modifier = Modifier, screenChip: Boolean = false) {
    val state by conversation.state.collectAsState()
    val screen by conversation.screen.collectAsState()
    val shareScreen by conversation.shareScreen.collectAsState()
    val prefs = Prefs(LocalContext.current)
    var lang by remember { mutableStateOf(prefs.lang) }
    var typed by rememberSaveable { mutableStateOf("") }
    val uriHandler = LocalUriHandler.current

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                when (state.phase) {
                    Phase.Idle -> "Pocket Claude"
                    Phase.Listening -> "Listening…"
                    Phase.Thinking -> "Working on it…"
                    Phase.Speaking -> "Pocket Claude"
                },
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.weight(1f),
            )
            // Shown once Android has handed over the screen; off until tapped, every time.
            if (screenChip && screen?.isEmpty == false) {
                FilterChip(
                    selected = shareScreen,
                    onClick = { conversation.setShareScreen(!shareScreen) },
                    label = { Text("Screen") },
                    leadingIcon = { Icon(Icons.Default.Smartphone, null, Modifier.size(FilterChipDefaults.IconSize)) },
                )
                Spacer(Modifier.width(8.dp))
            }
            FilterChip(selected = lang == "he", onClick = { lang = "he"; prefs.lang = "he" }, label = { Text("עברית") })
            Spacer(Modifier.width(8.dp))
            FilterChip(selected = lang == "en", onClick = { lang = "en"; prefs.lang = "en" }, label = { Text("English") })
        }
        if (state.heard.isNotBlank()) {
            Text(state.heard, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.primary)
        }
        if (state.phase == Phase.Thinking) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (state.reply.isNotBlank()) {
            Text(
                state.reply,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState()),
            )
        }
        state.sessionUrl?.let { url ->
            OutlinedButton(onClick = { uriHandler.openUri(url) }) { Text("Open the Claude Code session") }
        }
        state.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = typed,
                onValueChange = { typed = it },
                // Going for the keyboard means typing instead: drop the open mic and what it heard.
                modifier = Modifier.weight(1f).onFocusChanged { if (it.isFocused && state.phase == Phase.Listening) conversation.stop() },
                placeholder = { Text("Or type…") },
                maxLines = 3,
            )
            IconButton(
                enabled = typed.isNotBlank() && state.phase != Phase.Thinking,
                onClick = { conversation.submit(typed.trim()); typed = "" },
            ) { Icon(Icons.AutoMirrored.Filled.Send, "Send") }
            if (state.phase == Phase.Listening) {
                IconButton(onClick = { conversation.stop() }) { Icon(Icons.Default.Close, "Cancel") }
            }
            FloatingActionButton(onClick = { if (state.phase == Phase.Listening) conversation.finishListening() else conversation.listen() }) {
                if (state.phase == Phase.Listening) Icon(Icons.Default.Stop, "Stop") else Icon(Icons.Default.Mic, "Speak")
            }
        }
    }
}
