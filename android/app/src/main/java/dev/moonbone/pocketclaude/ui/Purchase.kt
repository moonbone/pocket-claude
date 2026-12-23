package dev.moonbone.pocketclaude.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.agent.AgentAction
import dev.moonbone.pocketclaude.agent.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// The purchase cards. The screenshots are what the assistant's browser actually showed, so they
// come first and are the thing to check; what the assistant read off the page is secondary, since
// a model wrote it. Everything a model wrote is plain text, never a tappable link.

/** A string list from the payload ("shots", "orderShots"); anything that isn't a string is skipped. */
internal fun AgentAction.names(key: String): List<String> =
    (payload[key] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content }

/** The cart: the shop, the screenshots, then what the assistant read from them, then the request. */
@Composable
internal fun PurchaseDetails(a: AgentAction) {
    val host = a.field("host")
    // A bill from the inbox: the payment page's link came from that email.
    val bill = a.payload["bill"] as? JsonObject
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(if (bill != null) "Payment page" else "Shop", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SelectionContainer {
            Text(host.ifBlank { "(no shop given)" }, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        }
    }
    if (bill != null) {
        // Who sent it, as Gmail gave it: the main thing to check before paying a bill from an email.
        Field("Bill from (the email's sender)", bill["from"].text())
        Field("Email subject", bill["subject"].text())
        // The email's link went through these first (a mail tracking service, usually).
        (bill["via"] as? JsonArray)?.joinToString(" → ") { it.text() }?.takeIf { it.isNotBlank() }?.let { Field("The link went through", "$it → ${a.field("host")}") }
        val details = listOfNotNull(
            bill["payee"].text().takeIf { it.isNotBlank() }?.let { "To: $it" },
            bill["invoice"].text().takeIf { it.isNotBlank() }?.let { "Invoice $it" },
            bill["amountInMail"].text().takeIf { it.isNotBlank() }?.let { "Amount in the email: $it ${bill["currency"].text()}".trim() },
            bill["due"].text().takeIf { it.isNotBlank() }?.let { "Due $it" },
        )
        if (details.isNotEmpty()) Field("The bill", details.joinToString("\n"))
        if (bill["mismatch"].text() == "true") {
            WarningLine("The payment page isn't on the sender's domain. Payment services often are; still, check it's the real one before paying.")
        }
    }
    if (a.field("newShop") == "true") {
        WarningLine(
            if (bill != null) "You haven't paid on this site through the assistant before — check the address is the real one"
            else "A shop you haven't bought from through the assistant before — check the address is the real shop",
        )
    }
    ShotRow(ShotSource("purchases", a.field("purchaseId")), a.names("shots"))
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val secondary = MaterialTheme.typography.bodySmall
        val color = MaterialTheme.colorScheme.onSurfaceVariant
        Text("As the assistant read it:", style = MaterialTheme.typography.labelMedium, color = color)
        SelectionContainer {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                (a.payload["items"] as? JsonArray).orEmpty().forEach { item ->
                    val o = item as? JsonObject ?: return@forEach
                    val quantity = o["quantity"].text().ifBlank { "1" }
                    val price = o["price"].text()
                    Text(
                        "${o["name"].text()} × $quantity" + if (price.isNotBlank()) " — $price" else "",
                        style = contentDirection(secondary),
                        color = color,
                    )
                }
                val shipping = a.payload["shipping"] as? JsonObject
                if (shipping != null) {
                    shipping["address"].text().takeIf { it.isNotBlank() }?.let { Text("Ship to: $it", style = contentDirection(secondary), color = color) }
                    val method = shipping["method"].text()
                    val cost = shipping["cost"].text()
                    if (method.isNotBlank() || cost.isNotBlank()) {
                        Text("Shipping: " + listOf(method, cost).filter { it.isNotBlank() }.joinToString(" — "), style = contentDirection(secondary), color = color)
                    }
                }
                Text("Total: ${a.field("total")} ${a.field("currency")}".trim(), style = secondary, fontWeight = FontWeight.Bold, color = color)
            }
        }
    }
    Field("Your request", a.field("request"))
}

/** After ordering: the confirmation page as the browser showed it. */
@Composable
internal fun PurchaseOrderShots(a: AgentAction) {
    val shots = a.names("orderShots")
    if (shots.isNotEmpty()) ShotRow(ShotSource("purchases", a.field("purchaseId")), shots, label = "The order page")
}

@Composable
internal fun WarningLine(text: String) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = CardDefaults.shape, modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(Icons.Default.Warning, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onErrorContainer)
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer)
        }
    }
}

/**
 * The shop's sign-in: the owner's username and password, held only in this card's memory (not
 * saveable state, so they never reach a saved-instance bundle) and cleared as soon as they're sent.
 */
@Composable
internal fun PurchaseLoginFields(
    host: String,
    username: String,
    password: String,
    opLink: String,
    enabled: Boolean,
    onUsername: (String) -> Unit,
    onPassword: (String) -> Unit,
    onOpLink: (String) -> Unit,
) {
    var shown by remember { mutableStateOf(false) }
    Text("Sign in to $host so the assistant can continue", style = MaterialTheme.typography.titleSmall)
    OutlinedTextField(
        value = username,
        onValueChange = onUsername,
        label = { Text("Username or email") },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = password,
        onValueChange = onPassword,
        label = { Text("Password") },
        enabled = enabled,
        singleLine = true,
        visualTransformation = if (shown) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        trailingIcon = {
            IconButton(onClick = { shown = !shown }) {
                Icon(if (shown) Icons.Default.VisibilityOff else Icons.Default.Visibility, if (shown) "Hide the password" else "Show the password")
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
    // Or a 1Password share link: the computer opens it and reads the two fields itself.
    OutlinedTextField(
        value = opLink,
        onValueChange = onOpLink,
        label = { Text("Or a 1Password share link") },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
    Text(
        "Saved on your computer only for $host; used only by the assistant's runs there.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun PurchaseCodeField(host: String, code: String, enabled: Boolean, onCode: (String) -> Unit) {
    Text("$host sent a verification code", style = MaterialTheme.typography.titleSmall)
    OutlinedTextField(
        value = code,
        onValueChange = onCode,
        label = { Text("Code") },
        enabled = enabled,
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Where a card's screenshots are served from: /agent/{dir}/{id}/shots/{name}. */
internal data class ShotSource(val dir: String, val id: String)

/**
 * Decoded screenshots, by "dir/id/name". Screenshots are big, so the cache is bounded by
 * bytes; a shot that drops out is fetched again when it's shown again.
 */
internal object Shots {
    val cache = object : LruCache<String, ImageBitmap>(48 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }

    /** Never more than about 12 megapixels: a full-page shot can be very tall, and a bitmap that big can't be drawn. */
    fun decode(bytes: ByteArray): ImageBitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > 12_000_000L || bounds.outHeight / sample > 8192) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
    }
}

private sealed interface ShotState {
    data object Loading : ShotState
    data object Failed : ShotState
    data class Ready(val image: ImageBitmap) : ShotState
}

@Composable
private fun rememberShot(source: ShotSource, name: String): ShotState {
    val context = LocalContext.current
    val key = "${source.dir}/${source.id}/$name"
    return produceState<ShotState>(Shots.cache.get(key)?.let { ShotState.Ready(it) } ?: ShotState.Loading, key) {
        if (value is ShotState.Ready) return@produceState
        value = try {
            val bytes = Api(context).agentShot(source.dir, source.id, name)
            val image = withContext(Dispatchers.Default) { Shots.decode(bytes) }
            if (image != null) {
                Shots.cache.put(key, image)
                ShotState.Ready(image)
            } else {
                ShotState.Failed
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            ShotState.Failed
        }
    }.value
}

/** The screenshots as a row of thumbnails; a tap opens the full-screen viewer at that one. */
@Composable
internal fun ShotRow(source: ShotSource, names: List<String>, label: String = "What the browser showed") {
    if (source.id.isBlank() || names.isEmpty()) return
    var open by remember { mutableStateOf<Int?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            names.forEachIndexed { i, name ->
                Box(
                    Modifier
                        .size(width = 96.dp, height = 160.dp)
                        .clip(CardDefaults.shape)
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .clickable { open = i },
                    contentAlignment = Alignment.Center,
                ) {
                    ShotImage(source, name, ContentScale.Crop, Alignment.TopCenter, Modifier.fillMaxSize())
                }
            }
        }
    }
    open?.let { start -> ShotViewer(source, names, start) { open = null } }
}

@Composable
private fun ShotImage(source: ShotSource, name: String, scale: ContentScale, alignment: Alignment, modifier: Modifier, dark: Boolean = false) {
    when (val s = rememberShot(source, name)) {
        ShotState.Loading -> CircularProgressIndicator(Modifier.size(24.dp))
        ShotState.Failed -> Text(
            "Couldn't load the screenshot",
            style = MaterialTheme.typography.bodySmall,
            color = if (dark) Color.White else MaterialTheme.colorScheme.error,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(8.dp),
        )
        is ShotState.Ready -> Image(s.image, name, modifier, alignment = alignment, contentScale = scale)
    }
}

/**
 * Full screen, one shot per page. Pinch or double-tap to zoom; while a page is zoomed, a drag
 * pans it instead of turning the page, and the arrows still move between shots.
 */
@Composable
private fun ShotViewer(source: ShotSource, names: List<String>, start: Int, onClose: () -> Unit) {
    val pager = rememberPagerState(initialPage = start) { names.size }
    val zoomed = remember { mutableStateMapOf<Int, Boolean>() }
    val scope = rememberCoroutineScope()
    val onDark = IconButtonDefaults.iconButtonColors(contentColor = Color.White)
    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            HorizontalPager(pager, userScrollEnabled = zoomed[pager.currentPage] != true, modifier = Modifier.fillMaxSize()) { page ->
                ZoomableShot(source, names[page]) { zoomed[page] = it }
            }
            Row(Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("${pager.currentPage + 1} / ${names.size}", color = Color.White, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 8.dp).weight(1f))
                IconButton(onClick = onClose, colors = onDark) { Icon(Icons.Default.Close, "Close") }
            }
            if (pager.currentPage > 0) {
                IconButton(
                    onClick = { scope.launch { pager.animateScrollToPage(pager.currentPage - 1) } },
                    colors = onDark,
                    modifier = Modifier.align(Alignment.CenterStart),
                ) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, "Previous screenshot") }
            }
            if (pager.currentPage < names.size - 1) {
                IconButton(
                    onClick = { scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } },
                    colors = onDark,
                    modifier = Modifier.align(Alignment.CenterEnd),
                ) { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, "Next screenshot") }
            }
        }
    }
}

// transformable's canPan is what lets a drag on an unzoomed shot turn the page instead of panning.
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ZoomableShot(source: ShotSource, name: String, onZoomed: (Boolean) -> Unit) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var size by remember { mutableStateOf(IntSize.Zero) }
    // Keep the zoomed image covering the screen: it may move at most by what it overflows.
    fun clamp(o: Offset, s: Float): Offset {
        val maxX = size.width * (s - 1) / 2
        val maxY = size.height * (s - 1) / 2
        return Offset(o.x.coerceIn(-maxX, maxX), o.y.coerceIn(-maxY, maxY))
    }
    fun set(s: Float, o: Offset) {
        scale = s
        offset = clamp(o, s)
        onZoomed(s > 1f)
    }
    val transform = rememberTransformableState { zoom, pan, _ ->
        val s = (scale * zoom).coerceIn(1f, 8f)
        set(s, if (s == 1f) Offset.Zero else offset + pan)
    }
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { if (scale > 1f) set(1f, Offset.Zero) else set(2.5f, Offset.Zero) }) }
            .transformable(transform, canPan = { scale > 1f }),
        contentAlignment = Alignment.Center,
    ) {
        ShotImage(
            source,
            name,
            ContentScale.Fit,
            Alignment.Center,
            Modifier.fillMaxSize().graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            },
            dark = true,
        )
    }
}
