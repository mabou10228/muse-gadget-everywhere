package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import kotlin.math.sin

/**
 * Flat Material-style voice level indicator: five solid rounded bars,
 * the pattern Google's own XR voice input indicator uses - no glow, no
 * blur, no gradients. Bar colour carries the state (never colour alone:
 * the status line next to it always names the state in words too).
 *
 *  - LISTENING: bars follow the live microphone level.
 *  - SPEAKING: bars run a self-animated speech rhythm while Muse talks.
 *  - THINKING: a peak steps left to right across the bars and loops.
 *  - IDLE: bars rest low with a barely-there breathing motion.
 *  - OFF: bars sit at minimum in a dim outline tone.
 */
class LevelBarsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class State { OFF, IDLE, LISTENING, THINKING, SPEAKING }

    @Volatile var state: State = State.OFF
    @Volatile private var level = 0.0

    /** Live audio level, 0..1 (the caller maps its RMS). */
    fun setLevel(value: Double) {
        level = value.coerceIn(0.0, 1.0)
    }

    private var running = false
    private var startNs = 0L
    private val heights = DoubleArray(BAR_COUNT) { MIN_FRACTION }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (startNs == 0L) startNs = frameTimeNanos
            updateHeights(frameTimeNanos)
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun updateHeights(nowNs: Long) {
        val t = (nowNs - startNs) / 1e9
        for (i in 0 until BAR_COUNT) {
            val target = when (state) {
                State.OFF -> MIN_FRACTION
                State.IDLE -> 0.16 + 0.03 * sin(t * 1.8 + i * 1.1)
                State.LISTENING -> (0.14 + level * FACTORS[i] + level * 0.08 * sin(t * 7.0 + i * 1.3)).coerceIn(0.08, 1.0)
                State.THINKING -> {
                    // Travelling peak: the tall bar steps left to right
                    // and loops - the motion Google's own hardware uses
                    // for "thinking". One bar per ~150 ms.
                    val step = (t / 0.15).toInt() % (BAR_COUNT + 2)
                    when (kotlin.math.abs(i - (step - 1))) {
                        0 -> 1.0
                        1 -> 0.6
                        2 -> 0.3
                        else -> 0.14
                    }
                }
                State.SPEAKING -> (0.42 + 0.30 * sin(t * 6.0 + i * 1.1) + 0.18 * sin(t * 9.7 + i * 2.0)).coerceIn(0.1, 1.0)
            }
            heights[i] += (target - heights[i]) * 0.35
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return
        paint.color = when (state) {
            State.SPEAKING -> COLOR_SPEAKING
            State.THINKING -> COLOR_THINKING
            State.OFF -> COLOR_OFF
            else -> COLOR_LISTENING
        }
        val barW = w * 0.11f
        val gap = (w - barW * BAR_COUNT) / (BAR_COUNT - 1)
        val radius = barW / 2f
        for (i in 0 until BAR_COUNT) {
            val barH = (h * heights[i]).toFloat().coerceAtLeast(barW)
            val left = i * (barW + gap)
            val top = (h - barH) / 2f
            rect.set(left, top, left + barW, top + barH)
            canvas.drawRoundRect(rect, radius, radius, paint)
        }
    }

    companion object {
        private const val BAR_COUNT = 5
        private const val MIN_FRACTION = 0.12
        private val FACTORS = doubleArrayOf(0.55, 0.85, 1.0, 0.8, 0.5)
        private val COLOR_LISTENING = Color.rgb(0x6E, 0xB4, 0xFF)
        private val COLOR_SPEAKING = Color.rgb(0xB7, 0x9C, 0xFF)
        private val COLOR_THINKING = Color.rgb(0x7D, 0xD8, 0xB0)
        private val COLOR_OFF = Color.rgb(0x49, 0x45, 0x4F)
    }
}
