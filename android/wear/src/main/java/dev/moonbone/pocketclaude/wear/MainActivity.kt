package dev.moonbone.pocketclaude.wear

import android.Manifest
import android.app.RemoteInput
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.navigation.NavBackStackEntry
import androidx.wear.compose.material3.AppScaffold
import androidx.wear.compose.navigation.SwipeDismissableNavHost
import androidx.wear.compose.navigation.composable
import androidx.wear.compose.navigation.rememberSwipeDismissableNavController
import androidx.wear.input.RemoteInputIntentHelper
import androidx.wear.input.wearableExtender
import dev.moonbone.pocketclaude.wear.ui.ActionDetailScreen
import dev.moonbone.pocketclaude.wear.ui.ActionsScreen
import dev.moonbone.pocketclaude.wear.ui.AskScreen
import dev.moonbone.pocketclaude.wear.ui.HistoryDetailScreen
import dev.moonbone.pocketclaude.wear.ui.HistoryScreen
import dev.moonbone.pocketclaude.wear.ui.HomeScreen
import dev.moonbone.pocketclaude.wear.ui.PocketTheme
import dev.moonbone.pocketclaude.wear.ui.PromptsScreen
import dev.moonbone.pocketclaude.wear.ui.SettingsScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    /** Tile, complication and notification taps, handled once the UI is up. */
    private val launches = MutableStateFlow<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) launches.value = intent
        setContent { PocketTheme { WearApp(launches) } }
        // A token published before this app was installed is already on the watch; pick it up quietly.
        if (!Settings(this).configured) AppScope.launch { runCatching { PhoneLink.pull(applicationContext) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        launches.value = intent
    }

    override fun onStart() {
        super.onStart()
        Ask.visible = true
    }

    override fun onStop() {
        Ask.visible = false
        // The mic is cut off in the background anyway; a request already sent keeps going.
        Ask.cancelListening()
        super.onStop()
    }

    companion object {
        const val EXTRA_ACTION = "action"
        const val ACTION_TALK = "talk"
        const val EXTRA_PROMPT = "prompt"
        const val EXTRA_HISTORY = "history"
        private const val KEY_TEXT = "text"
    }

    @Composable
    private fun WearApp(launches: MutableStateFlow<Intent?>) {
        val context = LocalContext.current
        val nav = rememberSwipeDismissableNavController()

        fun showAsk() = nav.navigate("ask") {
            popUpTo("home")
            launchSingleTop = true
        }

        // Denied: listen() then shows that the permission is missing.
        val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { Ask.listen(context) }

        fun talk() {
            showAsk()
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) Ask.listen(context)
            else askMic.launch(Manifest.permission.RECORD_AUDIO)
        }

        fun send(text: String) {
            Ask.send(context, text)
            showAsk()
        }

        // The system input: keyboard, handwriting, or Google's dictation (which may have Hebrew when online).
        val typeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val text = result.data?.let { RemoteInput.getResultsFromIntent(it)?.getCharSequence(KEY_TEXT)?.toString() }
            if (!text.isNullOrBlank()) send(text)
        }

        fun type() {
            val input = RemoteInput.Builder(KEY_TEXT)
                .setLabel("Ask Claude")
                .wearableExtender {
                    setEmojisAllowed(false)
                    setInputActionType(EditorInfo.IME_ACTION_SEND)
                }
                .build()
            val intent = RemoteInputIntentHelper.createActionRemoteInputIntent()
            RemoteInputIntentHelper.putRemoteInputsExtra(intent, listOf(input))
            typeLauncher.launch(intent)
        }

        val askNotifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
        LaunchedEffect(Unit) {
            if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }

        val launch by launches.collectAsState()
        LaunchedEffect(launch) {
            val intent = launch ?: return@LaunchedEffect
            launches.value = null
            val prompt = intent.getStringExtra(EXTRA_PROMPT)
            val history = intent.getStringExtra(EXTRA_HISTORY)?.toLongOrNull()
            when {
                intent.getStringExtra(EXTRA_ACTION) == ACTION_TALK -> talk()
                prompt != null -> send(prompt)
                history != null -> nav.navigate("history/$history") { launchSingleTop = true }
                Ask.inFlight.value > 0 -> showAsk()
            }
        }

        AppScaffold {
            SwipeDismissableNavHost(navController = nav, startDestination = "home") {
                composable("home") { HomeScreen(onTalk = ::talk, onType = ::type, onOpen = { nav.navigate(it) }) }
                composable("ask") { AskScreen(onTalk = ::talk) }
                composable("prompts") { PromptsScreen(onSend = ::send) }
                composable("history") { HistoryScreen(onOpen = { nav.navigate("history/$it") }) }
                composable("history/{time}") { entry ->
                    HistoryDetailScreen(entry.longArg("time"), onAskAgain = ::send)
                }
                composable("actions") { ActionsScreen(onOpen = { meeting, index -> nav.navigate("action/$meeting/$index") }) }
                composable("action/{meeting}/{index}") { entry ->
                    ActionDetailScreen(
                        entry.arguments?.getString("meeting").orEmpty(),
                        entry.longArg("index").toInt(),
                        onStarted = ::showAsk,
                    )
                }
                composable("settings") { SettingsScreen() }
            }
        }
    }
}

private fun NavBackStackEntry.longArg(name: String): Long = arguments?.getString(name)?.toLongOrNull() ?: -1
