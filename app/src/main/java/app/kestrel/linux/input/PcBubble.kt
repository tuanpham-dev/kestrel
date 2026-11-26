package app.kestrel.linux.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Outline
import android.graphics.Paint
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import app.kestrel.linux.ui.PathIcon
import app.kestrel.linux.ui.Theme
import app.kestrel.linux.desktop.QuickPanel
import kotlin.math.abs

/**
 * The keyboard shrunk to a round 48 dp button over the picture. It
 * drags anywhere inside its parent (8 dp from the edges at most), a move under the slop is a tap, and
 * where it was let go is reported as a fraction of the room it has ([PcPrefs.parseBubble] reads it
 * back), so it stays inside after a rotation. Main thread only.
 */
class PcBubble(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var t = Theme.tokens(ctx)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var icon = PathIcon(QuickPanel.KEYBOARD_ICON, t.onkbdaccent, (26 * d).toInt())
    private val slop = 8 * d

    /** The fractions (x, y) of the free room where the bubble was dropped. */
    var onDropped: (Float, Float) -> Unit = { _, _ -> }
    var onTap: () -> Unit = {}

    private var downX = 0f
    private var downY = 0f
    private var startX = 0f
    private var startY = 0f
    private var dragging = false
    /** A finger is moving the bubble: its place is not set from outside meanwhile. */
    val isDragging: Boolean get() = dragging

    init {
        contentDescription = "PC keyboard, tap to open"
        isClickable = true
        isFocusable = false
        elevation = 6 * d
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) }
        }
        setOnClickListener { Haptics.tick(this, Haptics.Kind.KEY); onTap() }
    }

    fun sizePx() = (48 * d).toInt()
    private fun margin() = 8 * d

    /** Puts the bubble at the fractions ([fx], [fy]) of the room inside a [w] x [h] parent. */
    fun place(fx: Float, fy: Float, w: Int, h: Int) {
        val rx = (w - sizePx() - 2 * margin()).coerceAtLeast(0f)
        val ry = (h - sizePx() - 2 * margin()).coerceAtLeast(0f)
        x = margin() + fx.coerceIn(0f, 1f) * rx
        y = margin() + fy.coerceIn(0f, 1f) * ry
    }

    /** The fractions of the room where the bubble is now. */
    private fun fractions(w: Int, h: Int): Pair<Float, Float> {
        val rx = (w - sizePx() - 2 * margin()).coerceAtLeast(1f)
        val ry = (h - sizePx() - 2 * margin()).coerceAtLeast(1f)
        return ((x - margin()) / rx).coerceIn(0f, 1f) to ((y - margin()) / ry).coerceIn(0f, 1f)
    }

    /** True when ([px], [py]) in the parent's pixels is on the bubble. */
    fun contains(px: Float, py: Float): Boolean = visibility == VISIBLE && px >= x && px < x + width && py >= y && py < y + height

    fun retheme(tokens: Theme.Tokens) {
        t = tokens
        icon = PathIcon(QuickPanel.KEYBOARD_ICON, t.onkbdaccent, (26 * d).toInt())
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        fill.color = t.kbdaccent
        c.drawCircle(width / 2f, height / 2f, width / 2f, fill)
        val s = (26 * d).toInt()
        icon.setBounds((width - s) / 2, (height - s) / 2, (width + s) / 2, (height + s) / 2)
        icon.draw(c)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val p = parent as? View ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; startX = x; startY = y; dragging = false
                parent.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.rawX - downX; val dy = e.rawY - downY
                if (!dragging && (abs(dx) > slop || abs(dy) > slop)) dragging = true
                if (dragging) {
                    x = (startX + dx).coerceIn(margin(), (p.width - width - margin()).coerceAtLeast(margin()))
                    y = (startY + dy).coerceIn(margin(), (p.height - height - margin()).coerceAtLeast(margin()))
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) { dragging = false; val f = fractions(p.width, p.height); onDropped(f.first, f.second) }
                else performClick()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (dragging) { dragging = false; val f = fractions(p.width, p.height); onDropped(f.first, f.second) }
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()
}
