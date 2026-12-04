package ai.muse.gadgeteverywhere

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import org.json.JSONObject

/**
 * User-initiated speech input, with explicit local processing and send actions.
 * With the loop option on, recognition restarts after each result or
 * transient error until the user presses Stop. At the beginning of each
 * utterance the latest pre-captured camera frame is snapshotted, so the
 * recognised text can be sent together with the view from that moment.
 * Recognition uses the standard RecognizerIntent throughout: this file
 * sets no microphone source of its own (there is no AudioRecord /
 * MediaRecorder here), so XR headsets use the platform default input.
 * In loop mode each finished result is sent to Muse automatically (no
 * Send tap), and the recogniser's start/end beeps are muted by holding
 * the music stream muted only between startListening and the beginning
 * of speech, and again from the end of speech until results arrive, so
 * the loop does not chirp on every restart while replies stay audible.
 */
class VoiceActivity : Activity(), RecognitionListener {
    private var recognizer: SpeechRecognizer? = null
    private lateinit var transcript: EditText
    private lateinit var status: TextView
    private lateinit var offline: CheckBox
    private lateinit var loop: CheckBox
    private var listening = false
    private var loopEnabled = false
    private val restartHandler = Handler(Looper.getMainLooper())
    private var pendingFramePath: String? = null
    private var lastFramePath: String? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val (scroll, content) = Ui.screenFrame(this)
        content.addView(Ui.twoToneTitle(this, getString(R.string.voice_title), "", 28f))
        content.addView(Ui.bodyText(this).apply { text = getString(R.string.voice_help) })
        val localAvailable = Build.VERSION.SDK_INT >= 31 && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)
        offline = CheckBox(this).apply {
            text = getString(R.string.voice_offline)
            setTextColor(getColor(R.color.ink))
            isChecked = localAvailable
            isEnabled = localAvailable
        }
        content.addView(offline)
        loop = CheckBox(this).apply {
            text = "Keep listening (loop)"
            setTextColor(getColor(R.color.ink))
            isChecked = false
        }
        content.addView(loop)
        status = Ui.bodyText(this).apply { text = getString(if (localAvailable) R.string.voice_local_ready else R.string.voice_engine_online) }
        content.addView(status)
        transcript = EditText(this).apply {
            hint = getString(R.string.voice_transcript)
            setTextColor(getColor(R.color.ink))
            setHintTextColor(getColor(R.color.ink_dim))
        }
        content.addView(transcript)
        content.addView(Ui.primaryButton(this, getString(R.string.voice_listen)).apply { setOnClickListener { loopEnabled = loop.isChecked; startListening() } })
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_stop)).apply { setOnClickListener { loopEnabled = false; restartHandler.removeCallbacksAndMessages(null); unmuteBeeps(); recognizer?.stopListening() } })
        content.addView(Ui.primaryButton(this, getString(R.string.voice_send)).apply {
            setOnClickListener { sendTranscript(auto = false) }
        })
        content.addView(Ui.secondaryButton(this, getString(R.string.voice_local_action)).apply {
            setOnClickListener {
                val text = transcript.text.toString().trim().lowercase()
                val action = mapOf("pause" to "pause", "暫停" to "pause", "resume" to "resume", "繼續" to "resume", "stop" to "stop", "停止" to "stop")[text]
                if (action != null) LocalClient.execute(this@VoiceActivity, "media.control", JSONObject().put("action", action)) { status.text = it.toString(2) }
                else if (text.startsWith("scene ") || text.startsWith("場景 ")) {
                    LocalClient.execute(this@VoiceActivity, "automation.run", JSONObject().put("id", text.substringAfter(' '))) { status.text = it.toString(2) }
                } else status.setText(R.string.voice_local_commands)
            }
        })
        setContentView(scroll)
    }
    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    // See ConversationActivity: the recogniser beeps do not ride
    // STREAM_MUSIC on this device, so mute every candidate stream while
    // listening and restore on results.
    private val BEEP_STREAMS = intArrayOf(
        AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION,
        AudioManager.STREAM_SYSTEM, AudioManager.STREAM_DTMF,
        AudioManager.STREAM_VOICE_CALL, 11, // STREAM_ASSISTANT (system API, not in the public SDK)
        AudioManager.STREAM_RING, AudioManager.STREAM_ACCESSIBILITY,
    )
    private fun setBeepsMuted(muted: Boolean) {
        if (Build.VERSION.SDK_INT < 23) return
        val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (stream in BEEP_STREAMS) {
            try { audioManager.adjustStreamVolume(stream, direction, 0) } catch (_: Exception) { }
        }
    }
    private fun muteBeeps() = setBeepsMuted(true)
    private fun unmuteBeeps() = setBeepsMuted(false)
    private var lastSentText = ""
    private var lastSentAtMs = 0L
    private fun sendTranscript(auto: Boolean) {
        val text = transcript.text.toString().trim()
        if (text.isEmpty()) return
        // Dedup: the same text sent again within 15 s is a repeat tap or a
        // re-emitted result, not a new message (observed in the field as
        // duplicate deliveries with different event ids).
        val now = System.currentTimeMillis()
        if (text == lastSentText && now - lastSentAtMs < 15_000L) {
            if (auto) status.text = "Already sent (duplicate ignored): $text"
            return
        }
        lastSentText = text
        lastSentAtMs = now
        LocalClient.execute(this, "events.emit", JSONObject()
            .put("type", "voice.text").put("data", JSONObject().put("text", text).apply { lastFramePath?.let { put("image_path", it) } })
            .put("notify", true).put("ttl_s", 300)) { if (!auto) status.text = it.toString(2) }
        if (auto) status.text = "Sent to Muse: $text"
    }
    private fun startListening() {
        if (listening) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status.setText(R.string.voice_unavailable); return }
        try {
            recognizer?.destroy()
            recognizer = if (offline.isChecked && Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                         else SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            muteBeeps()
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, offline.isChecked)
                // Tolerate thinking pauses: do not end the utterance on a
                // short silence. Recognisers may ignore these extras; the
                // loop restart covers the ones that do.
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 20000L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 30000L))
            listening = true
            status.setText(R.string.voice_recording)
        } catch (_: Exception) { status.setText(R.string.voice_unavailable) }
    }
    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (code == 1 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED) startListening()
        else status.setText(R.string.voice_permission)
    }
    private fun scheduleRestart(delayMs: Long = 0L) {
        if (!loopEnabled || isDestroyed) return
        restartHandler.removeCallbacksAndMessages(null)
        restartHandler.postDelayed({ if (loopEnabled && !listening && !isDestroyed) startListening() }, delayMs)
    }
    override fun onResults(results: Bundle) {
        listening = false
        unmuteBeeps()
        if (suppressNextResults) {
            suppressNextResults = false
            lastPartialText = ""
            scheduleRestart()
            return
        }
        transcript.setText(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty())
        // Pair the text with the frame captured when this utterance began.
        lastFramePath = pendingFramePath
        pendingFramePath = null
        status.setText(R.string.voice_review)
        if (lastFramePath != null) status.text = "${getString(R.string.voice_review)} + frame: $lastFramePath"
        // Loop (conversation) mode: send without waiting for the Send button.
        if (loopEnabled) sendTranscript(auto = true)
        scheduleRestart()
    }
    override fun onPartialResults(results: Bundle) {
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        transcript.setText(text)
        if (text.isNotBlank() && text != lastPartialText) {
            lastPartialText = text
            lastPartialAtMs = System.currentTimeMillis()
            restartHandler.removeCallbacks(partialCheck)
            restartHandler.postDelayed(partialCheck, 2_600L)
        }
    }

    // Self-endpointing, same contract as the conversation screen: the
    // service tolerates long silences; a stable partial is committed by
    // the app itself so thinking pauses never cut the session.
    private var lastPartialText = ""
    private var lastPartialAtMs = 0L
    private var suppressNextResults = false
    private val partialCheck = Runnable {
        if (!loopEnabled || !listening || isDestroyed) return@Runnable
        val text = lastPartialText.trim()
        if (text.isEmpty()) return@Runnable
        if (System.currentTimeMillis() - lastPartialAtMs < 2_500L) return@Runnable
        lastPartialText = ""
        suppressNextResults = true
        transcript.setText(text)
        sendTranscript(auto = true)
        try { recognizer?.cancel() } catch (e: Exception) { }
        listening = false
        scheduleRestart(0L)
    }
    override fun onError(error: Int) {
        listening = false
        unmuteBeeps()
        status.text = getString(R.string.voice_error, error)
        // Permission and client errors do not heal by retrying; transient
        // errors (timeout, no match, network, busy) restart the loop.
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || error == SpeechRecognizer.ERROR_CLIENT) loopEnabled = false
        else scheduleRestart(300L)
    }
    override fun onReadyForSpeech(params: Bundle?) {}
    override fun onBeginningOfSpeech() {
        // The start beep has played by now; replies must stay audible.
        unmuteBeeps()
        // The moment speech starts: snapshot the latest pre-captured frame
        // (no shutter, no session restart) so it pairs with this utterance.
        pendingFramePath = null
        if (PreCaptureBuffer.isFresh()) {
            pendingFramePath = PreCaptureBuffer.writeSnapshotToWorkspace(this)
            if (pendingFramePath != null) {
                PreCaptureBuffer.writeSnapshotToCache(this)
                DeviceBridge.current?.emit("camera.captured", JSONObject().put("path", pendingFramePath).put("precapture", true).put("trigger", "speech"))
            }
        }
    }
    override fun onRmsChanged(rms: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() {
        // Mute again so the end-of-speech beep stays silent; onResults /
        // onError unmute before anything needs to be heard.
        muteBeeps()
    }
    override fun onEvent(type: Int, params: Bundle?) {}
    override fun onStop() { loopEnabled = false; restartHandler.removeCallbacksAndMessages(null); unmuteBeeps(); recognizer?.cancel(); listening = false; super.onStop() }
    override fun onDestroy() { loopEnabled = false; restartHandler.removeCallbacksAndMessages(null); unmuteBeeps(); recognizer?.destroy(); super.onDestroy() }
}
