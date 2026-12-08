package dev.moonbone.pocketclaude.car

import android.content.Intent
import androidx.car.app.CarAppService
import androidx.car.app.Screen
import androidx.car.app.Session
import androidx.car.app.validation.HostValidator
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import dev.moonbone.pocketclaude.Speaker

/** The assistant on the car's screen (Android Auto): talk to it, and see what is waiting. */
class PocketCarAppService : CarAppService() {
    // Sideloaded and for the owner alone: there is no list of hosts worth keeping, and a
    // package allow-list would have to follow every Android Auto update.
    override fun createHostValidator(): HostValidator = HostValidator.ALLOW_ALL_HOSTS_VALIDATOR

    override fun onCreateSession(): Session = PocketCarSession()
}

class PocketCarSession : Session() {
    /** One voice for the whole drive, so an answer isn't cut off when the screen changes. */
    val speaker by lazy { Speaker(carContext) }

    init {
        lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                speaker.stop()
                speaker.shutdown()
            }
        })
    }

    override fun onCreateScreen(intent: Intent): Screen = MainCarScreen(carContext, this)
}
