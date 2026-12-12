package dev.moonbone.pocketclaude

import android.Manifest
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Alarm
import androidx.compose.material.icons.filled.Psychology
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.graphics.vector.ImageVector
import dev.moonbone.pocketclaude.ui.INBOX
import dev.moonbone.pocketclaude.ui.InboxScreen
import dev.moonbone.pocketclaude.ui.LocalOpenOverlay
import dev.moonbone.pocketclaude.ui.MemoryScreen
import dev.moonbone.pocketclaude.ui.Overlay
import dev.moonbone.pocketclaude.ui.OverlayScreen
import dev.moonbone.pocketclaude.ui.PaymentsScreen
import dev.moonbone.pocketclaude.ui.RemindersScreen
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
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import dev.moonbone.pocketclaude.agent.AgentSyncWorker
import dev.moonbone.pocketclaude.ui.AgentScreen
import dev.moonbone.pocketclaude.ui.HistoryScreen
import dev.moonbone.pocketclaude.ui.MeetingsScreen
import dev.moonbone.pocketclaude.ui.PocketTheme
import dev.moonbone.pocketclaude.ui.SettingsScreen
import dev.moonbone.pocketclaude.ui.RoutinesScreen
import dev.moonbone.pocketclaude.ui.UsageScreen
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
        AgentSyncWorker.schedule(this)
        if (savedInstanceState == null) {
            openMeeting.value = intent.getStringExtra(EXTRA_MEETING)
            openTab.value = intent.getStringExtra(EXTRA_TAB)
            openTask.value = intent.getStringExtra(EXTRA_TASK)
        }
        setContent {
            PocketTheme {
                App(
                    conversation,
                    openMeeting.value,
                    openTab.value,
                    openTask.value,
                    // A task the assistant mentions opens on the Tasks tab, as a notification would open it.
                    onOpenTask = {
                        openTask.value = it
                        openTab.value = TAB_TASKS
                    },
                ) {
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
        const val TAB_AGENT = "agent"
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

/** The bottom bar's tabs, in order: the assistant and its parts, then tasks. */
private enum class Tab(val label: String, val icon: ImageVector) {
    Assistant("Assistant", Icons.Default.AutoAwesome),
    Tasks("Tasks", Icons.Default.Checklist),
    Reminders("Reminders", Icons.Default.Alarm),
    Memory("Memory", Icons.Default.Psychology),
    Payments("Payments", Icons.AutoMirrored.Filled.ReceiptLong),
}

@Composable
private fun App(
    conversation: Conversation,
    openMeeting: String?,
    openTab: String?,
    openTask: String?,
    onOpenTask: (String) -> Unit,
    onOpened: () -> Unit,
) {
    val context = LocalContext.current
    val askPermissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
    LaunchedEffect(Unit) {
        val wanted = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.filter { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) askPermissions.launch(wanted.toTypedArray())
    }

    var tab by rememberSaveable { mutableStateOf(Tab.Assistant) }
    // A screen from the ⋮ menu, over the tabs. First run opens Settings: nothing works without the token.
    var overlay by rememberSaveable { mutableStateOf(if (Prefs(context).token.isEmpty()) Overlay.Settings else null) }
    LaunchedEffect(openMeeting) { if (openMeeting != null) overlay = Overlay.Meetings }
    LaunchedEffect(openTab, openTask) {
        when (openTab) {
            MainActivity.TAB_TASKS -> {
                tab = Tab.Tasks
                if (openTask == INBOX) {
                    overlay = Overlay.Inbox
                    onOpened()
                } else {
                    overlay = null
                    // A task to open is taken (and cleared) by TasksScreen.
                    if (openTask == null) onOpened()
                }
            }
            MainActivity.TAB_AGENT -> {
                tab = Tab.Assistant
                overlay = null
                onOpened()
            }
        }
    }
    // Each tab keeps its state (a draft, an open task) while another tab or an overlay is shown.
    val saved = rememberSaveableStateHolder()
    val closeOverlay = { overlay = null }

    CompositionLocalProvider(LocalOpenOverlay provides { overlay = it }) {
        when (val o = overlay) {
            Overlay.Inbox -> Surface(Modifier.fillMaxSize()) {
                // It has its own top bar with a back arrow, as it has inside the Tasks tab.
                Box(Modifier.navigationBarsPadding()) { InboxScreen(onBack = closeOverlay) }
            }
            null -> Scaffold(
                bottomBar = {
                    NavigationBar {
                        Tab.entries.forEach { t ->
                            NavigationBarItem(selected = tab == t, onClick = { tab = t }, icon = { Icon(t.icon, t.label) }, label = { Text(t.label) })
                        }
                    }
                },
                // Each tab's own top bar takes the status bar; the bottom bar takes the navigation bar.
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
            ) { padding ->
                // Consumed, so a screen's imePadding() only adds what the bottom bar doesn't already cover.
                Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
                    saved.SaveableStateProvider(tab.name) {
                        when (tab) {
                            Tab.Assistant -> AgentScreen(onOpenTask)
                            Tab.Tasks -> TasksScreen(openTask, onOpened)
                            Tab.Reminders -> RemindersScreen()
                            Tab.Memory -> MemoryScreen()
                            Tab.Payments -> PaymentsScreen()
                        }
                    }
                }
            }
            else -> OverlayScreen(o.title, onBack = closeOverlay) {
                when (o) {
                    Overlay.Talk -> TalkScreen(conversation)
                    Overlay.History -> HistoryScreen()
                    Overlay.Meetings -> MeetingsScreen(openMeeting, onOpened)
                    Overlay.Usage -> UsageScreen()
                    Overlay.Routines -> RoutinesScreen()
                    else -> SettingsScreen()
                }
            }
        }
    }
}
