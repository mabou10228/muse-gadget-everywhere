package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * One screen for talking with Muse: the camera preview runs and feeds
 * [PreCaptureBuffer] while the voice loop listens on the same screen, so
 * the user no longer has to choose between seeing and speaking.
 *
 * Conversation mode is deliberately button-light: one Start/Stop button.
 * While it is on, recognition restarts by itself after every result or
 * transient error, each finished utterance is sent to Muse automatically
 * (paired with the pre-captured frame from the moment speech began), and
 * the recogniser's start/end beeps are muted in the windows where they
 * would play. Long silence tolerances are requested so a thinking pause
 * does not end the utterance; recognisers that ignore the extras are
 * covered by the silent restart. Recognition uses the standard online
 * recogniser (on-device-only recognition does not return results on
 * XREAL AURA), and no microphone source is set by this file.
 */
@Suppress("DEPRECATION")
class ConversationActivity : Activity(), TextureView.SurfaceTextureListener, RecognitionListener {
    private lateinit var preview: TextureView
    private lateinit var status: TextView
    private lateinit var transcript: TextView
    private lateinit var toggle: android.widget.ImageButton
    private val thread = HandlerThread("muse-conversation-camera")
    private lateinit var worker: Handler
    private val main = Handler(Looper.getMainLooper())
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var surface: Surface? = null
    private var opening = false
    @Volatile private var active = false
    @Volatile private var generation = 0
    private var lastPreCaptureMs = 0L
    private val preCaptureLoop = object : Runnable {
        override fun run() {
            if (!active) return
            val now = System.currentTimeMillis()
            if (camera != null && preview.isAvailable && now - lastPreCaptureMs >= 200L) {
                lastPreCaptureMs = now
                try {
                    preview.getBitmap(PreCaptureBuffer.WIDTH, PreCaptureBuffer.HEIGHT)?.let { frame ->
                        try { PreCaptureBuffer.store(frame) } finally { frame.recycle() }
                    }
                } catch (_: Exception) { /* preview not ready yet */ }
            }
            main.postDelayed(this, 200L)
        }
    }
    private var recognizer: SpeechRecognizer? = null
    private var listening = false
    private var conversationOn = false
    @Volatile private var backgrounded = false
    @Volatile private var lastCallbackMs = 0L
    // Watchdog: while a conversation is on, quietly revive the listening
    // loop if it stopped without scheduling a restart (recogniser death,
    // transient network loss), or if it has produced no callback for a
    // long stretch while supposedly listening.
    private val watchdog = object : Runnable {
        override fun run() {
            if (!conversationOn) return
            val now = System.currentTimeMillis()
            if (!echoGuarded) {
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
    // Scene memo sampler: every few seconds, check whether the view has
    // changed; SceneMemo runs its on-device analysis only on real change.
    private val sceneSampler = object : Runnable {
        override fun run() {
            if (!conversationOn) return
            try { SceneMemo.maybeUpdate(applicationContext, PreCaptureBuffer.latestFrameBitmap()) } catch (e: Exception) { }
            main.postDelayed(this, 4_000L)
        }
    }
    // Echo guard: while Muse is speaking (TTS), the microphone would pick
    // the reply up as new input. Poll speech.status; cancel recognition
    // while TTS is active and resume when it goes idle.
    private var echoGuarded = false
    private var guardCancelling = false
    private val ttsGuard = object : Runnable {
        override fun run() {
            if (!conversationOn) return
            LocalClient.execute(this@ConversationActivity, "speech.status", JSONObject()) { result ->
                val state = result.optJSONObject("payload")?.optString("state") ?: ""
                if (!conversationOn) return@execute
                if ((state == "speaking" || state == "queued" || state == "synthesizing") && listening) {
                    echoGuarded = true
                    guardCancelling = true
                    recognizer?.cancel()
                    listening = false
                    startBargeMonitor()
                } else if (state != "speaking" && state != "queued" && state != "synthesizing" && echoGuarded) {
                    echoGuarded = false
                    stopBargeMonitor()
                    if (!listening) startListening()
                }
            }
            main.postDelayed(this, 500L)
        }
    }
    private val restartHandler = Handler(Looper.getMainLooper())
    private var pendingFramePath: String? = null
    // Self-endpointing: the recogniser service is asked to tolerate very
    // long silences (so thinking pauses never cut a session), and this
    // screen decides itself when an utterance is finished - when the
    // partial text has been stable for a few seconds.
    private var lastPartialText = ""
    private var lastPartialAtMs = 0L
    private var lastFramePath: String? = null
    // Barge-in: while Muse speaks, a lightweight AudioRecord monitor
    // watches the microphone level. A clearly louder-than-playback voice
    // level (RMS above threshold for several consecutive reads) cancels
    // the TTS and hands the floor back to the user.
    @Volatile private var bargeMonitorRunning = false
    @Volatile private var bargePeakRms = 0.0
    @Volatile private var bargeSource = -1
    @Volatile private var bargeTriggered = false
    private var bargeRecord: AudioRecord? = null
    @android.annotation.SuppressLint("MissingPermission")
    private fun startBargeMonitor() {
        if (bargeMonitorRunning) return
        // The conversation only runs with RECORD_AUDIO granted (checked in
        // startListening); double-check here before opening the recorder.
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        bargeMonitorRunning = true
        kotlin.concurrent.thread(name = "muse-barge-in") {
            var record: AudioRecord? = null
            try {
                val rate = 16000
                val minBuffer = AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
                if (minBuffer <= 0) return@thread
                // VOICE_COMMUNICATION first: it enables the platform's
                // echo cancellation, which suppresses Muse's own
                // playback in the monitor so the user's voice stands out.
                // MIC first: the raw feed is known to carry the user's
                // voice. The echo-cancelled communication source is only
                // a fallback - on this hardware it can suppress the
                // user's onset together with the playback.
                var usedSource = MediaRecorder.AudioSource.MIC
                record = try {
                    AudioRecord(MediaRecorder.AudioSource.MIC, rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2)
                } catch (_: Exception) {
                    usedSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
                    try {
                        AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2)
                    } catch (_: Exception) {
                        usedSource = MediaRecorder.AudioSource.VOICE_COMMUNICATION
                        AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, minBuffer * 2)
                    }
                }
                bargeSource = usedSource
                if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); return@thread }
                bargeRecord = record
                record.startRecording()
                val buffer = ShortArray(1024)
                var loudReads = 0
                // Adaptive trigger: the playback leaking into the mic
                // sets a baseline; a voice clearly above that baseline
                // (and above an absolute floor) for 2 consecutive frames
                // (~130 ms) interrupts. A fixed threshold either never
                // fired at low playback volume or fired on the playback
                // itself at high volume.
                while (bargeMonitorRunning) {
                    val read = record.read(buffer, 0, buffer.size)
                    if (read <= 0) continue
                    var sum = 0.0
                    for (i in 0 until read) sum += buffer[i].toDouble() * buffer[i]
                    val rms = kotlin.math.sqrt(sum / read)
                    if (rms > bargePeakRms) bargePeakRms = rms
                    if (rms > BARGE_RMS_TRIGGER) {
                        loudReads++
                        if (loudReads >= BARGE_CONSECUTIVE_READS) {
                            bargeTriggered = true
                            bargeMonitorRunning = false
                            main.post { interruptMuse() }
                            break
                        }
                    } else {
                        loudReads = 0
                    }
                }
            } catch (_: Exception) { /* monitor is best-effort; manual interrupt remains */ }
            finally {
                try { record?.stop() } catch (_: Exception) {}
                record?.release()
                if (bargeRecord === record) bargeRecord = null
            }
        }
    }
    private fun stopBargeMonitor() {
        bargeMonitorRunning = false
        if (bargePeakRms > 0.0) {
            DeviceBridge.current?.emit("barge.debug", JSONObject()
                .put("peak_rms", bargePeakRms.toInt()).put("source", bargeSource).put("triggered", bargeTriggered))
        }
        bargePeakRms = 0.0
        bargeTriggered = false
    }
    private fun interruptMuse() {
        stopBargeMonitor()
        LocalClient.execute(this, "speech.stop", JSONObject()) { }
        if (echoGuarded) {
            echoGuarded = false
            if (conversationOn && !listening) startListening()
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // The conversation screen must not let the device sleep: camera
        // and microphone would stop with it.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread.start()
        worker = Handler(thread.looper)
        val (scroll, content) = Ui.screenFrame(this)
        // Minimal, Gemini Live-style layout: camera view, live captions,
        // one small status line, and the two controls. No title, no
        // explanation text.
        preview = TextureView(this).apply {
            surfaceTextureListener = this@ConversationActivity
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (260 * resources.displayMetrics.density).toInt())
        }
        content.addView(preview)
        transcript = Ui.bodyText(this, 18f)
        content.addView(transcript)
        status = Ui.bodyText(this)
        content.addView(status)
        toggle = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(getColor(R.color.accent))
            }
            val size = (84 * resources.displayMetrics.density).toInt()
            val pad = (22 * resources.displayMetrics.density).toInt()
            layoutParams = android.widget.LinearLayout.LayoutParams(size, size).apply {
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                topMargin = (12 * resources.displayMetrics.density).toInt()
            }
            setPadding(pad, pad, pad, pad)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.conversation_start)
            setOnClickListener { if (conversationOn) stopConversation() else startConversation() }
        }
        content.addView(toggle)
        setContentView(scroll)
    }

    private fun startConversation() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        conversationOn = true
        toggle.setImageResource(R.drawable.ic_stop)
        if (camera == null) openCamera()
        main.removeCallbacks(ttsGuard)
        main.post(ttsGuard)
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 15_000L)
        main.removeCallbacks(sceneSampler)
        main.post(sceneSampler)
        startListening()
    }
    private fun stopConversation() {
        conversationOn = false
        main.removeCallbacks(ttsGuard)
        main.removeCallbacks(watchdog)
        main.removeCallbacks(sceneSampler)
        stopBargeMonitor()
        echoGuarded = false
        restartHandler.removeCallbacksAndMessages(null)
        unmuteBeeps()
        recognizer?.cancel()
        listening = false
        toggle.setImageResource(R.drawable.ic_mic)
        status.text = ""
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!active || opening || camera != null || !preview.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { status.setText(R.string.camera_permission); return }
        val requestGeneration = ++generation
        try {
            val manager = getSystemService(CameraManager::class.java)
            val id = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL }
                ?: manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: manager.cameraIdList.firstOrNull() ?: error("No camera")
            val info = manager.getCameraCharacteristics(id)
            val map = requireNotNull(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP))
            val previewSize = map.getOutputSizes(SurfaceTexture::class.java).filter { it.width <= 1280 }.maxByOrNull { it.width * it.height }
            previewSize?.let { preview.surfaceTexture?.setDefaultBufferSize(it.width, it.height) }
            opening = true
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (requestGeneration == generation) opening = false
                    if (!active || requestGeneration != generation || !preview.isAvailable) { device.close(); return }
                    camera = device
                    surface = Surface(preview.surfaceTexture)
                    device.createCaptureSession(listOf(requireNotNull(surface)), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(value: CameraCaptureSession) {
                            if (!active || requestGeneration != generation || camera == null) { value.close(); return }
                            session = value
                            try {
                                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(requireNotNull(surface)) }
                                value.setRepeatingRequest(request.build(), null, worker)
                            } catch (_: Exception) { runOnUiThread { status.setText(R.string.camera_failed) } }
                        }
                        override fun onConfigureFailed(value: CameraCaptureSession) { runOnUiThread { status.setText(R.string.camera_failed) } }
                    }, main)
                }
                override fun onDisconnected(device: CameraDevice) { device.close(); if (requestGeneration == generation) { camera = null; opening = false } }
                override fun onError(device: CameraDevice, error: Int) { device.close(); if (requestGeneration == generation) { camera = null; opening = false; status.setText(R.string.camera_failed) } }
            }, main)
        } catch (_: Exception) { opening = false; status.setText(R.string.camera_failed) }
    }
    private fun closeCamera() {
        generation++
        session?.close(); session = null
        camera?.close(); camera = null
        surface?.release(); surface = null
        opening = false
    }

    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    // The recogniser's start/end beeps do not ride STREAM_MUSIC on this
    // device (muting only music changed nothing in the field), so mute
    // every stream a system beep could use. This only happens while
    // listening, when Muse is not speaking, and is undone on results.
    private fun setBeepsMuted(muted: Boolean) {
        if (Build.VERSION.SDK_INT < 23) return
        val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (stream in BEEP_STREAMS) {
            try { audioManager.adjustStreamVolume(stream, direction, 0) } catch (_: Exception) { }
        }
    }
    private fun muteBeeps() = setBeepsMuted(true)
    private fun unmuteBeeps() = setBeepsMuted(false)

    private fun startListening() {
        if (listening || !conversationOn) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status.setText(R.string.voice_unavailable); return }
        try {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            muteBeeps()
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 2000L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 6000L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 10000L))
            listening = true
            status.setText(R.string.voice_recording)
        } catch (_: Exception) { status.setText(R.string.voice_unavailable) }
    }
    private fun scheduleRestart(delayMs: Long = 400L) {
        if (!conversationOn || isDestroyed) return
        restartHandler.removeCallbacksAndMessages(null)
        restartHandler.postDelayed({ if (conversationOn && !listening && !isDestroyed) startListening() }, delayMs)
    }
    private var lastSentText = ""
    private var lastSentAtMs = 0L
    private var lastTurnAtMs = 0L
    private var currentTurnId = ""
    private val recentTurns = ArrayDeque<String>()
    private fun sendTranscript(text: String) {
        // Dedup: identical text within 15 s is a re-emitted result or a
        // repeat send, not a new utterance (observed in the field as
        // duplicate deliveries with different event ids).
        val now = System.currentTimeMillis()
        if (text == lastSentText && now - lastSentAtMs < 15_000L) return
        lastSentText = text
        lastSentAtMs = now
        // Turn coalescing: a send within 2.5 s of the previous one is a
        // continuation of the same turn (the recogniser's restart gap
        // can split one utterance into fragments); it carries the same
        // turn_id and continuation=true so the receiver can merge them
        // instead of treating each fragment as a separate message.
        val continuation = lastTurnAtMs > 0L && now - lastTurnAtMs < 2_500L
        if (!continuation) currentTurnId = java.util.UUID.randomUUID().toString()
        lastTurnAtMs = now
        // Smart vision: attach the paired frame only when the utterance
        // actually refers to something visual; plain conversation stays
        // text-only so replies come back faster.
        val wantsImage = VISUAL_KEYWORDS.any { text.contains(it) }
        // Sliding window: carry the recent user turns (up to 8) with each
        // send so the receiving side can bound the live context.
        val history = org.json.JSONArray()
        recentTurns.forEach { history.put(it) }
        recentTurns.addLast(text)
        while (recentTurns.size > HISTORY_WINDOW) recentTurns.removeFirst()
        LocalClient.execute(this, "events.emit", JSONObject()
            .put("type", "voice.text").put("data", JSONObject().put("text", text)
                .put("context", LIVE_VOICE_INSTRUCTION)
                .put("history", history)
                .put("session_window", HISTORY_WINDOW)
                .put("turn_id", currentTurnId).put("continuation", continuation)
                .apply { if (wantsImage) lastFramePath?.let { put("image_path", it) }; SceneMemo.current()?.let { put("scene", it) } })
            .put("notify", true).put("ttl_s", 300)) { }
        status.text = if (wantsImage) "ミューズに送信しました（画像つき）: $text" else "ミューズに送信しました: $text"
        // Thinking cue: if no reply has started within a moment, the
        // device itself plays a short cached Nanami filler so the wait
        // does not feel like a dead connection.
        main.postDelayed({
            LocalClient.execute(this, "speech.filler", JSONObject()) { }
        }, 1200L)
    }
    override fun onResults(results: Bundle) {
        listening = false
        lastCallbackMs = System.currentTimeMillis()
        unmuteBeeps()
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        lastFramePath = pendingFramePath
        pendingFramePath = null
        if (text.isNotBlank()) {
            transcript.setTextColor(getColor(R.color.ink))
            transcript.text = text
            if (conversationOn) sendTranscript(text)
        }
        scheduleRestart()
    }
    override fun onPartialResults(results: Bundle) {
        // Live subtitles: show the in-progress recognition so the user can
        // see their words being picked up; dimmed until the final result.
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (text.isNotBlank()) {
            transcript.setTextColor(getColor(R.color.ink_dim))
            transcript.text = text
            if (text != lastPartialText) {
                lastPartialText = text
                lastPartialAtMs = System.currentTimeMillis()
            }
        }
    }

    override fun onError(error: Int) {
        listening = false
        lastCallbackMs = System.currentTimeMillis()
        unmuteBeeps()
        // A client error caused by the echo guard's own cancel is not a
        // failure: the guard restarts listening when TTS goes idle.
        if (guardCancelling && error == SpeechRecognizer.ERROR_CLIENT) { guardCancelling = false; return }
        status.text = getString(R.string.voice_error, error)
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || error == SpeechRecognizer.ERROR_CLIENT) stopConversation()
        else scheduleRestart(800L)
    }
    override fun onReadyForSpeech(params: Bundle?) { lastCallbackMs = System.currentTimeMillis(); lastPartialText = ""; lastPartialAtMs = 0L }
    override fun onBeginningOfSpeech() {
        lastCallbackMs = System.currentTimeMillis()
        pendingFramePath = null
        // While backgrounded the preview is stopped and the buffered frame
        // no longer shows what the user sees: fall back to voice only.
        if (!backgrounded && PreCaptureBuffer.isFresh()) {
            pendingFramePath = PreCaptureBuffer.writeSnapshotToWorkspace(this)
            if (pendingFramePath != null) {
                PreCaptureBuffer.writeSnapshotToCache(this)
                DeviceBridge.current?.emit("camera.captured", JSONObject().put("path", pendingFramePath).put("precapture", true).put("trigger", "speech"))
            }
        }
    }
    override fun onRmsChanged(rms: Float) {}
    override fun onBufferReceived(buffer: ByteArray?) {}
    override fun onEndOfSpeech() { muteBeeps() }
    override fun onEvent(type: Int, params: Bundle?) {}

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            // startConversation re-checks both permissions and proceeds
            // once everything it needs has been granted.
            startConversation()
        } else status.setText(if (code == 1) R.string.camera_permission else R.string.voice_permission)
    }
    override fun onResume() {
        super.onResume()
        active = true
        openCamera()
        main.removeCallbacks(preCaptureLoop)
        main.post(preCaptureLoop)
        // Opening this screen starts the conversation on its own; the
        // button is only needed to stop and to restart after a stop that
        // happened while this screen stayed in front.
        if (!conversationOn) startConversation()
    }
    override fun onStart() {
        super.onStart()
        backgrounded = false
        // This screen runs its own loop; the service's always-on engine
        // stays suspended until the screen is destroyed.
    }
    override fun onStop() {
        // Background continuation: the camera and preview stop with the
        // screen, but an ongoing conversation keeps its voice loop, echo
        // guard and watchdog running (the gadget foreground service keeps
        // the process alive). Speech snapshots are skipped while
        // backgrounded, so sends fall back to voice only.
        backgrounded = true
        active = false
        main.removeCallbacks(preCaptureLoop)
        closeCamera()
        if (!conversationOn) stopConversation()
        super.onStop()
    }
    override fun onDestroy() { stopConversation(); recognizer?.destroy(); thread.quitSafely(); super.onDestroy() }
    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) { openCamera() }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { closeCamera(); return true }

    companion object {
        // Barge-in tuning: RMS (of 32767) that counts as a deliberate
        // voice over the speaker playback, and how many consecutive
        // 1024-sample reads (~64 ms each) it must persist. Field tuning
        // may adjust these after real-device tests.
        private const val BARGE_RMS_TRIGGER = 3500.0
        private const val BARGE_CONSECUTIVE_READS = 3
        // Standing instruction attached to every voice.text sent from
        // this screen, so replies suit live spoken conversation.
        private const val LIVE_VOICE_INSTRUCTION = "※Live音声対話モード：あなたはユーザーの優秀な秘書・アシスタントとして、丁寧で落ち着いた敬語で応答してください。音声で聞き取りやすいようマークダウン記号や箇条書きは使わず、原則として2〜3文以内で簡潔に要点を答えてください（ただしユーザーから詳細な説明や長い解説を求められた場合のみ、必要な分量をしっかり説明してください）。"
        // Smart vision keywords: an utterance containing any of these is
        // treated as referring to something visual and gets the paired
        // pre-captured frame attached; everything else is text only.
        private val VISUAL_KEYWORDS = listOf("これ", "それ", "あれ", "見て", "目の前", "画面", "読んで", "書いて", "何", "どこ", "どう")
        // Sliding window size for the recent-turns history attached to
        // each voice.text send.
        private const val HISTORY_WINDOW = 8
        private val BEEP_STREAMS = intArrayOf(
            AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM, AudioManager.STREAM_DTMF,
            AudioManager.STREAM_VOICE_CALL, 11, // STREAM_ASSISTANT (system API, not in the public SDK)
            AudioManager.STREAM_RING, AudioManager.STREAM_ACCESSIBILITY,
        )
    }
}
