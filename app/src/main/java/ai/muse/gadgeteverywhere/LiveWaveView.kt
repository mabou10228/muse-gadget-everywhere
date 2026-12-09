package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Shader
import android.util.AttributeSet
import android.view.Choreographer
import android.view.View
import kotlin.math.PI
import kotlin.math.sin

/**
 * Gemini Live-style luminous waveform: a soft blue cloud anchored to the
 * bottom of the conversation screen, drawn as three layered sine waves
 * with vertical gradients (transparent at the top, saturated at the
 * bottom) into a half-resolution offscreen bitmap whose upscale gives
 * the blurred, edge-less look of the production shader visual.
 *
 * Behaviour by mode, mirroring the shipped Live choreography:
 *  - IDLE: slow, low "breathing" (about a 3.5 s cycle).
 *  - USER: amplitude follows the live microphone level.
 *  - SPEAKING: a larger self-oscillating ripple while Muse talks.
 *  - THINKING: low and slow while a reply is being prepared.
 *  - OFF: flat/invisible.
 */
class LiveWaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Mode { OFF, IDLE, USER, THINKING, SPEAKING }

    @Volatile var mode: Mode = Mode.OFF
    @Volatile private var level = 0.0

    /** Live audio level, 0..1 (the caller smooths/maps its RMS). */
    fun setLevel(value: Double) {
        level = value.coerceIn(0.0, 1.0)
    }

    private var running = false
    private var startNs = 0L
    private var amp = 0.0
    private var offscreen: Bitmap? = null
    private var offCanvas: Canvas? = null
    private val layerPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (startNs == 0L) startNs = frameTimeNanos
            updateAmp(frameTimeNanos)
            if (mode != Mode.OFF || amp >= 0.005) invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun updateAmp(nowNs: Long) {
        val t = (nowNs - startNs) / 1e9
        val target = when (mode) {
            Mode.OFF -> 0.0
            Mode.IDLE -> 0.10 + 0.05 * (0.5 + 0.5 * sin(t * 2.0 * PI / 3.5))
            Mode.THINKING -> 0.08 + 0.03 * (0.5 + 0.5 * sin(t * 2.0 * PI / 5.0))
            Mode.USER -> 0.12 + level * 0.88
            Mode.SPEAKING -> 0.45 + 0.30 * (0.5 + 0.5 * sin(t * 2.0 * PI / 0.9)) *
                (0.6 + 0.4 * sin(t * 2.0 * PI / 2.7))
        }
        // Fast attack, slower release, like a level meter.
        val rate = if (target > amp) 0.35 else 0.12
        amp += (target - amp) * rate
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

    private fun waveShape(u: Double, t: Double, speed: Double, seed: Double): Double {
        val s = 0.55 +
            0.30 * sin(u * 2.0 * PI * 1.3 + t * speed + seed) +
            0.20 * sin(u * 2.0 * PI * 2.7 - t * speed * 1.4 + seed * 2.0) +
            0.12 * sin(u * 2.0 * PI * 5.1 + t * speed * 2.3 + seed)
        return s.coerceIn(0.05, 1.2)
    }

    private fun drawLayer(
        oc: Canvas, sw: Int, sh: Int, t: Double,
        ampScale: Double, speed: Double, seed: Double, bottomColor: Int
    ) {
        val ampPx = (amp * ampScale * sh * 0.92).toFloat()
        if (ampPx < 1f) return
        val path = Path()
        path.moveTo(0f, sh.toFloat())
        var x = 0
        while (x <= sw) {
            val u = x.toDouble() / sw
            val y = sh - ampPx * waveShape(u, t, speed, seed).toFloat()
            path.lineTo(x.toFloat(), y.toFloat())
            x += 4
        }
        path.lineTo(sw.toFloat(), sh.toFloat())
        path.close()
        layerPaint.shader = LinearGradient(
            0f, sh - ampPx * 1.25f, 0f, sh.toFloat(),
            Color.TRANSPARENT, bottomColor, Shader.TileMode.CLAMP
        )
        oc.drawPath(path, layerPaint)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        if (amp < 0.005) return
        val sw = (w / 2).coerceAtLeast(1)
        val sh = (h / 2).coerceAtLeast(1)
        var bmp = offscreen
        if (bmp == null || bmp.width != sw || bmp.height != sh) {
            bmp?.recycle()
            bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            offscreen = bmp
            offCanvas = Canvas(bmp)
        }
        val oc = offCanvas ?: return
        oc.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
        val t = if (startNs == 0L) 0.0 else (System.nanoTime() - startNs) / 1e9
        // Back to front: deep blue mass, Gemini blue, cyan highlight.
        drawLayer(oc, sw, sh, t, 1.15, 0.55, 0.0, Color.argb(110, 30, 64, 175))
        drawLayer(oc, sw, sh, t, 0.95, 0.85, 1.7, Color.argb(150, 72, 147, 252))
        drawLayer(oc, sw, sh, t, 0.70, 1.30, 3.4, Color.argb(170, 103, 232, 249))
        canvas.save()
        canvas.scale(2f, 2f)
        canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
        canvas.restore()
    }
}
