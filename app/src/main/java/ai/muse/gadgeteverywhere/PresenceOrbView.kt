package ai.muse.gadgeteverywhere

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The living presence of the assistant, drawn only with light on pure
 * black (which is transparent on the glasses): a dark glass-like sphere
 * whose colour comes from light, in the dark-track language of the
 * reference study - deep blue structure (#111950 / #09129D / #1937D1),
 * a light-blue limb (#63A7E2), a specular rim on the light-facing edge
 * only, and rationed colour held INSIDE one object (cyan, violet and a
 * touch of warm yellow, as separate soft blobs, never a spectrum sweep
 * across the UI).
 *
 * Motion carries state, never decoration:
 * - IDLE: slow breathing, dim blobs.
 * - LISTENING: blobs brighten and lean toward the incoming voice level.
 * - THINKING: the blobs drift and gather, a bright rim segment travels
 *   around the sphere; the rest of the screen stays still.
 * - SPEAKING: the sphere pulses with the playback level.
 * Everything is procedural (gradients and alpha at device resolution),
 * so there is no bitmap to look coarse. Transitions ease toward their
 * targets, so state changes never jump.
 */
class PresenceOrbView(context: Context) : View(context) {
    enum class State { OFF, IDLE, LISTENING, THINKING, SPEAKING }

    @Volatile var state: State = State.OFF
    @Volatile private var level: Double = 0.0
    fun setLevel(v: Double) { level = v.coerceIn(0.0, 1.0) }

    private var animating = false
    private var smoothLevel = 0.0
    // Eased state parameters.
    private var glow = 0.25
    private var blobAlpha = 50.0
    private var orbitSpeed = 0.15
    private var rimSweepAlpha = 0.0

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animating = true
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        animating = false
        super.onDetachedFromWindow()
    }

    private fun ease(cur: Double, target: Double, rate: Double): Double = cur + (target - cur) * rate

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (state == State.OFF) { if (animating) postInvalidateOnAnimation(); return }
        val t = SystemClock.elapsedRealtime() / 1000.0

        // Ease state parameters toward their targets (per-frame rate
        // tuned for ~60fps; motion stays smooth at lower rates too).
        val targets = when (state) {
            State.IDLE -> doubleArrayOf(0.30, 55.0, 0.15, 0.0)
            State.LISTENING -> doubleArrayOf(0.55, 120.0, 0.35, 0.0)
            State.THINKING -> doubleArrayOf(0.75, 165.0, 1.0, 120.0)
            State.SPEAKING -> doubleArrayOf(0.65, 150.0, 0.5, 0.0)
            State.OFF -> doubleArrayOf(0.0, 0.0, 0.0, 0.0)
        }
        glow = ease(glow, targets[0], 0.04)
        blobAlpha = ease(blobAlpha, targets[1], 0.04)
        orbitSpeed = ease(orbitSpeed, targets[2], 0.02)
        rimSweepAlpha = ease(rimSweepAlpha, targets[3], 0.05)
        smoothLevel += (level - smoothLevel) * 0.18

        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2f; val cy = h / 2f
        val baseR = min(w, h) / 2f * 0.80f
        val breathe = when (state) {
            State.IDLE -> 1.0 + 0.020 * sin(t * 2.0 * Math.PI / 3.6)
            State.THINKING -> 1.0 + 0.012 * sin(t * 2.0 * Math.PI / 1.4)
            else -> 1.0
        }
        val pulse = when (state) {
            State.SPEAKING -> 1.0 + smoothLevel * 0.055
            State.LISTENING -> 1.0 + smoothLevel * 0.035
            else -> 1.0
        }
        val r = (baseR.toDouble() * breathe * pulse).toFloat()

        // 1) Outer glow: the sphere's light spilling onto the black.
        val glowR = (r.toDouble() * (1.45 + 0.10 * glow)).toFloat()
        paint.shader = RadialGradient(cx, cy, glowR,
            intArrayOf(Color.argb((70 * glow).toInt(), 0x19, 0x37, 0xD1),
                Color.argb((26 * glow).toInt(), 0x11, 0x19, 0x50),
                Color.TRANSPARENT),
            floatArrayOf(0f, 0.55f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, glowR, paint)

        // 2) Sphere body: one consistent light source, upper left.
        paint.shader = RadialGradient(cx - r * 0.38f, cy - r * 0.42f, r * 1.55f,
            intArrayOf(Color.argb(238, 0x63, 0xA7, 0xE2),
                Color.argb(225, 0x19, 0x37, 0xD1),
                Color.argb(235, 0x09, 0x12, 0x9D),
                Color.argb(245, 0x01, 0x01, 0x03)),
            floatArrayOf(0f, 0.42f, 0.78f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx, cy, r, paint)
        paint.shader = null

        // 3) Inner colour blobs, clipped to the sphere: separate soft
        // masses of light, drifting on slow orbits.
        clipPath.reset(); clipPath.addCircle(cx, cy, r * 0.985f, Path.Direction.CW)
        canvas.save(); canvas.clipPath(clipPath)
        val blobs = arrayOf(
            // colour, orbit radius, angular speed factor, phase, size
            doubleArrayOf(0x46C8E8.toDouble(), 0.34, 1.0, 0.0, 0.52),
            doubleArrayOf(0x7A5CFF.toDouble(), 0.42, -0.7, 2.1, 0.60),
            doubleArrayOf(0xF2C14E.toDouble(), 0.26, 0.55, 4.2, 0.34)
        )
        for (b in blobs) {
            val ang = t * orbitSpeed * b[2] + b[3]
            val bx = cx + (cos(ang) * r.toDouble() * b[1]).toFloat()
            val by = cy + (sin(ang * 1.3) * r.toDouble() * b[1] * 0.8).toFloat()
            val br = (r.toDouble() * b[4] * (1.0 + 0.15 * smoothLevel)).toFloat()
            val col = b[0].toInt()
            paint.shader = RadialGradient(bx, by, br,
                intArrayOf(Color.argb(blobAlpha.toInt(), Color.red(col), Color.green(col), Color.blue(col)), Color.TRANSPARENT),
                floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
            canvas.drawCircle(bx, by, br, paint)
        }
        paint.shader = null
        canvas.restore()

        // 4) Specular rim on the light-facing edge only (upper left),
        // plus a soft underlay so it reads as material, not a line.
        paint.style = Paint.Style.STROKE
        paint.strokeCap = Paint.Cap.ROUND
        paint.strokeWidth = r * 0.075f
        paint.color = Color.argb(36, 0xAF, 0xB3, 0xC3)
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -168f, 84f, false, paint)
        paint.strokeWidth = r * 0.032f
        paint.color = Color.argb(150, 0xAF, 0xB3, 0xC3)
        canvas.drawArc(cx - r, cy - r, cx + r, cy + r, -166f, 80f, false, paint)

        // 5) Thinking: a bright segment travelling the rim.
        if (rimSweepAlpha > 4) {
            val start = ((t * 140.0) % 360.0).toFloat()
            paint.strokeWidth = r * 0.045f
            paint.color = Color.argb(rimSweepAlpha.toInt(), 0x63, 0xA7, 0xE2)
            canvas.drawArc(cx - r, cy - r, cx + r, cy + r, start, 64f, false, paint)
        }
        paint.style = Paint.Style.FILL

        // 6) Top specular highlight: a small soft pool of light.
        paint.shader = RadialGradient(cx - r * 0.36f, cy - r * 0.44f, r * 0.30f,
            intArrayOf(Color.argb(95, 255, 255, 255), Color.TRANSPARENT),
            floatArrayOf(0f, 1f), Shader.TileMode.CLAMP)
        canvas.drawCircle(cx - r * 0.36f, cy - r * 0.44f, r * 0.30f, paint)
        paint.shader = null

        if (animating) postInvalidateOnAnimation()
    }
}
