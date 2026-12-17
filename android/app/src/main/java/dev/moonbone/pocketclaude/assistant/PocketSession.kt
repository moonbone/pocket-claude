package dev.moonbone.pocketclaude.assistant

import android.content.Context
import android.graphics.Bitmap
import android.os.Bundle
import android.service.voice.VoiceInteractionSession
import android.view.View
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import dev.moonbone.pocketclaude.Conversation
import dev.moonbone.pocketclaude.ScreenContext
import dev.moonbone.pocketclaude.ui.PocketTheme
import dev.moonbone.pocketclaude.ui.SessionOverlay

/**
 * The overlay that long-press power opens. A session isn't an Activity, so it
 * supplies the lifecycle and saved-state owners Compose needs itself.
 */
class PocketSession(context: Context) : VoiceInteractionSession(context), LifecycleOwner, SavedStateRegistryOwner {
    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    private lateinit var conversation: Conversation

    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
        conversation = Conversation(context)
    }

    override fun onCreateContentView(): View = ComposeView(context).apply {
        setViewTreeLifecycleOwner(this@PocketSession)
        setViewTreeSavedStateRegistryOwner(this@PocketSession)
        setContent { PocketTheme { SessionOverlay(conversation, onDismiss = { hide() }) } }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        conversation.resetScreen()
        conversation.visible = true
        super.onShow(args, showFlags)
        registry.currentState = Lifecycle.State.RESUMED
        conversation.listen()
    }

    // Android sends these right after onShow when "Use text from screen" and
    // "Use screenshot" are on; nothing leaves the phone unless the Screen chip is.
    override fun onHandleAssist(state: AssistState) {
        val structure = state.assistStructure ?: return
        if (state.index != 0) return
        conversation.onScreenText(ScreenContext.appLabel(context, structure), ScreenContext.text(structure))
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        if (screenshot != null) conversation.onScreenshot(ScreenContext.jpeg(screenshot))
    }

    override fun onHide() {
        conversation.visible = false
        conversation.stop()
        registry.currentState = Lifecycle.State.CREATED
        super.onHide()
    }

    override fun onDestroy() {
        conversation.close()
        registry.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }
}
