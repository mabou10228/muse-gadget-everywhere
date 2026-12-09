package ai.muse.gadgeteverywhere

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Silero VAD (v5, ONNX) as a learned speech gate.
 *
 * The level-based gate cannot tell speech from any other loud sound:
 * a throat-clear, a cough or a clink crosses the RMS trigger exactly
 * like a word does, so the conversation reacted to all of them. This
 * model judges speech-ness from the sound's features instead (the
 * same principle as the server VADs in Gemini Live / GPT voice).
 *
 * Interface (verified against the bundled model): inputs "input"
 * [1,512] float (32 ms at 16 kHz), "state" [2,1,128] float, "sr"
 * int64 scalar; outputs "output" [1,1] probability and "stateN".
 *
 * Used only from the mic pipeline thread, so no synchronisation.
 * Any failure to load or run degrades to "no VAD": callers fall back
 * to the level-only logic unchanged.
 */
class VadGate private constructor(
    private val env: OrtEnvironment,
    private val session: OrtSession
) {
    private val window = FloatArray(512)
    private var filled = 0
    private var state = FloatArray(2 * 1 * 128)

    @Volatile var lastProbability = 0f
        private set

    // Field diagnostics: the first build swallowed every window
    // failure silently, so a VAD that never ran was indistinguishable
    // from a VAD that judged everything non-speech. These counters
    // and the first error are surfaced through gate.debug events.
    @Volatile var windowsRun = 0
        private set
    @Volatile var windowsFailed = 0
        private set
    @Volatile var lastError: String? = null
        private set
    @Volatile var peakProbability = 0f
        private set

    fun reset() {
        state = FloatArray(2 * 1 * 128)
        filled = 0
        lastProbability = 0f
    }

    /** Feed one PCM16-LE chunk; returns the latest speech probability. */
    fun probability(chunk: ByteArray, n: Int): Float {
        var i = 0
        while (i + 1 < n) {
            val v = (chunk[i].toInt() and 0xFF) or (chunk[i + 1].toInt() shl 8)
            window[filled++] = v / 32768f
            i += 2
            if (filled == window.size) {
                filled = 0
                runWindow()
            }
        }
        return lastProbability
    }

    private fun floatTensor(data: FloatArray, shape: LongArray): OnnxTensor {
        val buffer = ByteBuffer.allocateDirect(data.size * 4)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()
        buffer.put(data)
        buffer.rewind()
        return OnnxTensor.createTensor(env, buffer, shape)
    }

    private fun runWindow() {
        try {
            val input = floatTensor(window.copyOf(), longArrayOf(1, 512))
            val stateTensor = floatTensor(state.copyOf(), longArrayOf(2, 1, 128))
            val srBuffer = ByteBuffer.allocateDirect(8)
                .order(ByteOrder.nativeOrder()).asLongBuffer()
            srBuffer.put(16000L)
            srBuffer.rewind()
            val sr = OnnxTensor.createTensor(env, srBuffer, longArrayOf())
            val results = session.run(mapOf("input" to input, "state" to stateTensor, "sr" to sr))
            val out = results[0].value as Array<FloatArray>
            lastProbability = out[0][0]
            windowsRun++
            if (lastProbability > peakProbability) peakProbability = lastProbability
            val newState = results[1].value as Array<Array<FloatArray>>
            var k = 0
            for (a in newState) for (b in a) for (v in b) state[k++] = v
            results.close()
            input.close()
            stateTensor.close()
            sr.close()
        } catch (e: Exception) {
            // A failed window keeps the previous probability; the
            // level logic still bounds behaviour. The failure itself
            // is recorded so the field logs can tell a broken model
            // apart from a strict one.
            windowsFailed++
            if (lastError == null) lastError = e.javaClass.simpleName + ": " + (e.message ?: "")
        }
    }

    companion object {
        fun create(context: Context): VadGate? = try {
            val bytes = context.assets.open("silero_vad.onnx").use { it.readBytes() }
            val env = OrtEnvironment.getEnvironment()
            val session = env.createSession(bytes, OrtSession.SessionOptions())
            VadGate(env, session)
        } catch (_: Exception) {
            null
        }
    }
}
