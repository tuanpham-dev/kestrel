package app.kestrel.linux.desktop

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import app.kestrel.linux.input.Haptics
import app.kestrel.linux.ui.Theme

/**
 * The press-and-hold ring: a 56 dp ring around the finger that fills clockwise from
 * 12 o'clock while the compositor waits for the right-click. The compositor decides when it shows
 * and goes (`Compositor.onGesture`); this only draws. It is a child of the container that holds the
 * Linux picture, so a lifted or zoomed picture takes it along.
 */
class GestureOverlay(ctx: Context) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4 * d }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4 * d; strokeCap = Paint.Cap.ROUND }
    /** A dark halo under the ring (1.5 dp each side), so it reads at 3:1 over any content, light or dark. */
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4 * d + 3 * d; strokeCap = Paint.Cap.ROUND; color = 0x99000000.toInt() }
    private val box = RectF()
    private var cx = 0f
    private var cy = 0f
    private var shown = false
    private var fraction = 0f
    private var anim: ValueAnimator? = null

    init {
        isClickable = false; isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        retheme()
    }

    /** Colours from the current theme. */
    fun retheme() {
        val t = Theme.tokens(context)
        track.color = (t.text and 0x00FFFFFF) or (0x40 shl 24) // the text colour at 25%
        arc.color = t.accent
        invalidate()
    }

    /** The feedback call of the compositor, already on the main thread: [kind] as `Compositor.onGesture`. */
    fun onGesture(kind: Int, x: Int, y: Int, a: Int, b: Int) {
        when (kind) {
            0 -> start(x.toFloat(), y.toFloat(), a, b)
            1 -> stop()
            2 -> if (hasWindowFocus()) Haptics.tick(this, Haptics.fromCompositor(a))
        }
    }

    private fun start(x: Float, y: Float, elapsed: Int, untilFull: Int) {
        anim?.cancel()
        cx = x; cy = y; shown = true
        val total = (elapsed + untilFull).coerceAtLeast(1)
        val from = (elapsed.toFloat() / total).coerceIn(0f, 1f)
        fraction = from
        anim = ValueAnimator.ofFloat(from, 1f).apply {
            duration = untilFull.coerceAtLeast(1).toLong()
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { fraction = it.animatedValue as Float; invalidate() }
            start()
        }
        invalidate()
    }

    private fun stop() {
        anim?.cancel(); anim = null
        if (shown) { shown = false; invalidate() }
    }

    override fun onDetachedFromWindow() { stop(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        if (!shown) return
        val r = 28 * d - track.strokeWidth / 2
        box.set(cx - r, cy - r, cx + r, cy + r)
        c.drawCircle(cx, cy, r, halo)
        c.drawCircle(cx, cy, r, track)
        if (fraction > 0f) c.drawArc(box, -90f, 360f * fraction, false, halo)
        c.drawArc(box, -90f, 360f * fraction, false, arc)
    }
}
