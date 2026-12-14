package ai.muse.gadgeteverywhere

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.drawable.ColorDrawable
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.media.AudioRecord
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognitionService
import android.speech.RecognitionSupportCallback
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * One screen for talking with Muse: the camera feeds
 * [PreCaptureBuffer] invisibly (no preview) while the voice loop listens
 * on the same screen, so the user no longer has to choose between seeing
 * and speaking.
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
class ConversationActivity : Activity(), RecognitionListener {
    private lateinit var status: TextView
    private lateinit var toggle: android.widget.ImageButton
    private lateinit var toggleLabel: TextView
    private lateinit var bars: LevelBarsView
    private lateinit var chatScroll: android.widget.ScrollView
    private lateinit var chatList: LinearLayout

    // Chat-style history shown in the space above the control
    // stack: the last few exchanges, rendered locally from texts
    // this screen already has (the sent utterance, the spoken
    // reply), so it costs the send path nothing in any mode.
    private data class ChatExchange(val userText: String, var replyText: String? = null)
    private val chatLog = ArrayDeque<ChatExchange>()
    private var lastRecordedReply = ""
    // The in-progress utterance as a tentative bubble at the end of
    // the chat list: partial results update this one view in place,
    // and when the utterance is sent, renderChat rebuilds the list
    // with the firmed exchange in its place (the reference is dropped
    // there). A session that ends with nothing sent removes it.
    private var provisionalBubble: TextView? = null
    private val thread = HandlerThread("muse-conversation-camera")
    private lateinit var worker: Handler
    private val main = Handler(Looper.getMainLooper())
    private var camera: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var opening = false
    @Volatile private var active = false
    @Volatile private var generation = 0
    @Volatile private var lastFrameMs = 0L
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
                if (useGate() && !gateActive && !sessionActive) startGate()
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
            // A gate session that never becomes ready may be starved by
            // the stopped monitor record holding the mic: switch the
            // hand-off to a full release and retry once; after that,
            // give up on the session and return to monitoring. A
            // barge-watch session is exempt: it is best-effort by
            // design, and retrying it as a direct session mid-reply
            // would open a recogniser that hears only the playback.
            if (sessionActive && !sessionReady && !bargeWatch && System.currentTimeMillis() - sessionStartMs > 2500L) {
                ignoreNextError = true
                recognizer?.cancel()
                sessionActive = false
                listening = false
                unmuteBeeps(); abandonFocus()
                if (!useReleaseMode) {
                    useReleaseMode = true
                    stopGate()
                    main.postDelayed({ if (conversationOn && !echoGuarded) startDirectSession() }, 350L)
                } else {
                    logSession("timeout_not_ready")
                    resumeMonitor()
                }
            }
            // Feed sessions never finalise on their own: a segmented
            // (EXTRA_AUDIO_SOURCE) session ends only when its audio
            // closes, so without an endpoint of our own every utterance
            // waits for the 12 s no-callback watchdog below - and stray
            // callbacks keep postponing even that (field logs: sessions
            // of 15-64 s, all delivered by rescue). That reads to the
            // user as slow thinking; it is really a late send. When the
            // partial text has been stable for a moment after speech,
            // close the pipe and let the service finalise: onResults
            // then delivers through the normal path, and the watchdog
            // stays as the fallback if no result comes.
            // Shallow mode trades accuracy for speed at every step:
            // the stability window is shorter (0.9 s), and the stable
            // partial itself is sent as the utterance instead of
            // waiting for the service to finalise after the pipe
            // closes (that finalise cost 0.3-0.9 s per turn in the
            // field logs). The session's own result still arrives and
            // is swallowed via feedFastSent.
            // Semantic endpointing (rule-based): when the partial
            // already ends in a sentence-final shape, the speaker is
            // almost certainly done, so the stability window shrinks
            // further (shallow 0.45 s, auto 0.6 s). Deep mode keeps
            // its full window - it trades speed for depth by design.
            // A premature send is still covered by the continuation
            // merge on the receiving side.
            val finalShape = looksSentenceFinal(lastPartialText)
            val stableMs = when {
                replyMode == "shallow" && finalShape -> 450L
                replyMode == "shallow" -> 900L
                replyMode == "auto" && finalShape -> 600L
                else -> 1200L
            }
            if (sessionActive && sessionIsFeed && !echoGuarded && feedQueue != null &&
                sessionSpeechBegan && lastPartialText.isNotBlank() &&
                System.currentTimeMillis() - lastPartialAtMs > stableMs) {
                if (replyMode == "shallow") {
                    val text = lastPartialText
                    feedFastSent = true
                    feedFastText = text
                    closeFeed()
                    logSession("shallow_fast", -1, true)
                    // Mirror onResults: hand this utterance's paired
                    // frame over before the send reads it.
                    lastFramePath = pendingFramePath
                    pendingFramePath = null
                    if (conversationOn) sendTranscript(text)
                } else {
                    closeFeed()
                }
            }
            // A ready session with no callback for a long stretch is
            // stuck: rescue whatever partial text exists and move on.
            if (sessionActive && sessionReady && System.currentTimeMillis() - lastCallbackMs > 12000L) {
                ignoreNextError = true
                recognizer?.cancel()
                unmuteBeeps(); abandonFocus()
                if (bargeWatch && !textBargeStopped) {
                    // A watch session silent for 12 s during playback:
                    // anything it held would be leak, never an
                    // utterance. Drop it silently; the swallow flag
                    // eats the cancel's late callbacks.
                    bargeWatch = false
                    bargeWatchSwallow = true
                    endDirectSession()
                } else if (feedFastSent) {
                    // The fast-sent session never delivered a final
                    // result: the latest partial is all there is, so
                    // the remainder logic runs against it instead of
                    // the result. The sent fragment itself must not
                    // be sent twice.
                    feedFastSent = false
                    val candidate = lastPartialText
                    sendFastRemainder(candidate)
                    feedFastText = ""
                    endDirectSession()
                } else {
                    val rescued = lastPartialText.isNotBlank()
                    logSession(if (rescued) "timeout_rescued" else "timeout", -1, rescued)
                    val partial = lastPartialText
                    endDirectSession()
                    if (rescued) sendTranscript(partial) else clearProvisional()
                }
            }
            LocalClient.execute(this@ConversationActivity, "speech.status", JSONObject()) { result ->
                val state = result.optJSONObject("payload")?.optString("state") ?: ""
                if (!conversationOn) return@execute
                val speakingNow = state == "speaking" || state == "queued" || state == "synthesizing"
                if (speakingNow) {
                    val spoken = result.optJSONObject("payload")?.optString("text") ?: ""
                    if (spoken.isNotBlank()) { lastSpokenText = spoken; lastSpokenAtMs = System.currentTimeMillis() }
                    if (spoken.isNotBlank() && spoken != lastRecordedReply) {
                        lastRecordedReply = spoken
                        attachReply(spoken)
                    }
                }
                // The reply becomes audible: the same-turn merge window
                // for follow-up utterances closes here.
                if (state == "speaking" && replyPending) replyStarted = true
                // The reply finished playing (idle on two polls in a
                // row, so a brief gap between queued utterances does
                // not count): the thinking window is over. A reply
                // that never becomes audible (e.g. a text-only answer)
                // also expires with the 60 s merge window, so the
                // thinking state can never stick on while just waiting.
                if (replyPending && replyStarted && state == "idle") {
                    if (++replyIdlePolls >= 2) { replyPending = false; replyStarted = false; replyIdlePolls = 0 }
                } else replyIdlePolls = 0
                if (replyPending && !replyStarted && lastTurnAtMs > 0L && System.currentTimeMillis() - lastTurnAtMs > 60_000L) replyPending = false
                // The echo guard engages only while audio is actually
                // playing. While a reply is queued or synthesising,
                // nothing can echo, so normal gate listening keeps
                // running and the user can add a correction or a
                // supplement (it joins the same turn - see sendTranscript).
                val playingNow = state == "speaking"
                if (playingNow && !echoGuarded) engageGuard()
                else if (!playingNow && echoGuarded) { releaseGuard(); if (!useGate() && !listening) startListening() }
            }
            main.postDelayed(this, 500L)
        }
    }
    // Echo-guard engage/release, shared by the 500 ms status poll and
    // the 200 ms local fast loop. In gate mode the unified mic pipeline
    // simply flips to PLAYBACK (the same record keeps running: no mic
    // contention, and the ring keeps the user's interrupt for the
    // pre-roll). In legacy mode the separate barge monitor runs.
    private fun engageGuard() {
        if (echoGuarded) return
        if (useGate()) {
            echoGuarded = true
            // A live feed session runs THROUGH playback: the pipe
            // keeps streaming (the PLAYBACK mic branch forwards the
            // chunks), so partials keep arriving while Muse speaks
            // and the text-confirmed barge-in can judge them. Cancelling
            // or ending it here would blind that stage.
            val feedLive = pipeState == PipeState.FEED && sessionActive
            if (feedLive) {
                feedThroughPlayback = true
                bargeCandidate = ""
                textBargeStopped = false
            } else if (asrEngine() == "feed" && !sessionActive && conversationOn) {
                // Playback with no live session: open a watch-only
                // feed session so partials keep arriving while Muse
                // speaks. Until this build the text barge-in stage
                // required a session to already be live at playback
                // start - but the session that produced this reply
                // has normally just ended, so the stage almost never
                // ran at all (field failure, 2026-12-14: a deliberate
                // talk-over never stopped the reply).
                feedThroughPlayback = true
                bargeCandidate = ""
                textBargeStopped = false
                startBargeWatchSession()
            } else {
                if (listening) { guardCancelling = true; recognizer?.cancel(); listening = false }
                if (sessionActive) {
                    // Playback starting mid-utterance (the reply arrived
                    // while the user was adding something): rescue what was
                    // already said instead of dropping it.
                    val partial = lastPartialText
                    sessionActive = false; unmuteBeeps(); abandonFocus()
                    if (partial.isNotBlank()) main.post { if (conversationOn) sendTranscript(partial) }
                }
            }
            // The monitor record may be stopped for a session: bring it
            // back so PLAYBACK level monitoring has live audio.
            if (monitorPaused) resumeMonitor()
            bargePeakRms = 0.0
            bargeTriggered = false
            bargeMaxRun = 0
            bargeLoudRun = 0
            bargePartialSeen = false
            bargePartialLen = 0
            bargeEchoMatch = false
            lastBargeDebugNorm = ""
            vadPeak = 0f
            bargeTriggerUsed = 0.0
            leakBaseline = 0.0
            leakSamples = 0
            leakSum = 0.0
            pipeState = PipeState.PLAYBACK
        } else if (listening) {
            echoGuarded = true
            guardCancelling = true
            recognizer?.cancel()
            listening = false
            startBargeMonitor()
        }
    }
    private fun releaseGuard() {
        if (!echoGuarded) return
        echoGuarded = false
        if (useGate()) {
            if (pipeState == PipeState.PLAYBACK) {
                if (bargePeakRms > 0.0 && !bargeTriggered) {
                    DeviceBridge.current?.emit("barge.debug", JSONObject().put("peak_rms", bargePeakRms.toInt()).put("source", micSourceLabel).put("triggered", false)
                        .put("baseline", leakBaseline.toInt()).put("trigger", bargeTriggerUsed.toInt()).put("max_run", bargeMaxRun).put("vad_peak", vadPeak)
                        .put("loud_run", bargeLoudRun).put("partial_seen", bargePartialSeen).put("partial_len", bargePartialLen).put("echo_match", bargeEchoMatch))
                }
                if (bargeWatch) {
                    bargeWatch = false
                    if (!textBargeStopped && sessionActive) {
                        // Playback ended and nobody barged in: the
                        // watch session heard only the reply's leak.
                        // Tear it down silently (manual teardown, not
                        // endDirectSession: the monitor record never
                        // stopped, so there is nothing to resume) and
                        // swallow its late callbacks.
                        bargeWatchSwallow = true
                        try { recognizer?.cancel() } catch (_: Exception) { }
                        sessionActive = false
                        sessionIsFeed = false
                        listening = false
                        closeFeed()
                    }
                    // Otherwise the user barged in and the watch
                    // session graduates into his utterance session:
                    // the assignment below flips the pipeline back
                    // to FEED and its result delivers normally.
                }
                // If the feed session survived playback, the pipeline
                // goes back to streaming to it; otherwise plain monitor.
                pipeState = if (feedThroughPlayback && sessionActive) PipeState.FEED else PipeState.MONITOR
                feedThroughPlayback = false
                bargeCandidate = ""
                textBargeStopped = false
            }
        } else stopBargeMonitor()
    }
    // Fast local loop: speech activity is visible in-process the moment
    // NativeMedia starts a job, so the guard engages without waiting
    // for the next status poll.
    private val fastGuard = object : Runnable {
        override fun run() {
            if (!conversationOn) return
            // Playback takes priority over beep suppression: a session
            // that started while the reply was being synthesised can
            // leave a beep-mute window hanging over the first fraction
            // of the reply, clipping its opening. The moment speech is
            // active (synthesising, queued or speaking), drop any mute.
            if (beepsMuted && try { DeviceBridge.current?.media?.isSpeechActive() == true } catch (_: Exception) { false }) {
                main.removeCallbacks(beepUnmuteRunnable)
                unmuteBeeps()
            }
            val active = try { DeviceBridge.current?.media?.isSpeechPlaying() == true } catch (_: Exception) { false }
            if (active && !echoGuarded && System.currentTimeMillis() - lastInterruptMs > 800L) engageGuard()
            // Music ducking: while music plays and the user is in a
            // session (or the gate just heard speech onset), drop the
            // music so his voice is what the recogniser mostly gets.
            val media = DeviceBridge.current?.media
            if (media != null) {
                val wantDuck = try {
                    media.isMediaPlaying() &&
                        (sessionActive || System.currentTimeMillis() - lastSpeechOnsetMs < 1500L)
                } catch (_: Exception) { false }
                if (wantDuck != mediaDuckedByGate) {
                    mediaDuckedByGate = wantDuck
                    try { media.duckMedia(wantDuck) } catch (_: Exception) { }
                }
            }
            main.postDelayed(this, 200L)
        }
    }
    // Drives the flat Material-style level bars: the level comes from
    // the mic pipeline, the state from who is talking right now.
    private val levelUi = object : Runnable {
        override fun run() {
            if (!conversationOn) return
            bars.setLevel(liveRms / 900.0)
            val media = try { DeviceBridge.current?.media } catch (_: Exception) { null }
            val playing = media?.isSpeechPlaying() == true
            val preparing = media?.isSpeechActive() == true && !playing
            bars.state = when {
                playing -> LevelBarsView.State.SPEAKING
                sessionActive -> LevelBarsView.State.LISTENING
                preparing || (replyPending && !replyStarted) -> LevelBarsView.State.THINKING
                else -> LevelBarsView.State.IDLE
            }
            main.postDelayed(this, 120L)
        }
    }
    private val restartHandler = Handler(Looper.getMainLooper())
    private var pendingFramePath: String? = null
    // Self-endpointing: the recogniser service is asked to tolerate very
    // long silences (so thinking pauses never cut a session), and this
    // screen decides itself when an utterance is finished - when the
    // partial text has been stable for a few seconds.
    @Volatile private var lastPartialText = ""
    @Volatile private var leakBaseline = 0.0
    @Volatile private var leakSamples = 0
    @Volatile private var leakSum = 0.0
    private var lastSpokenText = ""
    private var lastSpokenAtMs = 0L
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
    // Barge-in diagnostics for the pipeline path: the leak baseline, the
    // trigger it produced, and the longest above-trigger run, so a field
    // test shows WHY a playback was or was not interrupted.
    @Volatile private var bargeMaxRun = 0
    @Volatile private var bargeTriggerUsed = 0.0
    // Current above-trigger run length in the playback branch,
    // mirrored out of the mic thread so the stop-decision snapshots
    // (checkTextBarge, releaseGuard) can report it.
    @Volatile private var bargeLoudRun = 0
    // What the text barge-in stage saw during the current playback:
    // whether any partial arrived, its normalised length, and whether
    // the latest one was rejected as an echo of the spoken reply.
    @Volatile private var bargePartialSeen = false
    @Volatile private var bargePartialLen = 0
    @Volatile private var bargeEchoMatch = false
    private var lastBargeDebugNorm = ""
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
                    liveRms = rms
                    if (rms > livePeak) livePeak = rms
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
        // Heal any stream mute a previous process left behind (see
        // forceUnmuteAllStreams) before anything can mute again.
        forceUnmuteAllStreams()
        // The conversation screen must not let the device sleep: camera
        // and microphone would stop with it.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        thread.start()
        worker = Handler(thread.looper)
        // Gemini Live-style layout: pure black (which the XR compositor
        // can treat as transparent), the chat history in the centre,
        // and a bottom stack of one small status line, flat level bars,
        // and one large circular control with a label - the shipped
        // Live arrangement. The camera has no preview any more: it feeds
        // the pre-capture buffer through an ImageReader behind the
        // scenes, so snapshots and the scene memo keep working.
        window.setBackgroundDrawable(ColorDrawable(Color.BLACK))
        val density = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        // The history fills the space above the control stack,
        // newest exchange at the bottom, packed against the stack
        // the way a chat app reads.
        chatList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.BOTTOM
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setPadding((24 * density).toInt(), (16 * density).toInt(), (24 * density).toInt(), (8 * density).toInt())
        }
        chatScroll = android.widget.ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = android.view.View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(chatList)
        }
        root.addView(chatScroll)
        val stack = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding((24 * density).toInt(), 0, (24 * density).toInt(), (20 * density).toInt())
        }
        // No separate live-caption line any more: recognition text
        // goes straight into the chat view as a provisional bubble
        // (see showProvisional), so the user's words appear exactly
        // once on screen - first tentatively, then as the sent
        // exchange's bubble.
        status = Ui.bodyText(this).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        stack.addView(status)
        bars = LevelBarsView(this).apply {
            layoutParams = LinearLayout.LayoutParams((56 * density).toInt(), (40 * density).toInt()).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (10 * density).toInt()
                bottomMargin = (2 * density).toInt()
            }
        }
        stack.addView(bars)
        // Reply-depth selector: three flat segments in one tonal row.
        // The choice persists and rides along with every voice.text.
        replyMode = getSharedPreferences("conversation", MODE_PRIVATE).getString("reply_mode", "auto") ?: "auto"
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setBackgroundResource(R.drawable.bg_mode_row)
            val pad = (4 * density).toInt()
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (10 * density).toInt()
            }
        }
        for ((key, labelRes) in listOf("shallow" to R.string.mode_shallow, "auto" to R.string.mode_auto, "deep" to R.string.mode_deep)) {
            val btn = Ui.bodyText(this, 14f).apply {
                setText(labelRes)
                gravity = Gravity.CENTER
                setPadding((16 * density).toInt(), (6 * density).toInt(), (16 * density).toInt(), (6 * density).toInt())
                setOnClickListener { setReplyMode(key) }
            }
            modeButtons[key] = btn
            modeRow.addView(btn)
        }
        stack.addView(modeRow)
        refreshModeButtons()
        toggle = android.widget.ImageButton(this).apply {
            setImageResource(R.drawable.ic_mic)
            setBackgroundResource(R.drawable.bg_circle_accent)
            val size = (72 * density).toInt()
            val pad = (18 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (8 * density).toInt()
            }
            setPadding(pad, pad, pad, pad)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.conversation_start)
            setOnClickListener { if (conversationOn) stopConversation() else startConversation() }
        }
        stack.addView(toggle)
        toggleLabel = Ui.bodyText(this, 12f).apply {
            setTextColor(getColor(R.color.ink_dim))
            gravity = Gravity.CENTER
            setText(R.string.conversation_start_label)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = (4 * density).toInt()
            }
        }
        stack.addView(toggleLabel)
        root.addView(stack)
        setContentView(root)
    }

    private fun chatBubble(text: String, mine: Boolean, latest: Boolean): TextView {
        val density = resources.displayMetrics.density
        return Ui.bodyText(this, 14f).apply {
            this.text = text
            maxWidth = (resources.displayMetrics.widthPixels * 0.82).toInt()
            setPadding((12 * density).toInt(), (7 * density).toInt(), (12 * density).toInt(), (7 * density).toInt())
            setTextColor(getColor(if (latest) R.color.ink else R.color.ink_dim))
            if (mine) setBackgroundResource(R.drawable.bg_chat_user)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = if (mine) Gravity.END else Gravity.START
                topMargin = (3 * density).toInt()
                bottomMargin = (3 * density).toInt()
            }
        }
    }

    // Show the in-progress recognition as a tentative user bubble
    // at the end of the chat list. Partials arrive frequently, so
    // this updates the one view in place - the list is rebuilt only
    // when an exchange is actually recorded (renderChat), at which
    // point the provisional reference is dropped with the old views.
    private fun showProvisional(text: String) {
        if (!::chatList.isInitialized) return
        val bubble = provisionalBubble
        if (bubble == null) {
            val created = chatBubble(text, mine = true, latest = true)
            created.setTextColor(getColor(R.color.ink_dim))
            provisionalBubble = created
            chatList.addView(created)
        } else {
            bubble.text = text
        }
        chatScroll.post { chatScroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    private fun clearProvisional() {
        provisionalBubble?.let { try { chatList.removeView(it) } catch (_: Exception) { } }
        provisionalBubble = null
    }

    private fun renderChat() {
        if (!::chatList.isInitialized) return
        chatList.removeAllViews()
        provisionalBubble = null
        val density = resources.displayMetrics.density
        chatLog.forEachIndexed { index, exchange ->
            val latest = index == chatLog.size - 1
            if (index > 0) {
                chatList.addView(android.view.View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(1, (8 * density).toInt())
                })
            }
            chatList.addView(chatBubble(exchange.userText, mine = true, latest = latest))
            exchange.replyText?.let { chatList.addView(chatBubble(it, mine = false, latest = latest)) }
        }
        chatScroll.post { chatScroll.fullScroll(android.view.View.FOCUS_DOWN) }
    }

    private fun recordUserTurn(text: String, continuation: Boolean) {
        if (continuation && chatLog.isNotEmpty()) {
            val last = chatLog.removeLast()
            chatLog.addLast(ChatExchange(last.userText + " " + text, last.replyText))
        } else {
            chatLog.addLast(ChatExchange(text))
            while (chatLog.size > 5) chatLog.removeFirst()
        }
        renderChat()
    }

    private fun attachReply(text: String) {
        val last = chatLog.lastOrNull() ?: return
        when {
            last.replyText == null -> { last.replyText = text; renderChat() }
            replyPending && last.replyText != text -> {
                last.replyText = last.replyText + "\n" + text; renderChat()
            }
        }
    }

    private fun startConversation() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1); return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        if (!pipelineHeld) {
            if (!pipelineOwner.compareAndSet(null, pipelineToken)) {
                // Another instance still owns the pipeline (the
                // recreation handover releases it within moments):
                // wait and retry a few times instead of doubling it.
                if (pipelineWaitAttempts < 15) {
                    pipelineWaitAttempts++
                    main.postDelayed({ if (!isDestroyed && !conversationOn) startConversation() }, 400L)
                }
                return
            }
            pipelineHeld = true
            pipelineWaitAttempts = 0
        }
        conversationOn = true
        probeAsrSupport()
        toggle.setImageResource(R.drawable.ic_close)
        toggle.setBackgroundResource(R.drawable.bg_circle_red)
        toggle.contentDescription = getString(R.string.conversation_stop)
        toggleLabel.setText(R.string.conversation_stop_label)
        if (camera == null) openCamera()
        main.removeCallbacks(ttsGuard)
        main.post(ttsGuard)
        main.removeCallbacks(watchdog)
        main.postDelayed(watchdog, 15_000L)
        main.removeCallbacks(sceneSampler)
        main.post(sceneSampler)
        registerPlaybackLog()
        livePeak = 0.0
        main.removeCallbacks(fastGuard)
        main.post(fastGuard)
        main.removeCallbacks(levelUi)
        main.post(levelUi)
        startListening()
    }
    private fun stopConversation() {
        conversationOn = false
        if (pipelineHeld) {
            pipelineHeld = false
            if (pipelineOwner.get() === pipelineToken) pipelineOwner.set(null)
        }
        try { DeviceBridge.current?.media?.duckMedia(false) } catch (_: Exception) { }
        mediaDuckedByGate = false
        main.removeCallbacks(fastGuard)
        main.removeCallbacks(levelUi)
        bars.state = LevelBarsView.State.OFF
        stopGate()
        sessionActive = false
        abandonFocus()
        unregisterPlaybackLog()
        main.removeCallbacks(ttsGuard)
        main.removeCallbacks(watchdog)
        main.removeCallbacks(sceneSampler)
        stopBargeMonitor()
        clearProvisional()
        bargeWatch = false
        echoGuarded = false
        replyPending = false
        replyStarted = false
        replyIdlePolls = 0
        restartHandler.removeCallbacksAndMessages(null)
        main.removeCallbacks(beepUnmuteRunnable)
        unmuteBeeps()
        recognizer?.cancel()
        listening = false
        toggle.setImageResource(R.drawable.ic_mic)
        toggle.setBackgroundResource(R.drawable.bg_circle_accent)
        toggle.contentDescription = getString(R.string.conversation_start)
        toggleLabel.setText(R.string.conversation_start_label)
        status.text = ""
    }

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (!active || opening || camera != null) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) { status.setText(R.string.camera_permission); return }
        val requestGeneration = ++generation
        try {
            val manager = getSystemService(CameraManager::class.java)
            val id = manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_EXTERNAL }
                ?: manager.cameraIdList.firstOrNull { manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK }
                ?: manager.cameraIdList.firstOrNull() ?: error("No camera")
            // No preview surface: frames arrive as JPEG images and feed
            // the pre-capture buffer directly (throttled to ~5 fps, the
            // rate the old preview sampling used).
            val reader = ImageReader.newInstance(PreCaptureBuffer.WIDTH, PreCaptureBuffer.HEIGHT, ImageFormat.JPEG, 2)
            imageReader = reader
            reader.setOnImageAvailableListener({ r ->
                val image = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                try {
                    val now = System.currentTimeMillis()
                    if (now - lastFrameMs >= 200L) {
                        lastFrameMs = now
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        PreCaptureBuffer.offerJpeg(bytes)
                    }
                } catch (_: Exception) { /* frame not usable */ } finally {
                    image.close()
                }
            }, worker)
            opening = true
            manager.openCamera(id, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (requestGeneration == generation) opening = false
                    if (!active || requestGeneration != generation) { device.close(); return }
                    camera = device
                    device.createCaptureSession(listOf(reader.surface), object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(value: CameraCaptureSession) {
                            if (!active || requestGeneration != generation || camera == null) { value.close(); return }
                            session = value
                            try {
                                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply { addTarget(reader.surface) }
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
        imageReader?.close(); imageReader = null
        opening = false
    }

    private val audioManager by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }
    // The recogniser's start/end beeps do not ride STREAM_MUSIC on this
    // device (muting only music changed nothing in the field), so mute
    // every stream a system beep could use - but only in the short
    // windows around the beeps themselves (see muteForStartBeep /
    // muteForEndBeep), never for a whole session.
    @Volatile private var beepsMuted = false
    private fun setBeepsMuted(muted: Boolean) {
        if (Build.VERSION.SDK_INT < 23) return
        // Idempotent: a second mute must never re-capture state, and an
        // unmute without a preceding mute must do nothing. The app only
        // toggles the mute FLAG - it never writes volume levels. An
        // earlier version also drove every stream's volume to 0 and
        // restored it afterwards; on the real device that pinned the
        // user's volume at 0 for the whole session (and a missed
        // restore made it permanent), so the level-writing is removed.
        if (beepsMuted == muted) return
        beepsMuted = muted
        val direction = if (muted) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (stream in BEEP_STREAMS) {
            try { audioManager.adjustStreamVolume(stream, direction, 0) } catch (_: Exception) { }
        }
        // Leave the media volume in the event log at every transition
        // so volume problems can be diagnosed from events (the app
        // cannot read the system audio state directly).
        try {
            DeviceBridge.current?.emit("volume.debug", JSONObject()
                .put("action", if (muted) "mute" else "unmute")
                .put("music", audioManager.getStreamVolume(AudioManager.STREAM_MUSIC))
                .put("music_max", audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)))
        } catch (_: Exception) { }
    }
    // Recovery sweep: stream mute is a system-wide flag that outlives
    // this process. If the app was killed or uninstalled while the
    // beep streams were muted, the device keeps them muted (the home
    // and system sounds ride STREAM_SYSTEM) and the beepsMuted flag in
    // a fresh process reads false, so the guarded unmute would no-op.
    // Bypass the flag and unmute every beep stream unconditionally.
    private fun forceUnmuteAllStreams() {
        if (Build.VERSION.SDK_INT < 23) return
        beepsMuted = false
        for (stream in BEEP_STREAMS) {
            try { audioManager.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) { }
        }
    }
    private var focusRequest: android.media.AudioFocusRequest? = null
    private fun requestFocus() {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        try {
            if (focusRequest == null) {
                focusRequest = android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                    .setAudioAttributes(android.media.AudioAttributes.Builder().setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY).setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .setOnAudioFocusChangeListener { }
                    .build()
            }
            focusRequest?.let { audioManager.requestAudioFocus(it) }
        } catch (_: Exception) { }
    }
    private fun abandonFocus() {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        try { focusRequest?.let { audioManager.abandonAudioFocusRequest(it) } } catch (_: Exception) { }
    }
    // Which stream the session earcons actually use is unknown on this
    // device; log every playback's usage/content type while the
    // conversation runs so the beep can be identified from Logcat.
    private var playbackCallback: AudioManager.AudioPlaybackCallback? = null
    @android.annotation.SuppressLint("NewApi")
    private fun registerPlaybackLog() {
        if (android.os.Build.VERSION.SDK_INT < 26) return
        if (playbackCallback != null) return
        val cb = object : AudioManager.AudioPlaybackCallback() {
            override fun onPlaybackConfigChanged(configs: MutableList<android.media.AudioPlaybackConfiguration>?) {
                configs?.forEach { cfg ->
                    val at = cfg.audioAttributes
                    android.util.Log.i("MuseBeep", "playback usage=" + at.usage + " content=" + at.contentType)
                }
            }
        }
        playbackCallback = cb
        try { audioManager.registerAudioPlaybackCallback(cb, main) } catch (_: Exception) { }
    }
    @android.annotation.SuppressLint("NewApi")
    private fun unregisterPlaybackLog() {
        playbackCallback?.let { try { audioManager.unregisterAudioPlaybackCallback(it) } catch (_: Exception) { } }
        playbackCallback = null
    }
    private fun muteBeeps() = setBeepsMuted(true)
    private fun unmuteBeeps() = setBeepsMuted(false)
    // Short-window beep muting (structural change, 2026-12-06): the
    // streams used to stay muted for the WHOLE session, and with gate
    // sessions cycling every few seconds in silence the device sat
    // muted almost permanently - the user's volume buttons appeared
    // dead and the level jumped when a mute released. The beeps only
    // sound at two instants: right when a session starts and right
    // when it ends. So mute pre-emptively just before startListening
    // and again at end-of-speech, and auto-unmute after a few hundred
    // milliseconds. Muted time per utterance drops to about a second,
    // never during playback and never while just waiting.
    private val beepUnmuteRunnable = Runnable { unmuteBeeps() }
    private fun speechBusy(): Boolean = try { DeviceBridge.current?.media?.isSpeechActive() == true } catch (_: Exception) { false }
    private fun muteForStartBeep() {
        if (asrEngine() == "feed") return // feed mode is the no-mute experiment itself
        if (speechBusy()) return
        muteBeeps()
        main.removeCallbacks(beepUnmuteRunnable)
        main.postDelayed(beepUnmuteRunnable, 600L)
    }
    // Silent-session end beep: a session where the user says nothing
    // dies as NO_MATCH / SPEECH_TIMEOUT, and its end beep can sound
    // BEFORE onError arrives - too late to mute from the callback.
    // So a session that is still speechless after 4 s is muted
    // pre-emptively and held muted until it actually ends (the end
    // handlers then schedule the unmute). If speech begins, the watch
    // is cancelled and the streams come straight back.
    @Volatile private var sessionSpeechBegan = false
    @Volatile private var sessionIsFeed = false
    // Shallow fast path: the stable partial was already sent as the
    // utterance; the session's own late result/error is swallowed.
    @Volatile private var feedFastSent = false
    // What the fast path actually sent, kept so the session's final
    // result can be compared against it: if the final text extends
    // the sent fragment, the remainder still belongs to the user and
    // is sent as a continuation instead of being swallowed with the
    // rest of the result.
    @Volatile private var feedFastText = ""
    @Volatile private var beepSessionGen = 0
    private fun watchForSilentSessionEnd() {
        if (asrEngine() == "feed") return // no mute machinery in feed mode
        sessionSpeechBegan = false
        val gen = ++beepSessionGen
        main.postDelayed({
            if (gen == beepSessionGen && conversationOn && (sessionActive || listening) &&
                !sessionSpeechBegan && lastPartialText.isBlank() && !speechBusy()) muteBeeps()
        }, 4000L)
    }
    private fun muteForEndBeep() {
        if (asrEngine() == "feed") return // feed mode is the no-mute experiment itself
        if (speechBusy()) return
        muteBeeps()
        main.removeCallbacks(beepUnmuteRunnable)
        main.postDelayed(beepUnmuteRunnable, 500L)
    }


    // ---- Voice gate (VAD trigger + direct-mic sessions) ----
    // Silence must be silent: instead of looping the recogniser (whose
    // session start/end earcons cannot be muted on this device), a plain
    // AudioRecord watches the mic level. Only when the user actually
    // starts speaking is ONE direct-mic recogniser session started (the
    // monitor record is stopped, not released, so monitoring resumes
    // fast; if that ever contends with the recogniser, useReleaseMode
    // switches hand-off to a full release). The earlier pipe-fed design
    // (EXTRA_AUDIO_SOURCE) never produced final results on this device
    // across two builds and was removed.
    private val gateSupported = android.os.Build.VERSION.SDK_INT >= 33
    @Volatile private var gateBroken = false
    @Volatile private var gateActive = false
    @Volatile private var gateGeneration = 0
    @Volatile private var monitorPaused = false
    @Volatile private var useReleaseMode = false
    private var ignoreNextError = false
    private var micRecord: AudioRecord? = null
    private var micThread: Thread? = null
    private enum class PipeState { MONITOR, PLAYBACK, FEED }
    @Volatile private var pipeState = PipeState.MONITOR
    // Learned VAD gate (Silero): created on the mic thread, used only
    // there. Null when the model cannot load - every gate decision
    // then falls back to the level-only logic.
    private var vadGate: VadGate? = null
    @Volatile private var vadPeak = 0f
    // Music ducking state: the mic loop stamps speech onsets, the
    // fast guard (main thread) owns the duck transitions.
    @Volatile private var lastSpeechOnsetMs = 0L
    private var mediaDuckedByGate = false
    // Single-pipeline lock (see the companion's pipelineOwner).
    private val pipelineToken = Any()
    private var pipelineHeld = false
    private var pipelineWaitAttempts = 0
    @Volatile private var liveRms = 0.0
    @Volatile private var livePeak = 0.0
    // Ambient noise floor tracked while monitoring (see the MONITOR
    // branch of the mic pipeline); 0 = not measured yet.
    @Volatile private var noiseFloorRms = 0.0
    private fun gateTriggerRms(): Double {
        val floor = noiseFloorRms
        if (floor <= 0.0) return GATE_RMS_TRIGGER
        return (floor * 3.0).coerceIn(GATE_TRIGGER_MIN, GATE_TRIGGER_MAX)
    }
    @Volatile private var micSourceLabel = ""
    @Volatile private var micDeviceLabel = "?"
    private var aec: android.media.audiofx.AcousticEchoCanceler? = null
    private var lastInterruptMs = 0L
    private val ringLock = Object()
    private val ring = ByteArray(22_400) // 0.7 s of 16 kHz PCM16 mono
    private var ringWrite = 0
    private var ringFilled = 0
    @Volatile private var sessionActive = false
    @Volatile private var sessionReady = false
    private var sessionStartMs = 0L
    private fun useGate() = gateSupported && !gateBroken

    private fun ringAppend(data: ByteArray, n: Int) {
        synchronized(ringLock) {
            for (i in 0 until n) { ring[ringWrite] = data[i]; ringWrite = (ringWrite + 1) % ring.size }
            ringFilled = minOf(ringFilled + n, ring.size)
        }
    }
    private fun ringSnapshot(): ByteArray {
        synchronized(ringLock) {
            val out = ByteArray(ringFilled)
            val start = (ringWrite - ringFilled + ring.size) % ring.size
            for (i in 0 until ringFilled) out[i] = ring[(start + i) % ring.size]
            return out
        }
    }
    // One AudioRecord owns the microphone for the whole conversation.
    // VOICE_RECOGNITION first (MIC fallback), the USB glasses mic is
    // preferred explicitly, and the platform echo canceller is attached
    // when available. Creation is retried and reported via mic.debug so
    // a silent/dead mic path is visible in the device event log instead
    // of being swallowed.
    @android.annotation.SuppressLint("MissingPermission")
    private fun createMicRecord(): AudioRecord? {
        val rate = 16000
        val minBuffer = AudioRecord.getMinBufferSize(rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT)
        if (minBuffer <= 0) return null
        val usbDevice = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                it.type == android.media.AudioDeviceInfo.TYPE_USB_DEVICE || it.type == android.media.AudioDeviceInfo.TYPE_USB_HEADSET
            }
        } catch (_: Exception) { null }
        for (source in intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)) {
            val record = try {
                AudioRecord(source, rate, android.media.AudioFormat.CHANNEL_IN_MONO, android.media.AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuffer, 4096))
            } catch (_: Exception) { null } ?: continue
            if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); continue }
            if (usbDevice != null) {
                try { record.setPreferredDevice(usbDevice) } catch (_: Exception) { }
                micDeviceLabel = "USB"
            } else micDeviceLabel = "内蔵"
            micSourceLabel = if (source == MediaRecorder.AudioSource.VOICE_RECOGNITION) "VOICE_RECOGNITION" else "MIC"
            try {
                if (android.media.audiofx.AcousticEchoCanceler.isAvailable()) {
                    aec = android.media.audiofx.AcousticEchoCanceler.create(record.audioSessionId)
                    aec?.enabled = true
                }
            } catch (_: Exception) { }
            return record
        }
        return null
    }
    private fun startGate() {
        if (gateActive || !conversationOn) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        gateActive = true
        val gen = gateGeneration
        // No routine state text: listening/waiting is shown by the
        // level bars and the mic button, not by words. The status line
        // is reserved for out-of-the-ordinary events (errors, permission
        // requests) only.
        status.text = ""
        micThread = kotlin.concurrent.thread(name = "muse-mic-pipeline") {
            var record: AudioRecord? = null
            var attempts = 0
            while (record == null && gateActive && attempts < 3) {
                record = createMicRecord()
                if (record == null) { attempts++; try { Thread.sleep(200) } catch (_: Exception) { } }
            }
            if (record == null) {
                DeviceBridge.current?.emit("mic.debug", JSONObject().put("error", "init_failed").put("attempts", attempts))
                main.post { if (conversationOn && useGate()) { gateBroken = true; gateActive = false; if (!listening) startLegacyListening() } }
                return@thread
            }
            micRecord = record
            vadGate = VadGate.create(this@ConversationActivity)
            DeviceBridge.current?.emit("mic.debug", JSONObject().put("source", micSourceLabel).put("device", micDeviceLabel).put("aec", aec != null).put("vad", vadGate != null))
            try { record.startRecording() } catch (_: Exception) { return@thread }
            val chunk = ByteArray(2048) // 1024 samples = 64 ms
            var loudChunks = 0
            var loudRunChunks = 0
            var loudGapChunks = 0
            var loudRunPlayback = 0
            var chunksSeen = 0L
            var vadPeakMonitor = 0f
            var ducked = false
            var duckAtMs = 0L
            var loudGapPlayback = 0
            var lastPipeState = pipeState
            while (gateActive && gen == gateGeneration) {
                if (monitorPaused) { try { Thread.sleep(30) } catch (_: Exception) { }; continue }
                val n = try { record.read(chunk, 0, chunk.size) } catch (_: Exception) { -1 }
                if (n <= 0) continue
                var sum = 0.0
                var i = 0
                while (i + 1 < n) { val v = (chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8); sum += v.toDouble() * v; i += 2 }
                val rms = kotlin.math.sqrt(sum / (n / 2))
                liveRms = rms
                if (rms > livePeak) livePeak = rms
                // Learned VAD gate: Silero judges whether the sound
                // is speech at all, which loudness cannot do (a
                // throat-clear or a clink is as loud as a word, and
                // used to open sessions and duck replies). The model
                // state resets whenever the pipeline changes role, so
                // stale context never leaks across a boundary. When
                // the model is unavailable, isSpeech stays true and
                // the level logic below runs exactly as before.
                if (pipeState != lastPipeState) { vadGate?.reset(); lastPipeState = pipeState }
                val vadProb = if (vadGate != null && pipeState != PipeState.FEED)
                    vadGate!!.probability(chunk, n) else 0f
                if (pipeState == PipeState.PLAYBACK && vadProb > vadPeak) vadPeak = vadProb
                val isSpeech = vadGate == null || vadProb >= 0.5f
                // Gate observability: one snapshot a few seconds in
                // and one later, so a dead or strict VAD is visible
                // in the event log instead of guesswork.
                chunksSeen++
                if (chunksSeen == 47L || chunksSeen == 156L) {
                    DeviceBridge.current?.emit("gate.debug", JSONObject()
                        .put("vad", vadGate != null)
                        .put("vad_windows", vadGate?.windowsRun ?: -1)
                        .put("vad_failed", vadGate?.windowsFailed ?: -1)
                        .put("vad_error", vadGate?.lastError ?: "")
                        .put("vad_peak", vadGate?.peakProbability ?: 0f)
                        .put("floor", noiseFloorRms.toInt())
                        .put("trigger", gateTriggerRms().toInt()))
                }
                when (pipeState) {
                    PipeState.FEED -> {
                        // Feed mode: the recogniser is not holding the
                        // mic; this pipeline is. Forward every chunk
                        // (the writer thread owns the pipe; the queue
                        // drops rather than ever blocking the mic).
                        ringAppend(chunk, n)
                        val copy = chunk.copyOf(n)
                        val q = feedQueue
                        if (q != null && !q.offer(copy)) { q.poll(); q.offer(copy) }
                    }
                    PipeState.MONITOR -> {
                        ringAppend(chunk, n)
                        if (vadProb > vadPeakMonitor) vadPeakMonitor = vadProb
                        // Sustained-loud run, tracked independently
                        // of the VAD (short dips between syllables
                        // tolerated). This is the fallback path
                        // below: the learned gate must never be a
                        // single point of total failure.
                        if (rms > gateTriggerRms()) { loudRunChunks++; loudGapChunks = 0 }
                        else { loudGapChunks++; if (loudGapChunks > 2) { loudRunChunks = 0; loudGapChunks = 0 } }
                        // Dynamic gate trigger: the fixed 55 RMS
                        // threshold sat barely above this room's
                        // ambient floor (~26), so silence kept
                        // starting sessions that died as ERROR_NO_MATCH
                        // every ~5 s (and cycled the beep mute with
                        // them). Track the ambient floor from quiet
                        // chunks and trigger at 3x the floor, clamped
                        // so normal speech (200-600) always passes.
                        if (rms > gateTriggerRms() && isSpeech) {
                            lastSpeechOnsetMs = System.currentTimeMillis()
                            loudChunks++
                            if (loudChunks >= 2) { loudChunks = 0; loudRunChunks = 0; main.post { startDirectSession() } }
                        } else {
                            loudChunks = 0
                            // Fallback: ~0.7 s of sustained loud
                            // sound that the VAD never confirmed is
                            // treated as speech anyway. A cough or a
                            // throat-clear is over well before that;
                            // a person who keeps talking is not. The
                            // first field build proved the need: the
                            // VAD loaded yet no session ever opened,
                            // and the conversation was simply deaf.
                            if (loudRunChunks >= 11) {
                                loudRunChunks = 0
                                DeviceBridge.current?.emit("gate.fallback", JSONObject()
                                    .put("rms", rms.toInt())
                                    .put("vad_peak", vadPeakMonitor)
                                    .put("vad_error", vadGate?.lastError ?: ""))
                                main.post { startDirectSession() }
                            }
                            // The floor estimate learns only from
                            // chunks that are not loud: speech the
                            // VAD failed to confirm used to feed it
                            // too, dragging the trigger up towards
                            // the user's own voice. Music is not
                            // floor either: letting the estimate
                            // learn music would hold the trigger
                            // above the user's voice for as long as
                            // it plays.
                            val mediaPlaying = try { DeviceBridge.current?.media?.isMediaPlaying() == true } catch (_: Exception) { false }
                            if (rms <= gateTriggerRms() && (vadGate == null || vadProb < 0.5f) && !mediaPlaying) {
                                noiseFloorRms = if (noiseFloorRms <= 0.0) rms
                                    else noiseFloorRms * 0.95 + rms * 0.05
                            }
                        }
                    }
                    PipeState.PLAYBACK -> {
                        ringAppend(chunk, n)
                        // Through-playback feed session: keep its pipe
                        // fed so partials keep arriving while Muse
                        // speaks (the text barge-in stage reads them).
                        if (feedThroughPlayback) {
                            val q = feedQueue
                            if (q != null) {
                                val copy = chunk.copyOf(n)
                                if (!q.offer(copy)) { q.poll(); q.offer(copy) }
                            }
                        }
                        if (rms > bargePeakRms) bargePeakRms = rms
                        // No AEC on this device: measure the playback
                        // leakage level during the first ~250 ms, then
                        // trigger only on a sustained rise well above it.
                        if (leakSamples < 4) {
                            leakSum += rms; leakSamples++
                            if (leakSamples == 4) leakBaseline = leakSum / 4.0
                            loudRunPlayback = 0
                            loudGapPlayback = 0
                            ducked = false
                        } else {
                            // Third field tuning (2026-12-14): the VAD
                            // is no longer consulted anywhere in the
                            // playback path. Its probability for the
                            // user's real speech stayed at ~0.03
                            // (gate.debug: 216 windows, 0 failures,
                            // peak 0.038), so every counter gated on
                            // isSpeechP was dead: ducking engaged but
                            // the stop valve's count required VAD-
                            // confirmed chunks and never accumulated
                            // (barge.debug: peak_rms 10440 over a
                            // reply, max_run 0, no stop). The level
                            // logic now mirrors the monitor gate's
                            // proven fallback instead: a sustained-loud
                            // run above the leak-relative trigger,
                            // with the same dip tolerance (up to 2
                            // quieter chunks between syllables do not
                            // break the run).
                            val trigger = (leakBaseline * BARGE_TRIGGER_MULTIPLIER)
                                .coerceIn(BARGE_TRIGGER_FLOOR, BARGE_TRIGGER_CAP)
                            bargeTriggerUsed = trigger
                            if (rms > trigger) { loudRunPlayback++; loudGapPlayback = 0 }
                            else {
                                loudGapPlayback++
                                if (loudGapPlayback > 2) { loudRunPlayback = 0; loudGapPlayback = 0 }
                            }
                            bargeLoudRun = loudRunPlayback
                            if (loudRunPlayback > bargeMaxRun) bargeMaxRun = loudRunPlayback
                            // Ducking stage: two above-trigger chunks
                            // already dip the reply to 15% volume, so
                            // the user hears it yield the moment he
                            // starts speaking. A false duck is only a
                            // brief dip, so this can be fast; the full
                            // stop below stays the strict stage.
                            if (!ducked && loudRunPlayback >= 2) {
                                ducked = true; duckAtMs = System.currentTimeMillis()
                                DeviceBridge.current?.emit("barge.duck", JSONObject().put("trigger", trigger.toInt()))
                                main.post { try { DeviceBridge.current?.media?.duckSpeech(true) } catch (_: Exception) { } }
                            }
                            if (ducked && loudRunPlayback == 0 && System.currentTimeMillis() - duckAtMs > 700L) {
                                ducked = false
                                main.post { try { DeviceBridge.current?.media?.duckSpeech(false) } catch (_: Exception) { } }
                            }
                            // Stop valve: about 0.9 s of sustained
                            // above-trigger loudness while ducked stops
                            // the reply outright. Stopping is normally
                            // the text stage's job (a partial that is
                            // not the reply's own words - see
                            // onPartialResults); this valve is the
                            // safety net for sound the recogniser never
                            // turns into words, and it no longer waits
                            // for a VAD that never confirms.
                            if (ducked && loudRunPlayback >= 14) {
                                main.post { interruptFromPipeline() }
                            }
                        }
                    }
                }
            }
        }
    }
    private fun stopGate() {
        closeFeed()
        gateGeneration++
        gateActive = false
        monitorPaused = false
        pipeState = PipeState.MONITOR
        try { micRecord?.stop() } catch (_: Exception) {}
        micRecord?.release()
        micRecord = null
        micThread = null
        try { aec?.release() } catch (_: Exception) {}
        aec = null
    }
    private fun interruptFromPipeline() {
        if (pipeState != PipeState.PLAYBACK || !conversationOn) return
        DeviceBridge.current?.emit("barge.debug", JSONObject()
            .put("peak_rms", bargePeakRms.toInt()).put("source", micSourceLabel).put("triggered", true)
            .put("baseline", leakBaseline.toInt()).put("trigger", bargeTriggerUsed.toInt()).put("max_run", bargeMaxRun)
            .put("loud_run", bargeLoudRun).put("partial_seen", bargePartialSeen).put("partial_len", bargePartialLen).put("echo_match", bargeEchoMatch))
        bargeTriggered = true
        lastInterruptMs = System.currentTimeMillis()
        LocalClient.execute(this, "speech.stop", JSONObject()) { }
        echoGuarded = false
        // A watch session that caught the interrupt graduates into
        // the user's utterance session below.
        bargeWatch = false
        if (feedThroughPlayback && sessionActive && feedQueue != null) {
            // The feed session is still live and already holds the
            // interrupting utterance: keep streaming to it and let its
            // own result deliver the words through the normal path.
            feedThroughPlayback = false
            pipeState = PipeState.FEED
        } else {
            pipeState = PipeState.MONITOR
            startDirectSession()
        }
    }
    // Recognition engine choice (Settings, experimental): "google"
    // (default service), "hatch" (the puck's built-in Meta assistant
    // service) or "ondevice" (Android System Intelligence). The beep
    // comes from the Google service's own code, so a service that does
    // not beep would retire the whole mute machinery.
    private fun asrEngine(): String =
        getSharedPreferences("conversation", MODE_PRIVATE).getString("asr_engine", "google") ?: "google"

    private fun createRecognizer(): SpeechRecognizer {
        return try {
            when (asrEngine()) {
                "hatch" -> SpeechRecognizer.createSpeechRecognizer(this,
                    android.content.ComponentName("com.facebook.aura", "com.facebook.aura.assist.HatchRecognitionService"))
                "ondevice" -> if (android.os.Build.VERSION.SDK_INT >= 31) SpeechRecognizer.createOnDeviceSpeechRecognizer(this)
                    else SpeechRecognizer.createSpeechRecognizer(this)
                else -> SpeechRecognizer.createSpeechRecognizer(this)
            }
        } catch (e: Exception) {
            SpeechRecognizer.createSpeechRecognizer(this)
        }
    }

    private fun logSession(outcome: String, error: Int = -1, hasText: Boolean = false) {
        DeviceBridge.current?.emit("session.debug", JSONObject()
            .put("engine", asrEngine())
            .put("mode", if (useGate()) "gate-direct" else "legacy")
            .put("outcome", outcome)
            .put("error", error)
            .put("has_text", hasText)
            .put("release_mode", useReleaseMode)
            .put("gate_trigger", gateTriggerRms().toInt())
            .put("noise_floor", noiseFloorRms.toInt())
            .put("duration_ms", if (sessionStartMs > 0L) System.currentTimeMillis() - sessionStartMs else -1L))
    }
    // One-shot ASR capability probe (beep-elimination research): which
    // recognition services exist on this device, which one is the
    // default, and what the API-33 support check reports for a ja-JP
    // intent on both the default and the on-device recogniser. Results
    // go out as asr.probe events so they can be read from the device
    // log without any user action. Runs once per process.
    @Volatile private var asrProbeDone = false
    private fun probeAsrSupport() {
        if (asrProbeDone) return
        asrProbeDone = true
        try {
            val services = packageManager.queryIntentServices(Intent(RecognitionService.SERVICE_INTERFACE), 0)
                .map { "${it.serviceInfo.packageName}/${it.serviceInfo.name}" }
            val data = JSONObject()
                .put("sdk", Build.VERSION.SDK_INT)
                .put("recognition_available", SpeechRecognizer.isRecognitionAvailable(this))
                .put("default_service", try { Settings.Secure.getString(contentResolver, "voice_recognition_service") ?: "null" } catch (e: Exception) { "error: ${e.message}" })
                .put("services", org.json.JSONArray(services))
            if (Build.VERSION.SDK_INT >= 31) {
                data.put("ondevice_available", SpeechRecognizer.isOnDeviceRecognitionAvailable(this))
            }
            DeviceBridge.current?.emit("asr.probe", data)
        } catch (e: Exception) {
            DeviceBridge.current?.emit("asr.probe", JSONObject().put("error", e.message ?: "probe failed"))
            return
        }
        if (Build.VERSION.SDK_INT < 33) return
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ja-JP")
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        fun check(which: String, recognizer: SpeechRecognizer) {
            recognizer.checkRecognitionSupport(intent, executor, object : RecognitionSupportCallback {
                override fun onSupportResult(support: android.speech.RecognitionSupport) {
                    DeviceBridge.current?.emit("asr.probe.support", JSONObject()
                        .put("which", which)
                        .put("installed_ondevice_languages", org.json.JSONArray(support.installedOnDeviceLanguages))
                        .put("pending_ondevice_languages", org.json.JSONArray(support.pendingOnDeviceLanguages))
                        .put("supported_ondevice_languages", org.json.JSONArray(support.supportedOnDeviceLanguages))
                        .put("online_languages", org.json.JSONArray(support.onlineLanguages)))
                    recognizer.destroy()
                }
                override fun onError(error: Int) {
                    DeviceBridge.current?.emit("asr.probe.support", JSONObject().put("which", which).put("error", error))
                    recognizer.destroy()
                }
            })
        }
        try { check("default", SpeechRecognizer.createSpeechRecognizer(this)) } catch (e: Exception) {
            DeviceBridge.current?.emit("asr.probe.support", JSONObject().put("which", "default").put("error", "create: ${e.message}"))
        }
        try {
            if (SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                check("ondevice", SpeechRecognizer.createOnDeviceSpeechRecognizer(this))
            }
        } catch (e: Exception) {
            DeviceBridge.current?.emit("asr.probe.support", JSONObject().put("which", "ondevice").put("error", "create: ${e.message}"))
        }
        // The puck also carries Meta's own recognition service (part of
        // the built-in Aura assistant stack). Whether a third-party app
        // may bind to it is unknown; the support check is the cheapest
        // first gate.
        try {
            val hatch = android.content.ComponentName("com.facebook.aura", "com.facebook.aura.assist.HatchRecognitionService")
            check("hatch", SpeechRecognizer.createSpeechRecognizer(this, hatch))
        } catch (e: Exception) {
            DeviceBridge.current?.emit("asr.probe.support", JSONObject().put("which", "hatch").put("error", "create: ${e.message}"))
        }
    }

    // ---- Feed mode (EXTRA_AUDIO_SOURCE, retried with the research's
    // differences): the app keeps the microphone and streams its own
    // PCM into the recognition service through a pipe. Differences from
    // the December attempt that never finalised: the three format
    // extras are set explicitly, the feed starts with the ring buffer's
    // pre-roll (which should also fix head clipping), the pipeline
    // never stops during the session, and NO beep muting runs at all -
    // silence (or not) is the experiment's result. A segmented session
    // ends when the audio closes, so teardown closes the pipe.
    @Volatile private var feedQueue: java.util.concurrent.ArrayBlockingQueue<ByteArray>? = null
    @Volatile private var feedOut: android.os.ParcelFileDescriptor.AutoCloseOutputStream? = null
    @Volatile private var feedWriter: Thread? = null
    // Set while a feed session is being kept alive across playback:
    // the PLAYBACK mic branch keeps forwarding chunks to its pipe, and
    // its partials feed the text-confirmed barge-in (see onPartialResults).
    @Volatile private var feedThroughPlayback = false
    @Volatile private var bargeCandidate = ""
    @Volatile private var textBargeStopped = false
    // A feed session opened BY playback itself (see engageGuard):
    // it exists only so partials keep arriving while Muse speaks
    // and the text barge-in stage has something to judge. If the
    // user barges in, it graduates into his utterance session; if
    // playback ends first, it is torn down silently and its late
    // callbacks are swallowed via bargeWatchSwallow (what it heard
    // is the reply's own leak, never an utterance).
    @Volatile private var bargeWatch = false
    @Volatile private var bargeWatchSwallow = false

    private fun startFeedSession() {
        if (!conversationOn || listening || sessionActive || echoGuarded || !useGate()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status.setText(R.string.voice_unavailable); return }
        try {
            val pipe = android.os.ParcelFileDescriptor.createPipe()
            val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(48)
            val out = android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            feedQueue = queue; feedOut = out
            val preRoll = ringSnapshot()
            feedWriter = Thread {
                try {
                    if (preRoll.isNotEmpty()) out.write(preRoll)
                    while (!Thread.currentThread().isInterrupted) {
                        val data = queue.take()
                        out.write(data)
                    }
                } catch (_: Exception) { }
            }.apply { isDaemon = true; start() }
            pipeState = PipeState.FEED
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            requestFocus()
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L))
            sessionActive = true
            sessionIsFeed = true
            feedFastSent = false
            feedFastText = ""
            sessionSpeechBegan = false
            sessionReady = false
            sessionStartMs = System.currentTimeMillis()
            lastCallbackMs = System.currentTimeMillis()
            listening = true
            status.text = ""
        } catch (_: Exception) {
            closeFeed()
            sessionActive = false
            sessionIsFeed = false
            listening = false
        }
    }

    // Watch-only feed session, opened by engageGuard when playback
    // starts with no live session (see bargeWatch). Same plumbing as
    // startFeedSession, but it deliberately runs WHILE the echo guard
    // is engaged - that is its whole purpose - and it is flagged so
    // its results are never mistaken for an utterance (onResults /
    // onError swallow it unless the user actually barged in).
    private fun startBargeWatchSession() {
        if (!conversationOn || sessionActive || !useGate()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        try {
            val pipe = android.os.ParcelFileDescriptor.createPipe()
            val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(48)
            val out = android.os.ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])
            feedQueue = queue; feedOut = out
            val preRoll = ringSnapshot()
            feedWriter = Thread {
                try {
                    if (preRoll.isNotEmpty()) out.write(preRoll)
                    while (!Thread.currentThread().isInterrupted) {
                        val data = queue.take()
                        out.write(data)
                    }
                } catch (_: Exception) { }
            }.apply { isDaemon = true; start() }
            pipeState = PipeState.FEED
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            recognizer?.setRecognitionListener(this)
            requestFocus()
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, pipe[0])
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, android.media.AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L))
            sessionActive = true
            sessionIsFeed = true
            feedFastSent = false
            feedFastText = ""
            bargeWatch = true
            sessionSpeechBegan = false
            sessionReady = false
            sessionStartMs = System.currentTimeMillis()
            lastCallbackMs = System.currentTimeMillis()
            listening = true
        } catch (_: Exception) {
            bargeWatch = false
            closeFeed()
            sessionActive = false
            sessionIsFeed = false
            listening = false
        }
    }

    private fun closeFeed() {
        feedThroughPlayback = false
        if (pipeState == PipeState.FEED) pipeState = PipeState.MONITOR
        try { feedOut?.close() } catch (_: Exception) { }
        feedOut = null
        feedWriter?.interrupt(); feedWriter = null
        feedQueue = null
    }

    // Gate-triggered session: the monitor record hands the microphone to
    // a plain direct-mic recogniser session (the design that has always
    // worked on this device). The record is only stopped, not released,
    // so monitoring resumes quickly afterwards; if a session cannot
    // start while the record exists, the guard loop switches hand-off
    // to a full release (useReleaseMode) and retries once.
    private fun startDirectSession() {
        if (asrEngine() == "feed") { startFeedSession(); return }
        if (!conversationOn || listening || sessionActive || echoGuarded || !useGate()) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status.setText(R.string.voice_unavailable); return }
        monitorPaused = true
        if (useReleaseMode) stopGate() else try { micRecord?.stop() } catch (_: Exception) { }
        try {
            recognizer?.destroy()
            recognizer = createRecognizer()
            recognizer?.setRecognitionListener(this)
            muteForStartBeep()
            requestFocus()
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L))
            sessionActive = true
            sessionIsFeed = false
            sessionReady = false
            sessionStartMs = System.currentTimeMillis()
            lastCallbackMs = System.currentTimeMillis()
            listening = true
            watchForSilentSessionEnd()
            status.text = ""
        } catch (_: Exception) {
            sessionActive = false
            listening = false
            resumeMonitor()
        }
    }
    private fun resumeMonitor() {
        if (!conversationOn || !useGate()) return
        if (useReleaseMode || micRecord == null) {
            monitorPaused = false
            if (!gateActive) startGate()
            return
        }
        try { micRecord?.startRecording() } catch (_: Exception) {
            useReleaseMode = true
            stopGate()
            monitorPaused = false
            startGate()
            return
        }
        monitorPaused = false
    }
    private fun endDirectSession() {
        val wasFeed = pipeState == PipeState.FEED
        closeFeed()
        sessionActive = false
        sessionIsFeed = false
        listening = false
        // In feed mode the monitor never stopped, so there is nothing
        // to resume - the pipeline is already running.
        if (!wasFeed && useGate() && conversationOn && !echoGuarded) resumeMonitor()
    }

    private fun startListening() {
        if (useGate()) { startGate(); return }
        startLegacyListening()
    }
    private fun startLegacyListening() {
        if (listening || !conversationOn) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 2); return
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) { status.setText(R.string.voice_unavailable); return }
        try {
            recognizer?.destroy()
            recognizer = createRecognizer()
            recognizer?.setRecognitionListener(this)
            muteForStartBeep()
            requestFocus()
            recognizer?.startListening(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 500L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
                .putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L))
            listening = true
            watchForSilentSessionEnd()
            status.text = ""
        } catch (_: Exception) { status.setText(R.string.voice_unavailable) }
    }
    private fun scheduleRestart(delayMs: Long = 400L) {
        if (!conversationOn || isDestroyed || useGate()) return
        restartHandler.removeCallbacksAndMessages(null)
        restartHandler.postDelayed({ if (conversationOn && !listening && !isDestroyed) startListening() }, delayMs)
    }
    private var lastSentText = ""
    private var lastSentAtMs = 0L
    private var lastTurnAtMs = 0L
    private var currentTurnId = ""
    // Same-turn window: after a send, until the reply becomes audible,
    // a follow-up utterance joins the same turn (the receiver reads the
    // words themselves to tell a correction from a supplement).
    @Volatile private var replyPending = false
    @Volatile private var replyStarted = false
    @Volatile private var replyIdlePolls = 0
    // Reply-depth mode chosen on the conversation screen: "shallow"
    // (fast, light), "auto" (the receiver judges per request), or
    // "deep" (slow, thorough). Sent with every voice.text.
    @Volatile private var replyMode = "auto"
    private val modeButtons = mutableMapOf<String, android.widget.TextView>()
    private fun setReplyMode(mode: String) {
        replyMode = mode
        getSharedPreferences("conversation", MODE_PRIVATE).edit().putString("reply_mode", mode).apply()
        refreshModeButtons()
    }
    private fun refreshModeButtons() {
        for ((key, btn) in modeButtons) {
            if (key == replyMode) {
                btn.setBackgroundResource(R.drawable.bg_mode_selected)
                btn.setTextColor(getColor(R.color.accent_ink))
            } else {
                btn.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                btn.setTextColor(getColor(R.color.ink_dim))
            }
        }
    }
    private val recentTurns = ArrayDeque<String>()
    /** Cheap sentence-final test for semantic endpointing: terminal
     * punctuation, or a polite/final verb or particle ending. Only
     * the tail of the current partial is judged, so a mid-sentence
     * ending can still false-fire; the continuation merge absorbs
     * that case. */
    private fun looksSentenceFinal(text: String): Boolean {
        val t = text.trim()
        if (t.length < 4) return false
        if (t.endsWith("。") || t.endsWith("！") || t.endsWith("？") ||
            t.endsWith("!") || t.endsWith("?")) return true
        val endings = listOf(
            "です", "ます", "でした", "ました", "ですか", "ますか",
            "ください", "だよ", "だね", "よね", "かな", "だった",
            "じゃない", "ない", "たい", "ですよ", "ますよ",
            "ましたか", "でしたか", "でしょう", "ましょう")
        return endings.any { t.endsWith(it) }
    }

    private fun normalizeForEcho(s: String): String =
        s.replace(Regex("[\\s\\p{Punct}。、！？…「」]"), "")
    // Local end phrases: the WHOLE utterance must be the phrase (plus a
    // polite tail), so a sentence merely containing the words - "もういい
    // 天気だね" - never ends the conversation.
    private val endPhrase = Regex("^(もういい|終了|しゅうりょう|会話を?終了|終わり|おわり)(して|してください|します|する|だよ|です|よ|ね|かな|わ)*$")
    private fun isEndPhrase(text: String): Boolean = endPhrase.matches(normalizeForEcho(text))
    // Shallow fast-path remainder: the fast path sent a stable
    // partial early for speed, but the user often keeps talking -
    // the session's final text then EXTENDS what was sent, and the
    // tail is real speech that used to be swallowed with the rest
    // of the result (field, 2026-12-14: only 「なので 今」 ever
    // arrived and no reply came). Compare whitespace-insensitively:
    // an identical final sends nothing; an extending final sends
    // its tail as a continuation of the same turn (sendTranscript's
    // pending-merge window supplies the same turn_id); a revising
    // final keeps the sent text and is only logged.
    private fun sendFastRemainder(candidateRaw: String) {
        val sent = feedFastText
        if (sent.isBlank() || candidateRaw.isBlank()) return
        val sentNorm = sent.replace(Regex("\\s"), "")
        val candNorm = candidateRaw.replace(Regex("\\s"), "")
        if (candNorm == sentNorm) return
        if (!candNorm.startsWith(sentNorm)) {
            logSession("shallow_fast_revised", -1, true)
            return
        }
        // Map the normalised prefix length back onto the raw
        // candidate so the remainder keeps its original wording.
        var skip = sentNorm.length
        var idx = 0
        while (idx < candidateRaw.length && skip > 0) {
            if (!candidateRaw[idx].isWhitespace()) skip--
            idx++
        }
        val remainder = candidateRaw.substring(idx).trim()
        if (remainder.isBlank()) return
        logSession("shallow_fast_remainder", -1, true)
        if (conversationOn) sendTranscript(remainder)
    }

    private fun sendTranscript(text: String) {
        // Local voice command: an end phrase stops the conversation on
        // the spot (recognition off, any speech stopped, one short
        // spoken confirmation) and is never forwarded.
        if (isEndPhrase(text)) {
            if (conversationOn) {
                stopConversation()
                LocalClient.execute(this, "speech.stop", JSONObject()) { }
                LocalClient.execute(this, "speech.say", JSONObject().put("text", "終了します")) { }
            }
            return
        }
        // Dedup: identical text within 15 s is a re-emitted result or a
        // repeat send, not a new utterance (observed in the field as
        // duplicate deliveries with different event ids).
        val now = System.currentTimeMillis()
        if (text == lastSentText && now - lastSentAtMs < 15_000L) return
        // Echo guard: without AEC, a barge-in session can pick up Muse's
        // own playback. If the recognised text is a fragment of what Muse
        // was just saying, discard it instead of answering herself.
        if (lastSpokenText.isNotBlank() && now - lastSpokenAtMs < 15_000L) {
            val spokenNorm = normalizeForEcho(lastSpokenText)
            val textNorm = normalizeForEcho(text)
            if (spokenNorm.length >= 8 && textNorm.length >= 4 && spokenNorm.contains(textNorm)) {
                status.text = "エコーを破棄しました"
                return
            }
        }
        lastSentText = text
        lastSentAtMs = now
        // Turn coalescing: a send within 2.5 s of the previous one is a
        // continuation of the same turn (the recogniser's restart gap
        // can split one utterance into fragments). The window extends
        // while a reply is still pending: until the reply becomes
        // audible (at most 60 s), a follow-up joins the same turn, so
        // the user can correct or add to what they just said and the
        // receiver reads it as one turn. It carries the same turn_id
        // and continuation=true.
        val pendingMerge = replyPending && !replyStarted && lastTurnAtMs > 0L && now - lastTurnAtMs < 60_000L
        val continuation = pendingMerge || (lastTurnAtMs > 0L && now - lastTurnAtMs < 2_500L)
        if (!continuation) currentTurnId = java.util.UUID.randomUUID().toString()
        lastTurnAtMs = now
        // Smart vision: attach the paired frame only when the utterance
        // actually refers to something visual; plain conversation stays
        // text-only so replies come back faster.
        val wantsImage = VISUAL_KEYWORDS.any { text.contains(it) }
        // Sliding window: carry the recent user turns (up to 8) with each
        // send so the receiving side can bound the live context.
        // Shallow mode runs on a diet (last 3 turns): less context to
        // read means the reply starts sooner, and shallow answers are
        // meant to be self-contained anyway.
        val history = org.json.JSONArray()
        val histTurns = if (replyMode == "shallow") recentTurns.takeLast(3) else recentTurns.toList()
        histTurns.forEach { history.put(it) }
        recentTurns.addLast(text)
        while (recentTurns.size > HISTORY_WINDOW) recentTurns.removeFirst()
        // Reply-depth mode: the instruction follows the mode chosen on
        // screen, and the mode itself is sent as its own field so the
        // receiving side can see it at a glance. "auto" tells the
        // receiver to judge per request: short when short suffices,
        // deep and personal (grounded in the user's own tastes and
        // records) when the topic touches them.
        val modeContext = when (replyMode) {
            "shallow" -> LIVE_VOICE_INSTRUCTION + "今回は浅いモードです：速さ最優先です。考え込まず、知っている範囲で即答し、原則1文で短く答えてください。調べ物や長い説明が必要な話では無理に答えず、深いモードを勧めてください。"
            "deep" -> LIVE_VOICE_INSTRUCTION + "今回は深いモードです：速さより深さ優先で、しっかり考えて、必要なら長く詳しく答えてください。その際、大澤個人の好み・記録・これまでの文脈を踏まえ、一般的なおすすめや一般論ではなく、彼個人に合わせて考えて答えてください。"
            "auto" -> LIVE_VOICE_INSTRUCTION + "今回は自動モードです：短く済む話は短く答えてください。大澤の好みや記録が関わる話では、速さよりも、彼の個人情報を踏まえて深くパーソナルに考えることを優先してください。どちらにするかの判断はあなたに任せます。"
            else -> LIVE_VOICE_INSTRUCTION
        }
        LocalClient.execute(this, "events.emit", JSONObject()
            .put("type", "voice.text").put("data", JSONObject().put("text", text)
                .put("context", modeContext)
                .put("mode", replyMode)
                .put("history", history)
                .put("session_window", if (replyMode == "shallow") 3 else HISTORY_WINDOW)
                .put("turn_id", currentTurnId).put("continuation", continuation)
                .apply { if (wantsImage) lastFramePath?.let { put("image_path", it) }; SceneMemo.current()?.let { put("scene", it) } })
            .put("notify", true).put("ttl_s", 300)) { }
        // No "sent" confirmation: the utterance already shows as a
        // chat bubble, and sending is the normal state. The status line
        // stays for things out of the ordinary (errors, discards).
        status.text = ""
        // No spoken filler any more: the wait is shown on screen by the
        // bars' thinking state (a peak travelling left to right).
        recordUserTurn(text, continuation)
        replyPending = true
        replyStarted = false
        replyIdlePolls = 0
    }
    override fun onResults(results: Bundle) {
        if (bargeWatchSwallow) {
            // Late result of a watch session torn down at playback
            // end: it holds leak, never an utterance.
            bargeWatchSwallow = false
            listening = false
            return
        }
        listening = false
        lastCallbackMs = System.currentTimeMillis()
        muteForEndBeep()
        abandonFocus()
        if (bargeWatch && !textBargeStopped) {
            // The watch session finalised on its own mid-reply: what
            // it heard is the reply's leak, not an utterance. Drop it
            // silently; the level valve still guards this playback.
            bargeWatch = false
            if (sessionActive) endDirectSession() else scheduleRestart()
            return
        }
        if (feedFastSent) {
            // The shallow fast path already sent this utterance from
            // the stable partial; the finalised result is not a plain
            // duplicate any more - if it extends the sent fragment,
            // its tail is real speech and goes out as a continuation.
            feedFastSent = false
            val finalText = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
            sendFastRemainder(if (finalText.isNotBlank()) finalText else lastPartialText)
            feedFastText = ""
            if (sessionActive) endDirectSession() else scheduleRestart()
            return
        }
        var text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (sessionActive) {
            var outcome = "results"
            if (text.isBlank() && lastPartialText.isNotBlank()) { text = lastPartialText; outcome = "results_rescued" }
            logSession(outcome, -1, text.isNotBlank())
        }
        lastFramePath = pendingFramePath
        pendingFramePath = null
        if (text.isNotBlank()) {
            if (conversationOn) sendTranscript(text) else clearProvisional()
        } else {
            // Nothing was said after all: the provisional bubble goes.
            clearProvisional()
        }
        if (sessionActive) endDirectSession() else scheduleRestart()
    }
    override fun onPartialResults(results: Bundle) {
        // Live recognition goes straight into the chat view as a
        // provisional (dimmed) bubble, so the user sees their words
        // being picked up in the same place they will stay. During
        // playback the partials are the reply's leak, not the user's
        // words, so nothing is shown while the echo guard is engaged.
        lastCallbackMs = System.currentTimeMillis()
        val text = results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (text.isNotBlank()) {
            sessionSpeechBegan = true
            if (!echoGuarded) showProvisional(text)
            if (text != lastPartialText) {
                lastPartialText = text
                lastPartialAtMs = System.currentTimeMillis()
            }
            // Text-confirmed barge-in: while the reply plays, a partial
            // that is not a fragment of the spoken reply can only be
            // the user's voice - the leak recognises as the reply's own
            // words by definition. The level stage has already ducked
            // the reply, so this stage only has to stop it.
            if (feedThroughPlayback && sessionActive && !textBargeStopped) {
                val playing = try { DeviceBridge.current?.media?.isSpeechPlaying() == true } catch (_: Exception) { false }
                if (playing) checkTextBarge(text)
            }
        }
    }

    // Two consecutive growing partials confirm a text barge-in: a
    // single stray partial can be a leak misrecognition that slips
    // past the containment check, but a hallucination does not grow
    // coherently across two updates.
    private fun checkTextBarge(partial: String) {
        val textNorm = normalizeForEcho(partial)
        bargePartialSeen = true
        bargePartialLen = textNorm.length
        if (textNorm.length < 3) return
        var echo = false
        if (lastSpokenText.isNotBlank() && System.currentTimeMillis() - lastSpokenAtMs < 15_000L) {
            val spokenNorm = normalizeForEcho(lastSpokenText)
            if (spokenNorm.length >= 8 && spokenNorm.contains(textNorm)) echo = true
        }
        bargeEchoMatch = echo
        // Observability: one snapshot per new partial content, taken
        // at the moment the stop decision is evaluated - whether a
        // partial was seen during playback at all, how long it was,
        // whether it matched the spoken reply (echo), and how loud
        // the concurrent level run was. The next field session can
        // verify the mechanism from these alone.
        if (textNorm != lastBargeDebugNorm) {
            lastBargeDebugNorm = textNorm
            DeviceBridge.current?.emit("barge.debug", JSONObject()
                .put("partial_seen", true).put("partial_len", textNorm.length)
                .put("echo_match", echo).put("loud_run", bargeLoudRun)
                .put("max_run", bargeMaxRun).put("triggered", false)
                .put("baseline", leakBaseline.toInt()).put("trigger", bargeTriggerUsed.toInt()))
        }
        if (echo) { bargeCandidate = ""; return }
        val candidate = bargeCandidate
        if (candidate.isNotEmpty() && (textNorm.startsWith(candidate) || candidate.startsWith(textNorm))) {
            textBargeStopped = true
            bargeCandidate = ""
            DeviceBridge.current?.emit("barge.debug", JSONObject()
                .put("partial_seen", true).put("partial_len", textNorm.length)
                .put("echo_match", false).put("loud_run", bargeLoudRun)
                .put("max_run", bargeMaxRun).put("triggered", true)
                .put("baseline", leakBaseline.toInt()).put("trigger", bargeTriggerUsed.toInt()))
            DeviceBridge.current?.emit("barge.text", JSONObject().put("text", partial).put("matched", false))
            LocalClient.execute(this, "speech.stop", JSONObject()) { }
        } else {
            bargeCandidate = textNorm
        }
    }

    override fun onError(error: Int) {
        if (bargeWatchSwallow) {
            // Late error of a watch session torn down at playback
            // end: expected, and it holds leak, never an utterance.
            bargeWatchSwallow = false
            listening = false
            return
        }
        if (ignoreNextError && error == SpeechRecognizer.ERROR_CLIENT) { ignoreNextError = false; unmuteBeeps(); return }
        if (bargeWatch && !textBargeStopped) {
            // The watch session died mid-reply: end it silently (its
            // partial would be leak if rescued) and let the level
            // valve guard the rest of this playback.
            bargeWatch = false
            listening = false
            lastCallbackMs = System.currentTimeMillis()
            if (sessionActive) endDirectSession()
            return
        }
        if (feedFastSent) {
            // The shallow fast path already sent this utterance; the
            // dying session's error is expected, not a failure. No
            // final result will arrive, so there is no remainder.
            feedFastSent = false
            feedFastText = ""
            listening = false
            lastCallbackMs = System.currentTimeMillis()
            if (sessionActive) { logSession("shallow_fast", error, true); endDirectSession() }
            return
        }
        listening = false
        lastCallbackMs = System.currentTimeMillis()
        muteForEndBeep()
        abandonFocus()
        if (sessionActive) {
            // Gate session ended in error: rescue the latest partial as
            // the utterance when there is one - the user did speak, the
            // service just never finalised it.
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                logSession("error", error, false)
                endDirectSession()
                stopConversation()
                return
            }
            val rescued = lastPartialText.isNotBlank()
            logSession(if (rescued) "error_rescued" else "error", error, rescued)
            val partial = lastPartialText
            // NO_MATCH / SPEECH_TIMEOUT just mean nobody spoke - a
            // normal state in a continuous conversation, not a failure
            // worth printing. Only genuine errors change the status.
            if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                status.text = getString(R.string.voice_error, error)
            }
            endDirectSession()
            if (rescued && conversationOn) sendTranscript(partial) else if (!rescued) clearProvisional()
            return
        }
        // A client error caused by the echo guard's own cancel is not a
        // failure: the guard restarts listening when TTS goes idle.
        if (guardCancelling && error == SpeechRecognizer.ERROR_CLIENT) { guardCancelling = false; return }
        if (error != SpeechRecognizer.ERROR_NO_MATCH && error != SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
            status.text = getString(R.string.voice_error, error)
        }
        if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS || error == SpeechRecognizer.ERROR_CLIENT) stopConversation()
        else scheduleRestart(800L)
    }
    override fun onReadyForSpeech(params: Bundle?) { lastCallbackMs = System.currentTimeMillis(); lastPartialText = ""; lastPartialAtMs = 0L; sessionReady = true }
    override fun onBeginningOfSpeech() {
        lastCallbackMs = System.currentTimeMillis()
        // A new utterance starts from a clean slate: any provisional
        // bubble a previous dead session left behind is stale.
        if (!echoGuarded) clearProvisional()
        // Speech cancels the silent-session watch: unmute right away.
        sessionSpeechBegan = true
        main.removeCallbacks(beepUnmuteRunnable)
        unmuteBeeps()
        pendingFramePath = null
        // While backgrounded the camera is stopped and the buffered frame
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
    override fun onEndOfSpeech() { muteForEndBeep() }
    override fun onEvent(type: Int, params: Bundle?) {}

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, permissions, results)
        if (results.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            // startConversation re-checks both permissions and proceeds
            // once everything it needs has been granted.
            startConversation()
        } else status.setText(if (code == 1) R.string.camera_permission else R.string.voice_permission)
    }
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Assistant-shortcut entry while this screen is already in
        // front: onResume does not fire again in that case, so make
        // the guarantee here instead - arriving via the shortcut
        // always means the conversation (and recognition) is running.
        if (!conversationOn && !isDestroyed) startConversation()
    }

    override fun onResume() {
        super.onResume()
        active = true
        openCamera()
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
        // Background continuation: the camera stops with the
        // screen, but an ongoing conversation keeps its voice loop, echo
        // guard and watchdog running (the gadget foreground service keeps
        // the process alive). Speech snapshots are skipped while
        // backgrounded, so sends fall back to voice only.
        backgrounded = true
        active = false
        closeCamera()
        if (!conversationOn) stopConversation()
        super.onStop()
    }
    override fun onDestroy() { stopConversation(); forceUnmuteAllStreams(); recognizer?.destroy(); thread.quitSafely(); super.onDestroy() }

    companion object {
        // Process-wide owner of the conversation pipeline. This screen
        // keeps its voice loop running in the background by design, so
        // a second instance of the screen (a relaunch, a recreation)
        // must never start a second pipeline: two pipelines hear the
        // same speech, recognise it twice with different decodes, and
        // send every utterance twice (field logs, 2026-12-07: paired
        // sessions and paired voice.text for every utterance). The
        // manifest also declares singleTask; this lock is the safety
        // net for the recreation handover.
        private val pipelineOwner = java.util.concurrent.atomic.AtomicReference<Any?>(null)
        // Barge-in tuning: RMS (of 32767) that counts as a deliberate
        // voice over the speaker playback, and how many consecutive
        // 1024-sample reads (~64 ms each) it must persist. Field tuning
        // may adjust these after real-device tests.
        private const val BARGE_RMS_TRIGGER = 1300.0
        private const val GATE_RMS_TRIGGER = 55.0
        private const val GATE_TRIGGER_MIN = 80.0
        private const val GATE_TRIGGER_MAX = 220.0
        private const val BARGE_CONSECUTIVE_READS = 3
        private const val BARGE_TRIGGER_MULTIPLIER = 1.7
        private const val BARGE_TRIGGER_FLOOR = 400.0
        private const val BARGE_TRIGGER_CAP = 540.0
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
        private val BEEP_STREAMS = intArrayOf(AudioManager.STREAM_ALARM, 
            AudioManager.STREAM_MUSIC, AudioManager.STREAM_NOTIFICATION,
            AudioManager.STREAM_SYSTEM, AudioManager.STREAM_DTMF,
            AudioManager.STREAM_VOICE_CALL, 11, // STREAM_ASSISTANT (system API, not in the public SDK)
            AudioManager.STREAM_RING, AudioManager.STREAM_ACCESSIBILITY,
        )
    }
}
