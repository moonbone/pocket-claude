package dev.moonbone.pocketclaude.ui

import android.content.Intent
import android.provider.Settings
import dev.moonbone.pocketclaude.DEFAULT_HOME_URL
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.moonbone.pocketclaude.Api
import dev.moonbone.pocketclaude.Prefs
import dev.moonbone.pocketclaude.WearSync
import dev.moonbone.pocketclaude.agent.Places
import dev.moonbone.pocketclaude.agent.ReminderAlarms
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun dayPassText(prefs: Prefs): String {
    val expires = prefs.jwtExpires
    if (prefs.jwt.isEmpty() || expires <= System.currentTimeMillis() / 1000) {
        return "Day pass: none. The app works only with a day pass, and gets one on home Wi-Fi."
    }
    return "Day pass: valid until ${SimpleDateFormat("EEE HH:mm", Locale.getDefault()).format(Date(expires * 1000))}"
}

@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(prefs.serverUrl) }
    var token by remember { mutableStateOf(prefs.token) }
    var homeUrl by remember { mutableStateOf(prefs.homeUrl) }
    var dayPass by remember { mutableStateOf(dayPassText(prefs)) }
    var showToken by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var taskSuggestions by remember { mutableStateOf(prefs.taskSuggestions) }
    var inboxScan by remember { mutableStateOf(prefs.inboxScan) }
    var agentNotifications by remember { mutableStateOf(prefs.agentNotifications) }
    val api = remember { Api(context) }
    val agentState by AgentStore.state
    val agentMissing by AgentStore.noAgent
    var toggling by remember { mutableStateOf(false) }
    var places by remember { mutableStateOf(Places.load(context)) }
    // The switch shows the server's value, so it's loaded fresh when Settings opens.
    LaunchedEffect(Unit) { AgentStore.refresh(context) }

    Column(
        Modifier.padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Assistant", style = MaterialTheme.typography.titleMedium)
        val agent = agentState
        when {
            agentMissing -> Text("This server has no assistant.", style = MaterialTheme.typography.bodySmall)
            agent != null -> Row(verticalAlignment = Alignment.CenterVertically) {
                Text("The assistant runs on its own", modifier = Modifier.weight(1f))
                Switch(checked = agent.enabled, enabled = !toggling, onCheckedChange = { on ->
                    toggling = true
                    scope.launch {
                        try {
                            api.setAgentEnabled(on)
                            AgentStore.update { it.copy(enabled = on) }
                        } catch (e: Exception) {
                            status = e.message ?: e.toString()
                        }
                        toggling = false
                    }
                })
            }
            else -> AgentStore.error.value?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Assistant notifications: approvals, reminders, what it flags", modifier = Modifier.weight(1f))
            Switch(checked = agentNotifications, onCheckedChange = {
                agentNotifications = it
                prefs.agentNotifications = it
                // Off also takes back the reminder alarms already set.
                if (!it) ReminderAlarms.sync(context, emptyList())
            })
        }
        Text("Places for reminders", style = MaterialTheme.typography.titleSmall)
        PlacesSection(places, onPlaces = { places = it })

        Text("Server", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        OutlinedTextField(
            value = url,
            onValueChange = { url = it },
            label = { Text("Server URL") },
            supportingText = { Text("Default: the CloudFront https URL (works anywhere). On home Wi-Fi $DEFAULT_HOME_URL also works.") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = token,
            onValueChange = { token = it },
            label = { Text("Token") },
            supportingText = { Text("POCKET_TOKEN from server/.env on the laptop. Only sent to the home network URL, to get a day pass.") },
            singleLine = true,
            visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showToken = !showToken }) {
                    Icon(if (showToken) Icons.Default.VisibilityOff else Icons.Default.Visibility, "Show token")
                }
            },
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = homeUrl,
            onValueChange = { homeUrl = it },
            label = { Text("Home network URL") },
            supportingText = { Text("The laptop on home Wi-Fi. A day pass (JWT) can only be gotten here, and is then used anywhere.") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Button(onClick = {
                prefs.serverUrl = url
                prefs.homeUrl = homeUrl
                if (token.trim() != prefs.token) prefs.jwt = ""
                prefs.token = token
                // Try for a day pass right away.
                prefs.jwtLastTry = 0
                WearSync.push(context)
                url = prefs.serverUrl
                homeUrl = prefs.homeUrl
                status = "Testing…"
                scope.launch {
                    status = try {
                        Api(context).health()
                        "Saved — connected ✓"
                    } catch (e: Exception) {
                        "Saved, but: ${e.message ?: e}"
                    }
                    dayPass = dayPassText(prefs)
                }
            }) { Text("Save & test") }
        }
        if (status.isNotEmpty()) Text(status)
        Text(dayPass, style = MaterialTheme.typography.bodySmall)

        Text("Tasks", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Hourly suggestions from Claude (08:00–21:00)", modifier = Modifier.weight(1f))
            Switch(checked = taskSuggestions, onCheckedChange = { taskSuggestions = it; prefs.taskSuggestions = it })
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Tasks from my Gmail inbox (08:00 and 18:00)", modifier = Modifier.weight(1f))
            Switch(checked = inboxScan, onCheckedChange = { inboxScan = it; prefs.inboxScan = it })
        }

        Text("Digital assistant app", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 12.dp))
        Text("Set Pocket Claude as the default digital assistant app to open it with a long press on the power button.")
        OutlinedButton(onClick = {
            context.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }) { Text("Open assistant settings") }
    }
}
