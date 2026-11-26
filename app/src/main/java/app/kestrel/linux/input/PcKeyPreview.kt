package app.kestrel.linux.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import app.kestrel.linux.ui.Theme

/**
 * Which keys show a preview and where it goes: pure, so the rules are unit tests.
 * Only the Full layout's character keys (letters, digits, symbols, the Fn layer's symbols); never Space, Enter,
 * Backspace, Tab, Esc, arrows, modifiers, Fn or F-keys, and never in the Game layout.
 */
object PreviewRule {
    /** Evdev codes of the keys that type a character: the digit row, the three letter rows and their symbols. */
    fun charCode(code: Int): Boolean = code in 2..13 || code in 16..27 || code in 30..41 || code in 43..53

    /** [fnOn]: the Fn layer is on (latched, locked or held), so a key with an Fn-layer key is that key. */
    fun shows(k: PcKey, fnOn: Boolean, game: Boolean): Boolean {
        if (game || k.role != Role.KEY) return false
        val code = if (fnOn && k.fn != null) k.fn.code else k.code
        return charCode(code)
    }

    /**
     * The preview's rectangle for a key at ([kx], [ky]) sized [kw] x [kh], in a window [w] x [h] (all px, [d] the
     * density), as left, top, right, bottom: above the key; a key too near the top has it beside itself, and it
     * never leaves the window.
     */
    fun place(kx: Float, ky: Float, kw: Float, kh: Float, w: Float, h: Float, d: Float): FloatArray {
        val pw = maxOf(48 * d, minOf(kw * 1.25f, kw + 20 * d)).coerceAtMost(w)
        val ph = maxOf(56 * d, kh * 1.4f).coerceAtMost(h)
        val gap = 6 * d
        var left = kx + kw / 2 - pw / 2
        var top = ky - gap - ph
        if (top < 0) {
            // no room above: beside the key, on the side with room (right first), centred on it
            left = if (kx + kw + gap + pw <= w) kx + kw + gap else kx - gap - pw
            top = ky + kh / 2 - ph / 2
        }
        left = left.coerceIn(0f, w - pw)
        top = top.coerceIn(0f, h - ph)
        return floatArrayOf(left, top, left + pw, top + ph)
    }
}

/**
 * The key previews over the whole window: one enlarged key per finger, drawn by the keyboard's controller
 * ([PcKeyboard]) above the key a finger is on, kept about [LINGER_MS] after it lifts. It never takes a touch.
 * Main thread only.
 */
class PcKeyPreview(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var t = Theme.tokens(ctx)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); textAlign = Paint.Align.CENTER }

    private class Shown(val rect: RectF, val label: String, var until: Long = Long.MAX_VALUE)
    private val shown = LinkedHashMap<Int, Shown>()
    /** See-through and the overlay layouts: the preview takes the keys' alpha. */
    var alphaMode = false

    private val expire = Runnable { prune() }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean = false

    fun retheme(tokens: Theme.Tokens) { t = tokens; invalidate() }

    /** Finger [id] is on a key at [key] (window px) that reads [label]. */
    fun show(id: Int, key: RectF, label: String) {
        if (width <= 0 || height <= 0 || label.isEmpty()) return
        val r = PreviewRule.place(key.left, key.top, key.width(), key.height(), width.toFloat(), height.toFloat(), d)
        shown[id] = Shown(RectF(r[0], r[1], r[2], r[3]), label)
        invalidate()
    }

    /** Finger [id] lifted: its preview goes a moment later. */
    fun lift(id: Int) {
        val s = shown[id] ?: return
        s.until = SystemClock.uptimeMillis() + LINGER_MS
        removeCallbacks(expire)
        postDelayed(expire, LINGER_MS)
    }

    /** Every preview goes now (the keyboard hid or let go of its fingers). */
    fun clear() {
        removeCallbacks(expire)
        if (shown.isEmpty()) return
        shown.clear()
        invalidate()
    }

    private fun prune() {
        val now = SystemClock.uptimeMillis()
        val it = shown.values.iterator()
        var next = Long.MAX_VALUE
        while (it.hasNext()) { val s = it.next(); if (s.until <= now) it.remove() else if (s.until != Long.MAX_VALUE) next = minOf(next, s.until) }
        if (next != Long.MAX_VALUE) postDelayed(expire, next - now)
        invalidate()
    }

    /** Debug: one `preview <label> x y w h` line per preview, in screen pixels. */
    fun describe(): List<String> {
        val loc = IntArray(2).also { getLocationOnScreen(it) }
        return shown.values.map { s -> "preview ${s.label} ${loc[0] + s.rect.left.toInt()} ${loc[1] + s.rect.top.toInt()} ${s.rect.width().toInt()} ${s.rect.height().toInt()}" }
    }

    override fun onDetachedFromWindow() { clear(); super.onDetachedFromWindow() }

    override fun onDraw(c: Canvas) {
        if (shown.isEmpty()) return
        val a = if (alphaMode) (if (t.dark) 0xCC else 0xD9) else 0xFF
        val r = PcKeyboardView.KEY_RADIUS_DP * d
        fill.color = Color.argb(a, Color.red(t.kbdkey), Color.green(t.kbdkey), Color.blue(t.kbdkey))
        // a hairline so the preview reads on the keys under it and on any picture
        line.color = Color.argb(0x55, Color.red(t.kbdtext), Color.green(t.kbdtext), Color.blue(t.kbdtext)); line.strokeWidth = d
        text.color = t.kbdtext
        for (s in shown.values) {
            c.drawRoundRect(s.rect, r, r, fill)
            val inner = RectF(s.rect).apply { inset(d / 2, d / 2) }
            c.drawRoundRect(inner, r, r, line)
            var size = 28 * resources.displayMetrics.scaledDensity
            text.textSize = size
            while (size > 12 * d && text.measureText(s.label) > s.rect.width() - 8 * d) { size -= d; text.textSize = size }
            c.drawText(s.label, s.rect.centerX(), s.rect.centerY() - (text.ascent() + text.descent()) / 2, text)
        }
    }

    companion object {
        /** How long a preview stays after its finger lifts. */
        const val LINGER_MS = 100L
    }
}
