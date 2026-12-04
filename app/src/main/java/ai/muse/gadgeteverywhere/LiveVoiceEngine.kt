package ai.muse.gadgeteverywhere

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import org.json.JSONObject

/**
 * Always-on live voice loop hosted by GadgetService, independent of any
 * screen: while the gadget service runs (and the always_listen setting
 * is on and the microphone permission is granted), the user can simply
 * talk and each finished utterance is forwarded to Muse as a
 * voice.text event with the live-conversation instruction attached.
 * The Talk with Muse screen suspends this engine while it is open and
 * runs its own loop instead. Muse's spoken replies are echo-guarded
 * exactly like on the conversation screen, including voice barge-in.
 */
class LiveVoiceEngine(private val context: Context) : RecognitionListener {
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var recognizer: SpeechRecognizer? = null
    @Volatile private var running = false
    @Volatile private var listening = false
    @Volatile private var echoGuarded = false
    @Volatile private var guardCancelling = false
    @Volatile private var lastCallbackMs = 0L
    private var pendingFramePath: String? = null
    private var lastFramePath: String? = null
    private var lastSentText: String? = null
    private var lastSentAtMs = 0L
    private var lastTurnAtMs = 0L
    private var currentTurnId = ""
    private var lastPartialText = ""
    private var lastPartialAtMs = 0L
    private var suppressNextResults = false
    private val prosody = ProsodyMonitor()
    private val recentTurns = ArrayDeque<String>()

    private val restart = Runnable { startListening() }
    private val guard = object : Runnable {
        override fun run() {
            if (!running) return
            commitPartialIfStable()
            LocalClient.execute(context, "speech.status", JSONObject()) { result ->
                val state = result.optJSONObject("payload")?.optString("state") ?: ""
                if (!running) return@execute
                if ((state == "speaking" || state == "queued" || state == "synthesizing") && listening) {
                    echoGuarded = true
                    guardCancelling = true
                    prosody.stop()
                    recognizer?.cancel()
                    listening = false
                    startBargeMonitor()
                } else if (state != "speaking" && state != "queued" && state != "synthesizing" && echoGuarded) {
                    echoGuarded = false
                    stopBargeMonitor()
                    startListening()
                }
            }
            main.postDelayed(this, 500L)
        }
    }
    private val watchdog = object : Runnable {
        override fun run() {
            if (!running) return
            val now = System.currentTimeMillis()
            if (!echoGuarded && !suspended) {
                if (!listening) {
                    startListening()
                } else if (lastCallbackMs > 0 && now - lastCallbackMs > 90_000L) {
                    recognizer?.cancel()
                    listening = false
                    startListening()
                }
            }
            main.postDelayed(this, 15_000L)
        }
    }

    fun start() {
        if (running) return
        if (!AppSettings.read(context).optBoolean("always_listen", true)) return
        running = true
        main.post {
            main.removeCallbacks(guard); main.post(guard)
            main.removeCallbacks(watchdog); main.postDelayed(watchdog, 15_000L)
            startListening()
        }
    }

    fun stop() {
        running = false
        main.removeCallbacks(guard)
        main.removeCallbacks(watchdog)
        main.removeCallbacks(restart)
        stopBargeMonitor()
        main.post {
            recognizer?.cancel()
            recognizer?.destroy()
            recognizer = null
            listening = false
            unmuteBeeps()
        }
    }

    private fun startListening() {
        if (!running || suspended || echoGuarded || listening) return
        prosody.reset(); prosody.start()
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!SpeechRecognizer.isRecognitionAvailable(context)) return
        main.removeCallbacks(restart)
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply { setRecognitionListener(this@LiveVoiceEngine) }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
            if (Build.VERSION.SDK_INT >= 34) {
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 20000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 30000L)
            }
        }
        muteBeeps()
        listening = true
        try {
            recognizer?.startListening(intent)
        } catch (_: Exception) {
            listening = false
            unmuteBeeps()
        }
    }

    override fun onBeginningOfSpeech() {
        unmuteBeeps()
        lastCallbackMs = System.currentTimeMillis()
        pendingFramePath = null
        if (PreCaptureBuffer.isFresh()) {
            PreCaptureBuffer.writeSnapshotToWorkspace(context) { path ->
                if (path != null) {
                    pendingFramePath = path
                    LocalClient.execute(context, "events.emit", JSONObject()
                        .put("type", "camera.captured")
                        .put("data", JSONObject().put("path", path).put("precapture", true).put("trigger", "speech"))
                        .put("notify", true).put("ttl_s", 300)) { }
                }
            }
        }
    }

    override fun onResults(results: Bundle) {
        listening = false
        lastCallbackMs = System.currentTimeMillis()
        unmuteBeeps()
        if (suppressNextResults) {
            suppressNextResults = false
            lastPartialText = ""
            if (running) main.postDelayed(restart, 0L)
            return
        }
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()
        lastFramePath = pendingFramePath
        pendingFramePath = null
        if (text.isNotEmpty()) sendTranscript(text)
        if (running) main.postDelayed(restart, 0L)
    }

    override fun onError(error: Int) {
        listening = false
        lastCallbackMs = System.currentTimeMillis()
        unmuteBeeps()
        if (guardCancelling) {
            guardCancelling = false
            return
        }
        val fatal = error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS ||
            error == SpeechRecognizer.ERROR_CLIENT
        if (running && !fatal) main.postDelayed(restart, 300L)
    }

    override fun onReadyForSpeech(params: Bundle?) { lastCallbackMs = System.currentTimeMillis(); lastPartialText = ""; lastPartialAtMs = 0L }
    override fun onEndOfSpeech() { muteBeeps() }
    override fun onPartialResults(partialResults: Bundle) {
        val text = partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (text.isNotBlank() && text != lastPartialText) {
            lastPartialText = text
            lastPartialAtMs = System.currentTimeMillis()
        }
    }

    // Self-endpointing, same as the conversation screen: the service is
    // asked to tolerate very long silences; this engine commits an
    // utterance itself once the partial text is stable for a few seconds.
    private fun commitPartialIfStable() {
        if (!running || !listening || echoGuarded || suspended) return
        val text = lastPartialText.trim()
        if (text.isEmpty()) return
        // Only a flat, trailing-off ending (continuation intonation)
        // earns extra patience, and only +1 s: a rising final contour
        // in Japanese is usually a question, which is complete and
        // must not be delayed, and a falling ending is a plain
        // statement. Conversation speed wins over prosody cleverness.
        val stableMs = when (prosody.lastEnding) {
            ProsodyMonitor.Ending.LEVEL -> 3_500L
            else -> 2_500L
        }
        if (System.currentTimeMillis() - lastPartialAtMs < stableMs) return
        lastPartialText = ""
        suppressNextResults = true
        sendTranscript(text)
        try { recognizer?.cancel() } catch (e: Exception) { }
        listening = false
        main.postDelayed(restart, 0L)
    }
    override fun onRmsChanged(rmsdB: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEvent(eventType: Int, params: Bundle?) {}

    private fun sendTranscript(text: String) {
        val now = System.currentTimeMillis()
        if (text == lastSentText && now - lastSentAtMs < 15_000L) return
        lastSentText = text
        lastSentAtMs = now
        // Turn coalescing, same contract as the conversation screen.
        val continuation = lastTurnAtMs > 0L && now - lastTurnAtMs < 2_500L
        if (!continuation) currentTurnId = java.util.UUID.randomUUID().toString()
        lastTurnAtMs = now
        val wantsImage = VISUAL_KEYWORDS.any { text.contains(it) }
        val history = org.json.JSONArray()
        recentTurns.forEach { history.put(it) }
        recentTurns.addLast(text)
        while (recentTurns.size > HISTORY_WINDOW) recentTurns.removeFirst()
        LocalClient.execute(context, "events.emit", JSONObject()
            .put("type", "voice.text").put("data", JSONObject().put("text", text)
                .put("context", LIVE_VOICE_INSTRUCTION)
                .put("history", history)
                .put("session_window", HISTORY_WINDOW)
                .put("turn_id", currentTurnId).put("continuation", continuation)
                .apply { if (wantsImage) lastFramePath?.let { put("image_path", it) } })
            .put("notify", true).put("ttl_s", 300)) { }
        // Thinking cue, same as the conversation screen: after a short
        // delay the device plays a cached Nanami filler if no reply has
        // started yet (speech.filler itself no-ops when one has).
        main.postDelayed({
            if (running) LocalClient.execute(context, "speech.filler", JSONObject()) { }
        }, 1200L)
    }

    // --- Barge-in: while Muse speaks, watch the raw microphone level;
    // a clear voice above the playback stops the speech and reopens
    // recognition. Same approach and threshold as the conversation screen.
    @Volatile private var bargeMonitorRunning = false
    private fun interruptMuse() {
        LocalClient.execute(context, "speech.stop", JSONObject()) { }
        echoGuarded = false
        stopBargeMonitor()
        main.postDelayed(restart, 300L)
    }
    @android.annotation.SuppressLint("MissingPermission")
    private fun startBargeMonitor() {
        if (bargeMonitorRunning) return
        if (context.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        bargeMonitorRunning = true
        kotlin.concurrent.thread(name = "muse-barge-in-service") {
            var record: AudioRecord? = null
            try {
                val rate = 16000
                val minBuffer = AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
                if (minBuffer <= 0) return@thread
                record = try {
                    AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2)
                } catch (_: Exception) {
                    try {
                        AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2)
                    } catch (_: Exception) {
                        AudioRecord(MediaRecorder.AudioSource.MIC, rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2)
                    }
                }
                if (record.state != AudioRecord.STATE_INITIALIZED) return@thread
                record.startRecording()
                val buffer = ShortArray(1024)
                var loudStreak = 0
                // Adaptive trigger, same as the conversation screen:
                // playback leakage sets the baseline; a voice clearly
                // above it for 2 consecutive frames interrupts.
                var baseline = 0.0
                while (bargeMonitorRunning && running && echoGuarded) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) continue
                    var sum = 0.0
                    for (i in 0 until read) sum += buffer[i].toDouble() * buffer[i]
                    val rms = kotlin.math.sqrt(sum / read)
                    val trigger = maxOf(2200.0, baseline * 2.0)
                    if (rms > trigger) {
                        loudStreak++
                        if (loudStreak >= 2) {
                            main.post { if (echoGuarded) interruptMuse() }
                            break
                        }
                    } else {
                        loudStreak = 0
                        baseline = if (baseline == 0.0) rms else baseline * 0.9 + rms * 0.1
                    }
                }
            } catch (_: Exception) {
            } finally {
                try { record?.stop() } catch (_: Exception) { }
                record?.release()
                bargeMonitorRunning = false
            }
        }
    }
    private fun stopBargeMonitor() { bargeMonitorRunning = false }

    private fun setBeepsMuted(muted: Boolean) {
        if (Build.VERSION.SDK_INT < 23) return
        val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (stream in BEEP_STREAMS) {
            try { audioManager.adjustStreamVolume(stream, direction, 0) } catch (_: Exception) { }
        }
    }
    private fun muteBeeps() = setBeepsMuted(true)
    private fun unmuteBeeps() = setBeepsMuted(false)

    companion object {
        /** Set by ConversationActivity while its screen loop is in charge. */
        @Volatile var suspended = false
        private const val LIVE_VOICE_INSTRUCTION = "※Live音声対話モード：あなたはユーザーの優秀な秘書・アシスタントとして、丁寧で落ち着いた敬語で応答してください。音声で聞き取りやすいようマークダウン記号や箇条書きは使わず、原則として2〜3文以内で簡潔に要点を答えてください（ただしユーザーから詳細な説明や長い解説を求められた場合のみ、必要な分量をしっかり説明してください）。必ず音声（speech.say）で返答してください。"
        private val VISUAL_KEYWORDS = listOf("これ", "それ", "あれ", "見て", "目の前", "画面", "読んで", "書いて", "何", "どこ", "どう")
        private const val HISTORY_WINDOW = 8
        private val BEEP_STREAMS = intArrayOf(
            AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM, AudioManager.STREAM_DTMF,
            AudioManager.STREAM_VOICE_CALL, 11, // STREAM_ASSISTANT (system API, not in the public SDK)
            AudioManager.STREAM_RING, AudioManager.STREAM_ACCESSIBILITY,
        )
    }
}
