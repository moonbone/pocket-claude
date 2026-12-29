package dev.moonbone.pocketclaude.keep

import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.KeepList
import dev.moonbone.pocketclaude.ui.PocketTheme
import dev.moonbone.pocketclaude.ui.contentDirection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * Share a photo of a handwritten list to Pocket Claude: Claude reads the items, the owner sees
 * them here next to the photo, corrects or unticks any it got wrong, and only "Add to Keep" sends them on. Adding takes a
 * few minutes on the computer, so [KeepAddWorker] waits for it and notifies.
 */
class KeepShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val uri = sharedImage(intent)
        if (uri == null) {
            finish()
            return
        }
        setContent { PocketTheme { Surface(Modifier.fillMaxSize()) { KeepShare(uri) } } }
    }

    private fun sharedImage(intent: Intent): Uri? {
        if (intent.action != Intent.ACTION_SEND || intent.type?.startsWith("image/") != true) return null
        return if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
    }

    /** The photo, upright and small enough to show and send: plenty for handwriting. */
    private fun loadPhoto(uri: Uri): Bitmap {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_SIDE) sample *= 2
        val bitmap = contentResolver.openInputStream(uri)?.use {
            BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
        } ?: throw IOException("Couldn't open the photo")
        // A camera saves the picture as the sensor saw it and notes the turn in EXIF, which
        // BitmapFactory ignores and the JPEG we send wouldn't have.
        val degrees = when (
            runCatching {
                contentResolver.openInputStream(uri)?.use {
                    ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                }
            }.getOrNull()
        ) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees) }, true)
    }

    private fun jpeg(photo: Bitmap): ByteArray =
        ByteArrayOutputStream().also { photo.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()

    @Composable
    private fun KeepShare(uri: Uri) {
        val api = remember { Api(this) }
        val scope = rememberCoroutineScope()
        var photo by remember { mutableStateOf<Bitmap?>(null) }
        var list by remember { mutableStateOf<KeepList?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var sending by remember { mutableStateOf(false) }
        val unticked = remember { mutableStateListOf<Int>() }
        // What the owner typed instead of what Claude read, by index.
        val edits = remember { mutableStateMapOf<Int, String>() }
        var editing by remember { mutableStateOf<Int?>(null) }
        var sendError by remember { mutableStateOf<String?>(null) }

        // An emptied item is one the owner doesn't want.
        fun closeEdit() {
            val i = editing ?: return
            editing = null
            val typed = edits[i]?.trim() ?: return
            if (typed.isEmpty()) {
                edits.remove(i)
                if (i !in unticked) unticked += i
            } else if (typed == list?.items?.get(i)) {
                edits.remove(i)
            }
        }
        BackHandler(enabled = editing != null) { closeEdit() }

        LaunchedEffect(uri) {
            try {
                val loaded = withContext(Dispatchers.IO) { loadPhoto(uri) }
                photo = loaded
                var current = api.uploadKeepPhoto(withContext(Dispatchers.IO) { jpeg(loaded) })
                val deadline = System.currentTimeMillis() + 4 * 60_000
                while (current.status == "reading" && System.currentTimeMillis() < deadline) {
                    delay(2000)
                    current = api.keepList(current.id)
                }
                if (current.status == "ready") list = current else error = current.error ?: "Claude couldn't read the list"
            } catch (e: Exception) {
                error = e.message ?: e.toString()
            }
        }

        val content: @Composable (Modifier) -> Unit = { modifier ->
            Column(modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val shown = list
                Text(if (shown != null) "Add to “${shown.note}” in Keep" else "Photo to Keep", style = MaterialTheme.typography.titleLarge)
                when {
                    error != null -> {
                        Text(error!!, style = MaterialTheme.typography.bodyMedium)
                        OutlinedButton(onClick = { finish() }) { Text("Close") }
                    }
                    shown == null -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        CircularProgressIndicator()
                        Text("Claude is reading the list…")
                    }
                    else -> {
                        Text("Untick what you don't want, and tap the pencil to correct an item.", style = MaterialTheme.typography.bodyMedium)
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 4.dp)) {
                            itemsIndexed(shown.items) { i, item ->
                                val ticked = i !in unticked
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.fillMaxWidth().clickable { if (ticked) unticked += i else unticked -= i },
                                ) {
                                    Checkbox(checked = ticked, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                                    if (editing == i) {
                                        ItemField(edits[i] ?: item, { edits[i] = it }, { closeEdit() }, Modifier.weight(1f))
                                    } else {
                                        Column(Modifier.weight(1f)) {
                                            Text(edits[i] ?: item, style = MaterialTheme.typography.bodyLarge)
                                            if (i in edits) {
                                                Text("Claude read: $item", style = MaterialTheme.typography.bodySmall)
                                            } else if (item in shown.unsure) {
                                                Text("Not sure of the handwriting", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                                            }
                                        }
                                        IconButton(enabled = !sending, onClick = {
                                            closeEdit()
                                            unticked -= i
                                            editing = i
                                        }) { Icon(Icons.Default.Edit, "Correct this item") }
                                    }
                                }
                            }
                        }
                        if (shown.crossedOut.isNotEmpty()) {
                            Text("Left out (crossed out): ${shown.crossedOut.joinToString(", ")}", style = MaterialTheme.typography.bodySmall)
                        }
                        sendError?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error) }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                enabled = !sending && unticked.size < shown.items.size,
                                onClick = {
                                    closeEdit()
                                    if (unticked.size == shown.items.size) return@Button
                                    sending = true
                                    sendError = null
                                    scope.launch {
                                        try {
                                            api.approveKeepList(shown.id, unticked.toList(), edits.filterKeys { it !in unticked })
                                            KeepAddWorker.start(this@KeepShareActivity, shown.id)
                                            Toast.makeText(this@KeepShareActivity, "Adding to Keep. You'll get a notification.", Toast.LENGTH_LONG).show()
                                            finish()
                                        } catch (e: Exception) {
                                            // The screen stays, with what the owner corrected.
                                            sendError = e.message ?: e.toString()
                                            sending = false
                                        }
                                    }
                                },
                            ) { Text("Add to Keep") }
                            OutlinedButton(
                                enabled = !sending,
                                onClick = {
                                    scope.launch {
                                        runCatching { api.dismissKeepList(shown.id) }
                                        finish()
                                    }
                                },
                            ) { Text("Cancel") }
                        }
                    }
                }
            }
        }
        val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
        Box(Modifier.fillMaxSize().safeDrawingPadding().padding(16.dp)) {
            val shot = photo
            when {
                shot == null -> content(Modifier.fillMaxSize())
                // Not by the space left: the keyboard takes some of it while an item is corrected.
                landscape -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    ZoomablePhoto(shot, Modifier.weight(1f).fillMaxHeight())
                    content(Modifier.weight(1f).fillMaxHeight())
                }
                else -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    ZoomablePhoto(shot, Modifier.weight(2f).fillMaxWidth())
                    content(Modifier.weight(3f).fillMaxWidth())
                }
            }
        }
    }

    /** One item being corrected, in its place in the list so the photo stays in sight. */
    @Composable
    private fun ItemField(text: String, onText: (String) -> Unit, onDone: () -> Unit, modifier: Modifier) {
        var value by remember { mutableStateOf(TextFieldValue(text, TextRange(text.length))) }
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        OutlinedTextField(
            value = value,
            onValueChange = { new ->
                // What the server takes for an item (cleanItem in keep.js).
                if (new.text.length <= MAX_ITEM && new.text.none { it in "<>`{}\\" }) {
                    value = new
                    onText(new.text)
                }
            },
            singleLine = true,
            textStyle = contentDirection(MaterialTheme.typography.bodyLarge),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            trailingIcon = { IconButton(onClick = onDone) { Icon(Icons.Default.Check, "Done") } },
            modifier = modifier.focusRequester(focus),
        )
    }

    /** The photo, whole at first; pinch or double-tap to read the handwriting, drag to move. */
    @Composable
    private fun ZoomablePhoto(photo: Bitmap, modifier: Modifier) {
        val image = remember(photo) { photo.asImageBitmap() }
        var scale by remember { mutableStateOf(1f) }
        var offset by remember { mutableStateOf(Offset.Zero) }

        // Zooms so that the point under the fingers stays there, and keeps the photo in view.
        fun zoom(size: IntSize, at: Offset, pan: Offset, to: Float) {
            val next = to.coerceIn(1f, MAX_ZOOM)
            val fromCenter = at - Offset(size.width / 2f, size.height / 2f)
            val moved = fromCenter - (fromCenter - offset) * (next / scale) + pan
            val maxX = size.width * (next - 1) / 2
            val maxY = size.height * (next - 1) / 2
            offset = Offset(moved.x.coerceIn(-maxX, maxX), moved.y.coerceIn(-maxY, maxY))
            scale = next
        }
        Image(
            image,
            "The photo of the list",
            contentScale = ContentScale.Fit,
            modifier = modifier
                .clip(MaterialTheme.shapes.medium)
                .pointerInput(photo) { detectTransformGestures { at, pan, by, _ -> zoom(size, at, pan, scale * by) } }
                .pointerInput(photo) { detectTapGestures(onDoubleTap = { zoom(size, it, Offset.Zero, if (scale > 1f) 1f else DOUBLE_TAP_ZOOM) }) }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }

    companion object {
        private const val MAX_SIDE = 2048
        private const val MAX_ITEM = 60
        private const val MAX_ZOOM = 6f
        private const val DOUBLE_TAP_ZOOM = 2.5f
    }
}
