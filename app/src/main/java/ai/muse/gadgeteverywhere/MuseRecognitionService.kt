package ai.muse.gadgeteverywhere

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.SpeechRecognizer

/**
 * Recognition service required for the assistant role.
 *
 * A VoiceInteractionService only qualifies for Android's digital
 * assistant role when its XML also names a recognition service:
 * VoiceInteractionServiceInfo rejects the whole service ("No
 * recognitionService specified") and the role qualifier drops the
 * package, which is why the first assistant build never appeared
 * in the default-apps chooser even though the system could see
 * the interaction service itself.
 *
 * This is a working passthrough, not a stub: while this app holds
 * the assistant role, the system may route the default recognition
 * service through here (including this app's own SpeechRecognizer
 * calls), so every request is delegated to the device's Google
 * recognition component with the caller's intent - extras such as
 * the feed mode's audio-source pipe included - forwarded verbatim,
 * and every listener event is relayed back to the caller.
 */
class MuseRecognitionService : RecognitionService() {

    private val main = Handler(Looper.getMainLooper())
    private val sessions = HashMap<Callback, SpeechRecognizer>()

    override fun onStartListening(intent: Intent?, callback: Callback?) {
        if (intent == null || callback == null) return
        main.post {
            destroyFor(callback)
            val recognizer = try {
                createDelegate() ?: run {
                    try { callback.error(SpeechRecognizer.ERROR_CLIENT) } catch (_: Exception) { }
                    return@post
                }
            } catch (_: Exception) {
                try { callback.error(SpeechRecognizer.ERROR_CLIENT) } catch (_: Exception) { }
                return@post
            }
            sessions[callback] = recognizer
            recognizer.setRecognitionListener(ForwardingListener(callback))
            try {
                recognizer.startListening(intent)
            } catch (_: Exception) {
                destroyFor(callback)
                try { callback.error(SpeechRecognizer.ERROR_CLIENT) } catch (_: Exception) { }
            }
        }
    }

    override fun onStopListening(callback: Callback?) {
        if (callback == null) return
        main.post {
            try { sessions[callback]?.stopListening() } catch (_: Exception) { }
        }
    }

    override fun onCancel(callback: Callback?) {
        if (callback == null) return
        main.post {
            try { sessions[callback]?.cancel() } catch (_: Exception) { }
            destroyFor(callback)
        }
    }

    override fun onDestroy() {
        main.post {
            for ((_, recognizer) in sessions) {
                try { recognizer.destroy() } catch (_: Exception) { }
            }
            sessions.clear()
        }
        super.onDestroy()
    }

    private fun destroyFor(callback: Callback) {
        val recognizer = sessions.remove(callback) ?: return
        try { recognizer.destroy() } catch (_: Exception) { }
    }

    private fun createDelegate(): SpeechRecognizer? {
        // Never delegate to ourselves: if this app is somehow the
        // resolved default, recursing would loop forever.
        if (Build.VERSION.SDK_INT >= 31) {
            val google = ComponentName(
                "com.google.android.tts",
                "com.google.android.apps.speech.tts.googletts.service.GoogleTTSRecognitionService"
            )
            if (google.packageName == packageName) return null
            return SpeechRecognizer.createSpeechRecognizer(this, google)
        }
        return SpeechRecognizer.createSpeechRecognizer(this)
    }

    private inner class ForwardingListener(private val callback: Callback) : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            try { callback.readyForSpeech(params) } catch (_: Exception) { }
        }

        override fun onBeginningOfSpeech() {
            try { callback.beginningOfSpeech() } catch (_: Exception) { }
        }

        override fun onRmsChanged(rmsdB: Float) {
            try { callback.rmsChanged(rmsdB) } catch (_: Exception) { }
        }

        override fun onBufferReceived(buffer: ByteArray?) {
            try { callback.bufferReceived(buffer) } catch (_: Exception) { }
        }

        override fun onEndOfSpeech() {
            try { callback.endOfSpeech() } catch (_: Exception) { }
        }

        override fun onError(error: Int) {
            try { callback.error(error) } catch (_: Exception) { }
            main.post { destroyFor(callback) }
        }

        override fun onResults(results: Bundle?) {
            try { callback.recognitionResults(results) } catch (_: Exception) { }
            main.post { destroyFor(callback) }
        }

        override fun onPartialResults(partialResults: Bundle?) {
            try { callback.partialResults(partialResults) } catch (_: Exception) { }
        }

        override fun onEvent(eventType: Int, params: Bundle?) {
            // RecognitionService.Callback has no generic event relay.
        }
    }
}
