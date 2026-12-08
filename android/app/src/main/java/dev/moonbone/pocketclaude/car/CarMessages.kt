package dev.moonbone.pocketclaude.car

import androidx.car.app.CarContext
import androidx.car.app.Screen
import androidx.car.app.model.Action
import androidx.car.app.model.MessageTemplate
import androidx.car.app.model.Template
import androidx.lifecycle.coroutineScope
import dev.moonbone.pocketclaude.Api
import kotlinx.coroutines.launch

/** A short text with an OK button. */
class CarMessageScreen(carContext: CarContext, private val text: String) : Screen(carContext) {
    override fun onGetTemplate(): Template = MessageTemplate.Builder(text)
        .setTitle("Pocket Claude")
        .setHeaderAction(Action.BACK)
        .addAction(Action.Builder().setTitle("אישור").setOnClickListener { screenManager.pop() }.build())
        .build()
}

/** A quick text command to the server (like turning on the coffee machine) and what it answered. */
class CommandCarScreen(carContext: CarContext, private val session: PocketCarSession, private val text: String) : Screen(carContext) {
    private var reply: String? = null

    init {
        lifecycle.coroutineScope.launch {
            val cmd = try {
                Api(carContext).command(text, "he")
            } catch (e: Exception) {
                reply = e.message ?: "אין חיבור לשרת"
                invalidate()
                return@launch
            }
            reply = cmd.reply ?: cmd.error ?: "בוצע"
            cmd.speak?.takeIf { it.isNotBlank() }?.let { session.speaker.speak(it, "he") }
            invalidate()
        }
    }

    override fun onGetTemplate(): Template {
        val shown = reply ?: return MessageTemplate.Builder("שולח…").setTitle("Pocket Claude").setLoading(true).build()
        return MessageTemplate.Builder(shown)
            .setTitle("Pocket Claude")
            .setHeaderAction(Action.BACK)
            .addAction(Action.Builder().setTitle("אישור").setOnClickListener { screenManager.pop() }.build())
            .build()
    }
}
