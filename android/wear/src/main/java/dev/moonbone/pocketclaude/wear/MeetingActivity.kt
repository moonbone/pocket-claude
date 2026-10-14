package dev.moonbone.pocketclaude.wear

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.CircularProgressIndicator
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import dev.moonbone.pocketclaude.wear.ui.PocketTheme
import kotlinx.coroutines.delay

/**
 * Where the tile, the complication and the home button send a meeting
 * start/stop: asks the phone, shows its answer for a moment, and closes.
 */
class MeetingActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val start = intent.getBooleanExtra(EXTRA_START, PhoneRecording.current(this).since == null)
        setContent { PocketTheme { Toggle(start) } }
    }

    @androidx.compose.runtime.Composable
    private fun Toggle(start: Boolean) {
        var message by remember { mutableStateOf(if (start) "Starting on the phone…" else "Stopping…") }
        var done by remember { mutableStateOf(false) }
        var ok by remember { mutableStateOf(true) }
        LaunchedEffect(Unit) {
            val result = PhoneRecording.send(this@MeetingActivity, start)
            ok = result != null && result.error.isEmpty() && (result.since != null) == start
            message = when {
                result == null -> "The phone didn't answer. Is it nearby, with Pocket Claude installed?"
                result.error.isNotEmpty() -> result.error
                start && result.since != null -> "Recording on the phone"
                !start && result.since == null -> "Stopped. The phone is uploading it."
                else -> "The phone says: ${if (result.since != null) "still recording" else "not recording"}"
            }
            done = true
            if (ok) Buzz.reply(this@MeetingActivity) else Buzz.error(this@MeetingActivity)
            delay(if (ok) 1800 else 6000)
            finish()
        }
        Column(
            Modifier.fillMaxSize().padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (!done) CircularProgressIndicator(Modifier.size(36.dp))
            else Icon(
                painterResource(if (ok && start) R.drawable.ic_record else if (ok) R.drawable.ic_stop else R.drawable.ic_close),
                contentDescription = null,
                tint = if (ok && start) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.size(32.dp),
            )
            Text(message, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
        }
    }

    companion object {
        const val EXTRA_START = "start"

        fun intent(context: Context, start: Boolean? = null): Intent =
            Intent(context, MeetingActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .apply { start?.let { putExtra(EXTRA_START, it) } }
    }
}
