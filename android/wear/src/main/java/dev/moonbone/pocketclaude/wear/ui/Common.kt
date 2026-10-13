package dev.moonbone.pocketclaude.wear.ui

import android.app.Activity
import android.text.format.DateUtils
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight

// Claude's coral, lifted for a black watch face.
private val colors = ColorScheme(
    primary = Color(0xFFEFA088),
    primaryDim = Color(0xFFD97757),
    primaryContainer = Color(0xFF6E3220),
    onPrimary = Color(0xFF3D1406),
    onPrimaryContainer = Color(0xFFFFDBCF),
)

@Composable
fun PocketTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = colors, content = content)

/** A scrolling screen with the Wear M3 list effects; [edgeButton] hugs the bottom edge. */
@Composable
fun ScrollScreen(
    edgeButton: (@Composable BoxScope.() -> Unit)? = null,
    content: TransformingLazyColumnScope.(TransformationSpec) -> Unit,
) {
    val state = rememberTransformingLazyColumnState()
    val spec = rememberTransformationSpec()
    val list: @Composable BoxScope.(androidx.compose.foundation.layout.PaddingValues) -> Unit = { padding ->
        TransformingLazyColumn(state = state, contentPadding = padding) { content(spec) }
    }
    if (edgeButton != null) ScreenScaffold(scrollState = state, edgeButton = edgeButton, content = list)
    else ScreenScaffold(scrollState = state, content = list)
}

fun TransformingLazyColumnScope.header(title: String, spec: TransformationSpec) = item {
    ListHeader(Modifier.fillMaxWidth().transformedHeight(this, spec), transformation = SurfaceTransformation(spec)) { Text(title) }
}

/** Plain text in a list (long replies are split into paragraphs so each scrolls smoothly). */
fun TransformingLazyColumnScope.paragraph(text: String, dim: Boolean = false, small: Boolean = false) = item {
    Text(
        text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        color = if (dim) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        style = if (small) MaterialTheme.typography.bodySmall else MaterialTheme.typography.bodyMedium,
        textAlign = TextAlign.Start,
    )
}

@Composable
fun TransformingLazyColumnItemScope.MenuButton(
    label: String,
    @DrawableRes icon: Int?,
    spec: TransformationSpec,
    secondary: String? = null,
    enabled: Boolean = true,
    colors: ButtonColors = ButtonDefaults.filledTonalButtonColors(),
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        onLongClick = onLongClick,
        modifier = Modifier.fillMaxWidth().transformedHeight(this, spec),
        transformation = SurfaceTransformation(spec),
        enabled = enabled,
        colors = colors,
        secondaryLabel = secondary?.let { { Text(it, maxLines = 2) } },
        icon = icon?.let { { Icon(painterResource(it), contentDescription = null) } },
        label = { Text(label, maxLines = 2) },
    )
}

/** While the mic is open: a screen timeout would cut the recording mid-sentence. */
@Composable
fun KeepScreenOn() {
    val window = (LocalContext.current as? Activity)?.window
    DisposableEffect(window) {
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
}

fun ago(time: Long): String =
    DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE).toString()

fun paragraphs(text: String): List<String> = text.split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() }
