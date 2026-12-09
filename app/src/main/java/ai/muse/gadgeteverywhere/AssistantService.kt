package ai.muse.gadgeteverywhere

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService

// Assistant entry point. Declaring a VoiceInteractionService makes
// this app eligible for Android's "digital assistant app" role:
// once the user picks this app in Settings > Apps > Default apps >
// Digital assistant app, the device's assistant invocation (on the
// Aura puck, holding the glasses' Home button) comes here instead
// of the built-in assistant. The session shows nothing of its own:
// it hands straight over to the conversation screen and finishes.
class MuseVoiceInteractionService : VoiceInteractionService()

class MuseVoiceInteractionSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        MuseVoiceInteractionSession(this)
}

class MuseVoiceInteractionSession(context: Context) : VoiceInteractionSession(context) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        try {
            context.startActivity(
                Intent(context, ConversationActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) { }
        finish()
    }
}
