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
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Groups
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Checklist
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
import dev.moonbone.pocketclaude.ui.TasksScreen
import dev.moonbone.pocketclaude.tasks.InboxScanWorker
import dev.moonbone.pocketclaude.tasks.TaskReviewWorker

class MainActivity : ComponentActivity() {
    private lateinit var conversation: Conversation
    private val openMeeting = mutableStateOf<String?>(null)
    private val openTab = mutableStateOf<String?>(null)
    private val openTask = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        conversation = Conversation(this)
        TaskReviewWorker.schedule(this)
        InboxScanWorker.schedule(this)
        if (savedInstanceState == null) {
            openMeeting.value = intent.getStringExtra(EXTRA_MEETING)
            openTab.value = intent.getStringExtra(EXTRA_TAB)
            openTask.value = intent.getStringExtra(EXTRA_TASK)
        }
        setContent {
            PocketTheme {
                App(conversation, openMeeting.value, openTab.value, openTask.value) {
                    openMeeting.value = null
                    openTab.value = null
                    openTask.value = null
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra(EXTRA_MEETING)?.let { openMeeting.value = it }
        intent.getStringExtra(EXTRA_TAB)?.let { openTab.value = it }
        intent.getStringExtra(EXTRA_TASK)?.let { openTask.value = it }
    }

    companion object {
        const val EXTRA_MEETING = "meeting"
        const val EXTRA_TAB = "tab"
        const val TAB_TASKS = "tasks"
        const val EXTRA_TASK = "task"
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
private fun App(conversation: Conversation, openMeeting: String?, openTab: String?, openTask: String?, onOpened: () -> Unit) {
    val context = LocalContext.current
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        val wanted = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) askPermissions.launch(wanted.toTypedArray())
    }

    val tabs = listOf(
        "Talk" to Icons.Default.Mic,
        "Tasks" to Icons.Default.Checklist,
        "History" to Icons.Default.History,
        "Meetings" to Icons.Default.Groups,
        "Settings" to Icons.Default.Settings,
    )
    // First run goes straight to Settings: nothing works without the token.
    var tab by rememberSaveable { mutableIntStateOf(if (Prefs(context).token.isEmpty()) 4 else 0) }
    LaunchedEffect(openMeeting) { if (openMeeting != null) tab = 3 }
    LaunchedEffect(openTab) {
        if (openTab == MainActivity.TAB_TASKS) {
            tab = 1
            // A task to open is taken (and cleared) by TasksScreen.
            if (openTask == null) onOpened()
        }
    }
    Scaffold(
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(selected = tab == i, onClick = { tab = i }, icon = { Icon(icon, label) }, label = { Text(label) })
                }
            }
        },
    ) { padding ->
        // Consumed, so a screen's imePadding() only adds what the bottom bar doesn't already cover.
        Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
            when (tab) {
                0 -> TalkScreen(conversation)
                1 -> TasksScreen(openTask, onOpened)
                2 -> HistoryScreen()
                3 -> MeetingsScreen(openMeeting, onOpened)
                else -> SettingsScreen()
            }
        }
    }
}
