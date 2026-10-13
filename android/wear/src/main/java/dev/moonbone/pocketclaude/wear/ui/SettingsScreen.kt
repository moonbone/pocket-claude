package dev.moonbone.pocketclaude.wear.ui

import android.text.format.DateFormat
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import dev.moonbone.pocketclaude.wear.Api
import dev.moonbone.pocketclaude.wear.PhoneLink
import dev.moonbone.pocketclaude.wear.R
import dev.moonbone.pocketclaude.wear.Settings
import kotlinx.coroutines.launch
import java.util.Date

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val version by Settings.version.collectAsState()
    val settings = remember(version) { Settings(context) }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    fun run(working: String, block: suspend () -> String) {
        busy = true
        status = working
        scope.launch {
            status = try {
                block()
            } catch (e: Exception) {
                e.message ?: e.toString()
            }
            busy = false
        }
    }

    ScrollScreen { spec ->
        header("Settings", spec)
        if (settings.configured) {
            paragraph("Server: ${settings.serverUrl.substringAfter("://")}", small = true)
            paragraph("Token from the phone, ${DateFormat.getMediumDateFormat(context).format(Date(settings.syncedAt))}", dim = true, small = true)
        } else {
            paragraph("No token yet. On the phone, open Pocket Claude → Settings → Save & test, then tap below.", small = true)
        }
        item {
            MenuButton("Get from phone", R.drawable.ic_phone, spec, enabled = !busy) {
                run("Asking the phone…") {
                    if (PhoneLink.fetch(context)) "Got it ✓" else "No answer. Is Pocket Claude on the phone up to date, with the token saved?"
                }
            }
        }
        item {
            MenuButton("Test connection", R.drawable.ic_refresh, spec, enabled = !busy && settings.configured) {
                run("Testing…") {
                    Api(context).health()
                    "Server OK ✓"
                }
            }
        }
        if (status.isNotEmpty()) paragraph(status)
        item {
            MenuButton("Voice language", R.drawable.ic_translate, spec, secondary = if (settings.lang == "en") "English" else "עברית") {
                settings.lang = if (settings.lang == "en") "he" else "en"
            }
        }
        paragraph("Typed text and prompts are sent in their own language.", dim = true, small = true)
    }
}
