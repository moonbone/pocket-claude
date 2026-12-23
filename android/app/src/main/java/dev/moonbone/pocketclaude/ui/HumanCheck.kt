package dev.moonbone.pocketclaude.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.moonbone.pocketclaude.Api
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where the owner tapped, as a fraction of the screenshot's width and height: what the server's browser tab is told. */
private data class Tap(val x: Float, val y: Float)

/**
 * A purchase stopped at a "not a robot" check in the laptop's browser. The owner solves it from
 * here: a live screenshot of that tab, taps marked on it and sent together, and "Solved" when the
 * page has moved on. A person does it all; nothing here solves anything. The screenshot only ever
 * lives in memory. Back and Cancel close without continuing.
 */
@Composable
internal fun HumanCheckScreen(purchaseId: String, host: String, onClose: () -> Unit, onContinued: () -> Unit) {
    val context = LocalContext.current
    val api = remember { Api(context) }
    val scope = rememberCoroutineScope()
    val taps = remember { mutableStateListOf<Tap>() }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var shotSize by remember { mutableStateOf(IntSize(1, 1)) }
    var loading by remember { mutableStateOf(true) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var typing by remember { mutableStateOf(false) }

    suspend fun reload() {
        loading = true
        try {
            val (bytes, size) = api.humanScreen(purchaseId)
            val decoded = withContext(Dispatchers.Default) { Shots.decode(bytes) }
            if (decoded == null) {
                error = "The picture could not be read"
            } else {
                image = decoded
                shotSize = IntSize(size.first, size.second)
                error = null
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            error = e.message ?: e.toString()
        }
        loading = false
    }

    /** One request to the page, then a fresh look once it has had time to react. */
    fun act(clicks: List<Tap> = emptyList(), scroll: String? = null, text: String? = null, key: String? = null, secret: String? = null) {
        if (working) return
        working = true
        scope.launch {
            try {
                api.humanAct(purchaseId, clicks.map { it.x to it.y }, scroll, text, key, secret)
                taps.clear()
                error = null
                delay(1500)
                reload()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.message ?: e.toString()
            }
            working = false
        }
    }

    fun finish() {
        if (working) return
        working = true
        scope.launch {
            try {
                api.humanContinue(purchaseId)
                onContinued()
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                error = e.message ?: e.toString()
                working = false
            }
        }
    }

    LaunchedEffect(purchaseId) { reload() }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
                    Column(Modifier.weight(1f)) {
                        Text("Verify you're human", style = MaterialTheme.typography.titleMedium)
                        Text(host, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    IconButton(enabled = !loading && !working, onClick = { scope.launch { reload() } }) { Icon(Icons.Default.Refresh, "Refresh") }
                }
                Column(
                    Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    val shot = image
                    if (shot != null) {
                        var shown by remember { mutableStateOf(IntSize(1, 1)) }
                        Box(
                            Modifier.fillMaxWidth().aspectRatio(shotSize.width.toFloat() / shotSize.height).onSizeChanged { shown = it }
                                .pointerInput(shotSize) {
                                    detectTapGestures { at ->
                                        if (!working) taps += Tap((at.x / size.width).coerceIn(0f, 1f), (at.y / size.height).coerceIn(0f, 1f))
                                    }
                                },
                        ) {
                            Image(shot, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
                            taps.forEachIndexed { i, t ->
                                Box(
                                    Modifier
                                        .offset { IntOffset((t.x * shown.width).toInt() - 12.dp.roundToPx(), (t.y * shown.height).toInt() - 12.dp.roundToPx()) }
                                        .size(24.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.error),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text("${i + 1}", color = MaterialTheme.colorScheme.onError, style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            if (loading) CircularProgressIndicator(Modifier.align(Alignment.Center))
                        }
                    } else if (loading) {
                        Box(Modifier.fillMaxWidth().padding(48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                    }
                    error?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = contentDirection(MaterialTheme.typography.bodyMedium))
                        if (image == null) OutlinedButton(enabled = !loading, onClick = { scope.launch { reload() } }) { Text("Retry") }
                    }
                    if (image != null) {
                        Text(
                            "Tap the page where you would tap, then send the taps.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Button(enabled = taps.isNotEmpty() && !working, onClick = { act(clicks = taps.toList()) }) { Text("Send ${taps.size} taps") }
                            OutlinedButton(enabled = taps.isNotEmpty() && !working, onClick = { taps.removeAt(taps.lastIndex) }) { Text("Undo") }
                            OutlinedButton(enabled = taps.isNotEmpty() && !working, onClick = { taps.clear() }) { Text("Clear") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(enabled = !working, onClick = { act(scroll = "up") }) { Icon(Icons.Default.ArrowUpward, "Scroll up") }
                            OutlinedButton(enabled = !working, onClick = { act(scroll = "down") }) { Icon(Icons.Default.ArrowDownward, "Scroll down") }
                            OutlinedButton(enabled = !working, onClick = { typing = true }) { Text("Type…") }
                            OutlinedButton(enabled = !working, onClick = { act(key = "Enter") }) { Text("Enter") }
                        }
                        // Types the login saved for this shop into the field tapped first; the value stays on the server.
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(enabled = !working, onClick = { act(clicks = taps.toList(), secret = "username") }) { Text("Insert username") }
                            OutlinedButton(enabled = !working, onClick = { act(clicks = taps.toList(), secret = "password") }) { Text("Insert password") }
                        }
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(modifier = Modifier.weight(1f), enabled = !working, onClick = { finish() }) {
                        if (working) CircularProgressIndicator(Modifier.size(18.dp)) else Icon(Icons.Default.Check, null, Modifier.size(18.dp))
                        Spacer(Modifier.size(6.dp))
                        Text("Solved — continue")
                    }
                    TextButton(enabled = !working, onClick = onClose) { Text("Cancel") }
                }
            }
        }
    }

    if (typing) {
        var text by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { typing = false },
            title = { Text("Type into the page") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    textStyle = contentDirection(MaterialTheme.typography.bodyLarge),
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(enabled = text.isNotEmpty(), onClick = {
                    typing = false
                    act(text = text)
                }) { Text("Send") }
            },
            dismissButton = { TextButton(onClick = { typing = false }) { Text("Cancel") } },
        )
    }
}
