package ai.muse.gadgeteverywhere

import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import com.chaquo.python.Python
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors

/** Main-looper-owned playback and speech, with observable asynchronous jobs. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class NativeMedia(private val context: Context, private val emit: (String, JSONObject) -> Unit) {
    val player: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(), true)
        setHandleAudioBecomingNoisy(true)
    }
    private val mediaSession = MediaSession.Builder(context, player).build()
    private var mediaJob = ""
    private var mediaError: String? = null
    private var tts: TextToSpeech? = null
    @Volatile private var speechReady = false
    @Volatile private var speechState = "initializing"
    fun isSpeechActive(): Boolean = speechState == "speaking" || speechState == "queued" || speechState == "synthesizing"
    /** True only while audio is actually coming out (not queued/synthesising). */
    fun isSpeechPlaying(): Boolean = speechState == "speaking"
    @Volatile private var speechJob = ""
    @Volatile private var speechText = ""
    // Edge TTS (online, ja-JP-NanamiNeural by default): synthesis runs on
    // a worker thread through the bundled Python runtime; the MP3 plays
    // on this dedicated player. speechStatus/stop keep the same contract
    // as Android TTS, so the conversation screen's echo guard and
    // barge-in keep working. Any edge failure falls back to Android TTS.
    private val speechPlayer: ExoPlayer = ExoPlayer.Builder(context).build().apply {
        setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
    }
    private val speechExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var speechEngine = ""
    @Volatile private var speechVoice = ""
    @Volatile private var edgePlayed = false
    @Volatile private var edgeFallbackText: String? = null
    @Volatile private var edgeFallbackLocale: Locale? = null
    @Volatile private var edgeFallbackRate: Double = 1.0

    init {
        // Warm the edge-tts Python module up front so the first reply of
        // a session does not pay the cold import cost.
        speechExecutor.execute {
            try {
                Startup.ensurePython(context)
                Python.getInstance().getModule("androidtv.edge_tts_engine").callAttr("warmup")
            } catch (_: Exception) { }
        }
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) emit("media.ended", status())
                GadgetService.playbackActive(player.playWhenReady && state != Player.STATE_ENDED && state != Player.STATE_IDLE)
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                GadgetService.playbackActive(isPlaying || player.playWhenReady && player.playbackState == Player.STATE_BUFFERING)
            }
            override fun onPlayerError(error: PlaybackException) {
                mediaError = error.errorCodeName
                emit("media.error", JSONObject().put("job_id", mediaJob).put("error", mediaError))
            }
        })
        speechPlayer.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && speechEngine == EDGE_ENGINE) {
                    edgePlayed = true
                    speechState = "speaking"
                    GadgetService.playbackActive(true, "speech")
                }
            }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED && speechEngine == EDGE_ENGINE) {
                    speechState = "completed"
                    GadgetService.playbackActive(false, "speech")
                    emit("speech.completed", JSONObject().put("job_id", speechJob))
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (speechEngine != EDGE_ENGINE) return
                GadgetService.playbackActive(false, "speech")
                if (!edgePlayed && edgeFallbackText != null) {
                    // Playback never started: fall back to Android TTS.
                    val text = edgeFallbackText; val locale = edgeFallbackLocale; val rate = edgeFallbackRate
                    edgeFallbackText = null
                    if (text != null && locale != null) speakWithAndroidTts(text, locale, rate)
                } else {
                    speechState = "error"
                    emit("speech.error", JSONObject().put("job_id", speechJob))
                }
            }
        })
        tts = TextToSpeech(context) { code ->
            speechReady = code == TextToSpeech.SUCCESS
            speechState = if (speechReady) "ready" else "unavailable"
        }
        tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) { if (id == speechJob) { speechState = "speaking"; GadgetService.playbackActive(true, "speech") } }
            override fun onDone(id: String) {
                if (id == speechJob) { speechState = "completed"; GadgetService.playbackActive(false, "speech") }
                emit("speech.completed", JSONObject().put("job_id", id))
            }
            @Deprecated("Deprecated in Android")
            override fun onError(id: String) {
                if (id == speechJob) { speechState = "error"; GadgetService.playbackActive(false, "speech") }
                emit("speech.error", JSONObject().put("job_id", id))
            }
        })
    }

    fun play(params: JSONObject): JSONObject {
        duckMedia(false)
        val urls = mutableListOf(params.getString("url"))
        val queue = params.optJSONArray("queue") ?: JSONArray()
        require(queue.length() <= 50) { "queue limit is 50" }
        for (i in 0 until queue.length()) urls.add(queue.getString(i))
        val items = urls.mapIndexed { index, source ->
            val builder = MediaItem.Builder().setUri(DeviceBridge.resourceUri(context, source))
                .setMediaId(source)
            if (params.has("mime")) builder.setMimeType(params.getString("mime"))
            if (index == 0 && params.has("subtitle")) {
                val subtitle = params.getString("subtitle")
                val mime = if (subtitle.substringBefore('?').endsWith(".srt")) "application/x-subrip" else "text/vtt"
                builder.setSubtitleConfigurations(listOf(MediaItem.SubtitleConfiguration.Builder(
                    DeviceBridge.resourceUri(context, subtitle),
                ).setMimeType(mime).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).build()))
            }
            builder.build()
        }
        mediaJob = UUID.randomUUID().toString()
        mediaError = null
        player.setMediaItems(items)
        player.prepare()
        player.play()
        return status().put("dispatch", "accepted")
    }

    fun control(params: JSONObject): JSONObject {
        when (params.getString("action")) {
            "pause" -> player.pause()
            "resume" -> { require(player.mediaItemCount > 0) { "no media loaded" }; player.play() }
            "stop" -> { player.stop(); player.clearMediaItems() }
            "next" -> { require(player.hasNextMediaItem()) { "no next item" }; player.seekToNextMediaItem() }
            "previous" -> { require(player.hasPreviousMediaItem()) { "no previous item" }; player.seekToPreviousMediaItem() }
            "seek" -> {
                val seconds = params.getDouble("value")
                require(seconds.isFinite() && seconds >= 0 && seconds <= 604800) { "invalid seek position" }
                require(player.isCurrentMediaItemSeekable) { "current stream is not seekable" }
                player.seekTo((seconds * 1000).toLong())
            }
            "volume" -> {
                val value = params.getDouble("value")
                require(value.isFinite() && value in 0.0..1.0) { "volume must be 0..1" }
                // An explicit level wins over a conversation duck.
                mediaDucked = false
                player.volume = value.toFloat()
            }
            else -> error("unknown media action")
        }
        return status()
    }

    fun status(): JSONObject = JSONObject().put("job_id", mediaJob)
        .put("state", when {
            mediaError != null -> "error"
            player.playbackState == Player.STATE_BUFFERING -> "buffering"
            player.playbackState == Player.STATE_ENDED -> "ended"
            player.isPlaying -> "playing"
            player.playbackState == Player.STATE_READY -> "paused"
            else -> "idle"
        }).put("position_s", player.currentPosition / 1000.0)
        .put("duration_s", if (player.duration >= 0) player.duration / 1000.0 else JSONObject.NULL)
        .put("queue_size", player.mediaItemCount).put("index", player.currentMediaItemIndex)
        .put("volume", player.volume.toDouble()).put("error", mediaError ?: JSONObject.NULL)

    // Anti-stuck-volume guard: the media volume must never be sitting
    // at zero when a reply starts playing. The last non-zero level seen
    // is remembered (and never overwritten by a zero); before playback,
    // a zero (or lower-than-remembered) level is restored to the
    // remembered one, or to half of maximum when none is known.
    @Volatile private var savedMusicVolume = -1
    private fun noteMusicVolume() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (cur > 0) savedMusicVolume = cur
        } catch (_: Exception) { }
    }
    private fun guardMusicVolume() {
        try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
            if (cur > 0) { savedMusicVolume = cur; return }
            val target = if (savedMusicVolume > 0) savedMusicVolume
                else (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) / 2).coerceAtLeast(1)
            am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
        } catch (_: Exception) { }
    }

    fun speak(params: JSONObject): JSONObject {
        val text = params.getString("text")
        require(text.isNotBlank() && text.length <= TextToSpeech.getMaxSpeechInputLength()) { "speech text is empty or too long" }
        guardMusicVolume()
        speechText = text
        val locale = Locale.forLanguageTag(params.optString("language", Locale.getDefault().toLanguageTag()))
        val rate = params.optDouble("rate", 1.0)
        require(rate.isFinite() && rate in 0.5..2.0) { "rate must be 0.5..2.0" }
        val voice = params.optString("voice", "")
        val edgeEnabled = AppSettings.read(context).optBoolean("edge_tts", true)
        val edgeVoice = when {
            voice.isNotEmpty() -> voice
            locale.language == "ja" -> EDGE_DEFAULT_VOICE
            else -> ""
        }
        if (edgeEnabled && edgeVoice.isNotEmpty()) {
            speakWithEdge(text, edgeVoice, locale, rate)
        } else {
            speechEngine = ""
            speechVoice = ""
            speakWithAndroidTts(text, locale, rate)
        }
        return speechStatus()
    }

    /** Split into sentence chunks so playback can start on the first
     * sentence while the rest is still synthesising. */
    private fun splitSentences(text: String): List<String> {
        val parts = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in text) {
            current.append(ch)
            if (ch == '。' || ch == '！' || ch == '？' || ch == '\n') {
                parts.add(current.toString())
                current.clear()
            }
        }
        if (current.isNotEmpty()) parts.add(current.toString())
        val merged = mutableListOf<String>()
        for (part in parts) {
            if (merged.isNotEmpty() && part.trim().length < 8) {
                merged[merged.lastIndex] = merged.last() + part
            } else merged.add(part)
        }
        return merged.filter { it.isNotBlank() }.ifEmpty { listOf(text) }
    }

    private fun speakWithEdge(text: String, voice: String, locale: Locale, rate: Double) {
        val job = UUID.randomUUID().toString()
        speechJob = job
        speechEngine = EDGE_ENGINE
        speechVoice = voice
        edgePlayed = false
        edgeFallbackText = text
        edgeFallbackLocale = locale
        edgeFallbackRate = rate
        speechState = "synthesizing"
        val chunks = splitSentences(text)
        speechExecutor.execute {
            var started = false
            try {
                Startup.ensurePython(context)
                val module = Python.getInstance().getModule("androidtv.edge_tts_engine")
                for (chunk in chunks) {
                    if (speechJob != job) return@execute
                    // Synthesis cache: a chunk whose audio already
                    // exists (a stock reply, or a predicted reply warmed
                    // by speech.prepare) skips synthesis entirely, so
                    // playback starts almost at once.
                    val relative = cacheRelativePath(voice, chunk)
                    val file = DeviceBridge.workspaceFile(context, relative)
                    file.parentFile?.mkdirs()
                    if (!file.isFile) module.callAttr("synthesize", chunk, voice, file.absolutePath)
                    val first = !started
                    started = true
                    mainHandler.post {
                        if (speechJob != job || speechState == "stopped") return@post
                        val item = MediaItem.fromUri(DeviceBridge.resourceUri(context, relative))
                        if (first) {
                            speechState = "queued"
                            duckSpeech(false)
                            speechPlayer.setMediaItem(item)
                            speechPlayer.prepare()
                            speechPlayer.play()
                        } else {
                            speechPlayer.addMediaItem(item)
                        }
                    }
                }
            } catch (_: Exception) {
                mainHandler.post {
                    if (speechJob != job || speechState == "stopped") return@post
                    if (!started) {
                        // Nothing synthesised at all: Android TTS takes over.
                        edgeFallbackText = null
                        speechEngine = ""
                        speechVoice = ""
                        try { speakWithAndroidTts(text, locale, rate) } catch (_: Exception) {
                            speechState = "error"
                            emit("speech.error", JSONObject().put("job_id", job))
                        }
                    }
                    // If some chunks already queued, the rest are dropped
                    // rather than switching voices mid-utterance.
                }
            }
        }
    }

    private fun speakWithAndroidTts(text: String, locale: Locale, rate: Double) {
        require(speechReady) { "TTS engine unavailable or still initializing; install a voice in Android settings" }
        require((tts?.isLanguageAvailable(locale) ?: -1) >= TextToSpeech.LANG_AVAILABLE) { "requested TTS language is unavailable" }
        tts?.language = locale
        tts?.setSpeechRate(rate.toFloat())
        speechJob = UUID.randomUUID().toString()
        speechState = "queued"
        require(tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, speechJob) == TextToSpeech.SUCCESS) { "TTS rejected the utterance" }
    }

    /** Workspace-relative cache path for one synthesised chunk. The
     * cache is keyed by voice + chunk text, so identical sentences
     * (stock replies, predicted replies) are synthesised only once. */
    private fun cacheRelativePath(voice: String, chunk: String): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
            .digest("$voice\n$chunk".toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "speech/cache-$hex.mp3"
    }

    private fun pruneSpeechCache() {
        try {
            val dir = DeviceBridge.workspaceFile(context, "speech")
            val files = dir.listFiles { f -> f.name.startsWith("cache-") } ?: return
            if (files.size <= 200) return
            files.sortedBy { it.lastModified() }.take(files.size - 200).forEach { it.delete() }
        } catch (_: Exception) { }
    }

    /**
     * Warm the synthesis cache for a text without playing anything:
     * a predicted reply can be synthesised while the user is still
     * talking, so when the prediction hits, speech.say finds every
     * chunk cached and playback starts almost at once. A miss costs
     * only the wasted synthesis. Synthesis runs on the speech
     * executor in the background; this call returns immediately.
     */
    fun prepareSpeech(params: JSONObject): JSONObject {
        val text = params.getString("text")
        require(text.isNotBlank() && text.length <= TextToSpeech.getMaxSpeechInputLength()) { "speech text is empty or too long" }
        val locale = Locale.forLanguageTag(params.optString("language", Locale.getDefault().toLanguageTag()))
        val voiceParam = params.optString("voice", "")
        val edgeEnabled = AppSettings.read(context).optBoolean("edge_tts", true)
        val edgeVoice = when {
            voiceParam.isNotEmpty() -> voiceParam
            locale.language == "ja" -> EDGE_DEFAULT_VOICE
            else -> ""
        }
        if (!edgeEnabled || edgeVoice.isEmpty()) {
            return JSONObject().put("prepared", false).put("reason", "edge_tts_unavailable")
        }
        val chunks = splitSentences(text)
        speechExecutor.execute {
            try {
                Startup.ensurePython(context)
                val module = Python.getInstance().getModule("androidtv.edge_tts_engine")
                for (chunk in chunks) {
                    val target = DeviceBridge.workspaceFile(context, cacheRelativePath(edgeVoice, chunk))
                    target.parentFile?.mkdirs()
                    if (target.isFile) continue
                    // Synthesise to a temp name and rename, so a
                    // concurrent speech.say never reads a half file.
                    val tmp = DeviceBridge.workspaceFile(context, cacheRelativePath(edgeVoice, chunk) + ".tmp")
                    module.callAttr("synthesize", chunk, edgeVoice, tmp.absolutePath)
                    tmp.renameTo(target)
                }
                pruneSpeechCache()
            } catch (_: Exception) { }
        }
        return JSONObject().put("prepared", true).put("chunks", chunks.size).put("voice", edgeVoice)
    }

    /**
     * Short "thinking" cue for live voice conversations: if no reply is
     * being synthesised or spoken yet, play a brief cached Nanami filler
     * ("少々お待ちください" etc.) so the user hears the request landed.
     * Fillers are synthesised once and cached as MP3 files; a real reply
     * replaces the filler on the speech player when it arrives.
     */
    fun speakFiller(): JSONObject {
        if (speechState == "speaking" || speechState == "synthesizing" || speechState == "queued") return speechStatus()
        if (!AppSettings.read(context).optBoolean("edge_tts", true)) return speechStatus()
        val cached = FILLER_TEXTS.indices.map { "speech/filler12-$it.mp3" }
            .filter { try { DeviceBridge.workspaceFile(context, it).isFile } catch (_: Exception) { false } }
        if (cached.isEmpty()) {
            // First time: synthesise the first filler now and the rest in
            // the background for later turns.
            speechExecutor.execute {
                try {
                    Startup.ensurePython(context)
                    val module = Python.getInstance().getModule("androidtv.edge_tts_engine")
                    FILLER_TEXTS.forEachIndexed { index, filler ->
                        val file = DeviceBridge.workspaceFile(context, "speech/filler12-$index.mp3")
                        file.parentFile?.mkdirs()
                        if (!file.isFile) module.callAttr("synthesize", filler, EDGE_DEFAULT_VOICE, file.absolutePath)
                        if (index == 0) mainHandler.post { playFiller("speech/filler12-0.mp3") }
                    }
                } catch (_: Exception) { }
            }
            return speechStatus()
        }
        playFiller(cached.random())
        return speechStatus()
    }

    private fun playFiller(relative: String) {
        if (speechState == "speaking" || speechState == "synthesizing" || speechState == "queued") return
        guardMusicVolume()
        speechJob = "filler-" + UUID.randomUUID().toString()
        speechEngine = EDGE_ENGINE
        speechVoice = EDGE_DEFAULT_VOICE
        edgePlayed = false
        edgeFallbackText = null
        speechState = "queued"
        speechPlayer.setMediaItem(MediaItem.fromUri(DeviceBridge.resourceUri(context, relative)))
        speechPlayer.prepare()
        speechPlayer.play()
    }

    fun speechStatus(): JSONObject {
        noteMusicVolume()
        return JSONObject().put("ready", speechReady).put("state", speechState)
        .put("job_id", speechJob)
        .put("text", speechText)
        .put("engine", if (speechEngine.isNotEmpty()) speechEngine else tts?.defaultEngine ?: JSONObject.NULL)
        .put("voice", if (speechVoice.isNotEmpty()) speechVoice else tts?.voice?.name ?: JSONObject.NULL)
        .put("language", tts?.voice?.locale?.toLanguageTag() ?: JSONObject.NULL)
    }

    // Music ducking for conversation: there is no AEC on this device,
    // so music playing through the speaker reaches the microphone at
    // nearly full level and masks the user's voice (sessions fail to
    // start, or the recogniser hears mostly music). While he is
    // talking to Muse the media player drops to a fraction and
    // comes back afterwards.
    @Volatile private var mediaDucked = false
    fun isMediaPlaying(): Boolean = try { player.isPlaying } catch (_: Exception) { false }
    fun duckMedia(duck: Boolean) {
        if (mediaDucked == duck) return
        mediaDucked = duck
        try { player.volume = if (duck) 0.15f else 1.0f } catch (_: Exception) { }
    }

    // Barge-in ducking: while the user starts talking over a reply,
    // the speech player's volume drops at once so the reply yields;
    // the full stop follows only if the user's speech sustains. A
    // false duck is just a brief dip, so this stage can react fast.
    @Volatile private var speechDucked = false
    fun duckSpeech(duck: Boolean) {
        speechDucked = duck
        try { speechPlayer.volume = if (duck) 0.15f else 1.0f } catch (_: Exception) { }
    }

    fun stopSpeech(): JSONObject {
        duckSpeech(false)
        tts?.stop()
        speechPlayer.stop()
        speechPlayer.clearMediaItems()
        edgeFallbackText = null
        speechText = ""
        speechState = "stopped"
        GadgetService.playbackActive(false, "speech")
        return speechStatus()
    }

    fun close() {
        tts?.stop()
        tts?.shutdown()
        speechExecutor.shutdownNow()
        speechPlayer.release()
        mediaSession.release()
        player.release()
        GadgetService.playbackActive(false)
        GadgetService.playbackActive(false, "speech")
    }

    companion object {
        private const val EDGE_ENGINE = "microsoft-edge-tts"
        private const val EDGE_DEFAULT_VOICE = "ja-JP-NanamiNeural"
        private val FILLER_TEXTS = listOf(
            "はい、少々お待ちください。",
            "考え中です。少々お待ちを。",
            "はい、確認しています。",
        )
    }
}
