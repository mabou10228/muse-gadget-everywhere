package ai.muse.gadgeteverywhere

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import kotlin.math.sqrt

/**
 * Raw-audio prosody watcher used alongside the speech recogniser.
 *
 * The standard recogniser returns text only - no pitch, no intonation -
 * so the app analyses the microphone signal itself while a session is
 * listening: for each short window it estimates the fundamental
 * frequency by autocorrelation and tracks how the pitch moves at the
 * end of the most recent voiced stretch. Japanese gives the ending
 * away much of the time: a clear final fall reads as a completed
 * statement, while a level or rising tail reads as a continuation
 * (the speaker paused mid-thought) or a question contour. The
 * self-endpointing logic uses [lastEnding] to decide how long to wait
 * before committing a stable partial transcript. Only a level ending
 * earns extra patience (+1 s): a rising final contour is usually a
 * complete question and a falling one a complete statement, and
 * neither may be delayed - conversation speed wins.
 *
 * Everything here is best-effort: any failure leaves [lastEnding] at
 * UNKNOWN and callers behave exactly as if the monitor did not exist.
 */
class ProsodyMonitor {

    enum class Ending { UNKNOWN, FALLING, LEVEL, RISING }

    @Volatile var lastEnding: Ending = Ending.UNKNOWN
        private set

    @Volatile private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread {
            var rec: AudioRecord? = null
            try {
                val rate = 16000
                val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuf <= 0) return@Thread
                rec = try {
                    AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate / 2))
                } catch (e: Exception) {
                    AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, rate / 2))
                }
                record = rec
                rec.startRecording()
                val frame = ShortArray(2048) // ~128 ms per frame
                val recentF0 = ArrayDeque<Double>() // voiced F0 estimates, newest last
                var silentFrames = 0
                while (running) {
                    val n = rec.read(frame, 0, frame.size)
                    if (n <= 0) continue
                    var sumSq = 0.0
                    for (i in 0 until n) sumSq += frame[i].toDouble() * frame[i]
                    val rms = sqrt(sumSq / n)
                    if (rms < 500.0) {
                        // Silence: once a voiced stretch has clearly
                        // ended, classify how its pitch was moving.
                        silentFrames++
                        if (silentFrames == 3 && recentF0.size >= 4) {
                            lastEnding = classify(recentF0)
                        }
                        if (silentFrames > 12) recentF0.clear()
                        continue
                    }
                    silentFrames = 0
                    val f0 = estimateF0(frame, n, rate)
                    if (f0 != null) {
                        recentF0.addLast(f0)
                        while (recentF0.size > 24) recentF0.removeFirst() // ~3 s of voicing
                    }
                }
            } catch (e: Exception) {
                // Monitor is optional; stay silent on failure.
            } finally {
                try { rec?.stop() } catch (e: Exception) { }
                try { rec?.release() } catch (e: Exception) { }
                record = null
            }
        }.apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        try { record?.stop() } catch (e: Exception) { }
        thread = null
    }

    fun reset() {
        lastEnding = Ending.UNKNOWN
    }

    private fun classify(f0s: ArrayDeque<Double>): Ending {
        // Compare the mean pitch of the last third of the voiced stretch
        // with the third before it.
        val list = f0s.toList()
        val third = maxOf(1, list.size / 3)
        val tail = list.subList(list.size - third, list.size).average()
        val head = list.subList(list.size - 2 * third, list.size - third).average()
        if (head <= 0) return Ending.UNKNOWN
        val ratio = tail / head
        return when {
            ratio > 1.08 -> Ending.RISING
            ratio < 0.92 -> Ending.FALLING
            else -> Ending.LEVEL
        }
    }

    /** Autocorrelation pitch estimate for 70-400 Hz, or null if unvoiced. */
    private fun estimateF0(frame: ShortArray, n: Int, rate: Int): Double? {
        val minLag = rate / 400
        val maxLag = rate / 70
        var bestLag = -1
        var bestCorr = 0.0
        var energy = 0.0
        for (i in 0 until n) energy += frame[i].toDouble() * frame[i]
        if (energy <= 0) return null
        for (lag in minLag..maxLag) {
            var corr = 0.0
            var count = 0
            var i = 0
            while (i + lag < n) {
                corr += frame[i].toDouble() * frame[i + lag]
                count++
                i += 2 // subsample for speed; pitch range is forgiving
            }
            if (count == 0) continue
            val norm = corr / energy
            if (norm > bestCorr) {
                bestCorr = norm
                bestLag = lag
            }
        }
        if (bestLag < 0 || bestCorr < 0.35) return null
        return rate.toDouble() / bestLag
    }
}
