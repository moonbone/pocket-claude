package dev.moonbone.pocketclaude

import android.app.assist.AssistStructure
import android.content.Context
import android.graphics.Bitmap
import java.io.ByteArrayOutputStream

/**
 * What was on screen when the assistant opened, as Android hands it to the
 * default assistant: the foreground app, its visible text, and a screenshot.
 * Sent only when the owner turns the Screen chip on.
 */
data class ScreenContext(val app: String = "", val text: String = "", val jpeg: ByteArray? = null) {
    val isEmpty get() = text.isBlank() && jpeg == null

    companion object {
        private const val MAX_TEXT = 8000
        private const val MAX_SIDE = 1280

        fun appLabel(context: Context, structure: AssistStructure): String {
            val pkg = structure.activityComponent?.packageName ?: return ""
            val label = runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrNull()
            return if (label != null && label != pkg) "$label ($pkg)" else pkg
        }

        /** The visible text, top to bottom as the view tree has it; descriptions stand in for icons without text. */
        fun text(structure: AssistStructure): String {
            val out = StringBuilder()
            var last = ""
            fun add(s: CharSequence?) {
                val line = s?.toString()?.trim().orEmpty()
                if (line.isEmpty() || line == last || out.length > MAX_TEXT) return
                out.append(line).append('\n')
                last = line
            }
            fun walk(node: AssistStructure.ViewNode) {
                if (node.visibility != android.view.View.VISIBLE) return
                if (!node.text.isNullOrBlank()) add(node.text) else add(node.contentDescription)
                for (i in 0 until node.childCount) walk(node.getChildAt(i))
            }
            for (i in 0 until structure.windowNodeCount) walk(structure.getWindowNodeAt(i).rootViewNode)
            return out.toString().take(MAX_TEXT)
        }

        /** Scaled down and JPEG-compressed: enough to read, small enough for mobile data. */
        fun jpeg(screenshot: Bitmap): ByteArray {
            val soft = if (screenshot.config == Bitmap.Config.HARDWARE) screenshot.copy(Bitmap.Config.ARGB_8888, false) else screenshot
            val scale = MAX_SIDE.toFloat() / maxOf(soft.width, soft.height)
            val sized = if (scale < 1f) Bitmap.createScaledBitmap(soft, (soft.width * scale).toInt(), (soft.height * scale).toInt(), true) else soft
            return ByteArrayOutputStream().use { out ->
                sized.compress(Bitmap.CompressFormat.JPEG, 75, out)
                out.toByteArray()
            }
        }
    }
}
