package dev.moonbone.pocketclaude.assistant

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/** Registered as the default digital assistant; all the work happens in PocketSession. */
class PocketVoiceInteractionService : VoiceInteractionService()

class PocketSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = PocketSession(this)
}

/**
 * Android won't list an assistant without a recognition service. Recognition
 * itself goes to the on-device or Google recognizer (see Listener), so any
 * app that ends up here just gets an error.
 */
class PocketRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: Callback?) {
        listener?.error(SpeechRecognizer.ERROR_CLIENT)
    }

    override fun onCancel(listener: Callback?) {}

    override fun onStopListening(listener: Callback?) {}
}
