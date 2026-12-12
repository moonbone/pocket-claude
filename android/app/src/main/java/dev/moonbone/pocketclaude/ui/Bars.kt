package dev.moonbone.pocketclaude.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow

/** The screens that open over the tabs, from the ⋮ menu, each with a back arrow. */
enum class Overlay(val title: String) {
    Talk("Voice conversation"),
    History("Voice history"),
    Meetings("Meetings"),
    Inbox("Inbox suggestions"),
    Usage("Usage"),
    Routines("משימות קבועות"),
    Settings("Settings"),
}

/** Opens an overlay screen; provided by the app, so every tab's ⋮ menu reaches it without passing it down. */
val LocalOpenOverlay = staticCompositionLocalOf<(Overlay) -> Unit> { {} }

/** A tab's top bar: its title, a status line under it if any, its own actions, and the ⋮ menu. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TabTopBar(title: String, subtitle: String? = null, actions: @Composable RowScope.() -> Unit = {}) {
    val open = LocalOpenOverlay.current
    var menu by remember { mutableStateOf(false) }
    TopAppBar(
        title = {
            Column {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                subtitle?.let {
                    Text(
                        it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        },
        actions = {
            actions()
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    Overlay.entries.forEach { o ->
                        DropdownMenuItem(text = { Text(o.title) }, onClick = {
                            menu = false
                            open(o)
                        })
                    }
                }
            }
        },
    )
}

/** An overlay screen: full screen over the tabs, with a back arrow; system back closes it too. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverlayScreen(title: String, onBack: () -> Unit, content: @Composable () -> Unit) {
    BackHandler(onBack = onBack)
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(title) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) { content() }
    }
}
