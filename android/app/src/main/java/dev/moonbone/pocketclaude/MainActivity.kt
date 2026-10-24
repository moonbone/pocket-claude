package dev.moonbone.pocketclaude

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.moonbone.pocketclaude.ui.HistoryScreen
import dev.moonbone.pocketclaude.ui.MeetingsScreen
import dev.moonbone.pocketclaude.ui.PocketTheme
import dev.moonbone.pocketclaude.ui.SettingsScreen
import dev.moonbone.pocketclaude.ui.TalkScreen

class MainActivity : ComponentActivity() {
    private lateinit var conversation: Conversation
    private val openMeeting = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        conversation = Conversation(this)
        if (savedInstanceState == null) openMeeting.value = intent.getStringExtra(EXTRA_MEETING)
        setContent { PocketTheme { App(conversation, openMeeting.value) { openMeeting.value = null } } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_MEETING)?.let { openMeeting.value = it }
    }

    companion object {
        const val EXTRA_MEETING = "meeting"
    }

    override fun onStop() {
        conversation.stop()
        super.onStop()
    }

    override fun onDestroy() {
        conversation.close()
        super.onDestroy()
    }
}

@Composable
private fun App(conversation: Conversation, openMeeting: String?, onMeetingOpened: () -> Unit) {
    val context = LocalContext.current
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        val wanted = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) askPermissions.launch(wanted.toTypedArray())
    }

    val tabs = listOf("Talk" to Icons.Default.Mic, "History" to Icons.Default.History, "Meetings" to Icons.Default.Groups, "Settings" to Icons.Default.Settings)
    // First run goes straight to Settings: nothing works without the token.
    var tab by rememberSaveable { mutableIntStateOf(if (Prefs(context).token.isEmpty()) 3 else 0) }
    LaunchedEffect(openMeeting) { if (openMeeting != null) tab = 2 }
    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(icon, label) }, label = { Text(label) })
                }
            }
        },
    ) { padding ->
        Box(Modifier.padding(padding).fillMaxSize()) {
            when (tab) {
                0 -> TalkScreen(conversation)
                1 -> HistoryScreen()
                2 -> MeetingsScreen(openMeeting, onMeetingOpened)
                else -> SettingsScreen()
            }
        }
    }
}
