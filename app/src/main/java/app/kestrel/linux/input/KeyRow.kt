package app.kestrel.linux.input

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.view.InputDevice
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.Compositor
import app.kestrel.linux.desktop.QuickPanel
import app.kestrel.linux.ui.PathIcon
import app.kestrel.linux.ui.Theme

/**
 * Modifiers held by the key row: a tap latches one (held for the next key, then
 * released), a second tap within [DOUBLE_MS] or a long press locks it (held until tapped again).
 * What is typed meanwhile, on the
 * row, on Android's keyboard or on a hardware keyboard, reaches Linux with them held.
 * Main thread only.
 */
object StickyMods {
    private val latched = linkedSetOf<Int>()
    private val locked = linkedSetOf<Int>()
    /** When each latched modifier was tapped (uptime ms): a second tap soon after locks it. */
    private val latchedAt = HashMap<Int, Long>()
    /** A second tap on a latched modifier within this many ms locks it. */
    const val DOUBLE_MS = 300L
    /** Where key events go (replaced in tests). */
    internal var sender: (Int, Int, Boolean) -> Unit = { r, c, d -> KeyRow.key(r, c, d) }
    /** The window the held modifiers went to (0: the desktop). */
    private var root = 0
    val listeners = mutableListOf<() -> Unit>()
    /**
     * Called before a modifier goes down: what Android's keyboard is still composing is committed
     * first, so it reaches Linux as text and not as shortcuts.
     */
    var beforeHold: (() -> Unit)? = null

    /** Modifiers a finger is on right now (the PC keyboard), and those of them that were off when it landed. */
    private val pressed = linkedSetOf<Int>()
    private val pressedFromOff = hashSetOf<Int>()
    /** Held this long or longer, a modifier is a plain hold: it does not latch. */
    const val HOLD_MS = 450L

    fun any() = latched.isNotEmpty() || locked.isNotEmpty() || pressed.isNotEmpty()
    /** A finger is on [code] now. */
    fun down(code: Int) = code in pressed
    /** 0 off, 1 latched, 2 locked */
    fun state(code: Int) = if (code in locked) 2 else if (code in latched) 1 else 0

    /** A tap at [now] (uptime ms): off latches; a latched one locks if tapped again soon, else releases; a locked one releases. */
    fun tap(code: Int, r: Int, now: Long = SystemClock.uptimeMillis()) {
        when (code) {
            in locked -> { locked.remove(code); send(code, false) }
            in latched -> {
                val soon = now - (latchedAt[code] ?: Long.MIN_VALUE / 2) <= DOUBLE_MS
                latchedAt.remove(code)
                if (soon) { latched.remove(code); locked.add(code) }
                else { latched.remove(code); send(code, false) }
            }
            else -> { hold(r); latched.add(code); latchedAt[code] = now; send(code, true) }
        }
        changed()
    }

    /** A finger lands on modifier [code] for window [r]: it goes down at once if it was off, and stays down while the finger does. */
    fun press(code: Int, r: Int) {
        if (code in pressed) return
        val off = code !in latched && code !in locked
        if (off) { hold(r); send(code, true); pressedFromOff.add(code) }
        pressed.add(code)
        changed()
    }

    /**
     * The finger leaves [code]. [plain]: another key went down meanwhile or the hold was long, so it
     * was a hold: it goes up, also if it was latched or locked before. Otherwise it is a tap, as
     * [tap] but without a second down.
     */
    fun lift(code: Int, r: Int, now: Long = SystemClock.uptimeMillis(), plain: Boolean) {
        if (!pressed.remove(code)) return
        val wasOff = pressedFromOff.remove(code)
        if (plain) {
            latched.remove(code); locked.remove(code); latchedAt.remove(code)
            send(code, false)
        } else when {
            code in locked -> { locked.remove(code); send(code, false) }
            code in latched -> {
                val soon = now - (latchedAt[code] ?: Long.MIN_VALUE / 2) <= DOUBLE_MS
                latchedAt.remove(code)
                latched.remove(code)
                if (soon) locked.add(code) else send(code, false)
            }
            wasOff -> { latched.add(code); latchedAt[code] = now }
            else -> send(code, false)
        }
        changed()
    }

    fun lock(code: Int, r: Int) {
        if (code in locked) return
        latchedAt.remove(code)
        if (!latched.remove(code)) { hold(r); send(code, true) }
        locked.add(code)
        changed()
    }

    /** A modifier goes down for window [r]: ones held for another window are released first. */
    private fun hold(r: Int) {
        if (any() && r != root) releaseAll()
        root = r
        beforeHold?.invoke()
    }

    /** A key went to Linux: the latched modifiers are released (the locked ones stay). */
    fun afterKey() {
        // one a finger is still on stays (the finger decides at its lift)
        val done = latched.filter { it !in pressed }
        if (done.isEmpty()) return
        for (c in done.asReversed()) send(c, false)
        latched.removeAll(done.toSet()); done.forEach { latchedAt.remove(it) }
        changed()
    }

    /**
     * All off, with their releases sent (the keyboard closed, the window lost the focus or went
     * away). Linux may have released them already; a release of a key it no longer holds is ignored.
     */
    fun releaseAll() {
        if (!any()) return
        for (c in (latched + locked + pressed).reversed()) send(c, false)
        latched.clear(); locked.clear(); latchedAt.clear(); pressed.clear(); pressedFromOff.clear()
        changed()
    }

    /** Window [r] went away: what it held is released. */
    fun releaseFor(r: Int) { if (root == r) releaseAll() }

    fun isModifier(code: Int) = code in MODIFIERS

    private fun send(code: Int, down: Boolean) = sender(root, code, down)
    private fun changed() = listeners.toList().forEach { it() }

    /** Ctrl, Shift, Alt, Super (left and right) as evdev codes. */
    private val MODIFIERS = setOf(29, 97, 42, 54, 56, 100, 125, 126)
}

/**
 * Keys Android's keyboard lacks: Esc, Tab, the modifiers, arrows, Home/End,
 * Page Up/Down, Delete and F1–F12 in a row above the on-screen keyboard while it is open.
 * A key is held as long as the finger is (Linux apps repeat it themselves); the modifiers are
 * [StickyMods]. The row never takes the focus, so the keyboard stays connected. It is not shown
 * while a hardware keyboard is connected unless Settings forces it, and Linux's screen ends
 * above it. Colours are the theme tokens: a latched
 * modifier is outlined in the accent, a locked one is filled with a lock glyph.
 */
class KeyRow(ctx: Context, private val root: Int) : HorizontalScrollView(ctx) {
    private class Key(val label: String, val code: Int, val spoken: String = label)

    private val d = resources.displayMetrics.density
    private val buttons = mutableListOf<Pair<TextView, Key>>()
    private var keyButton: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private val refresh: () -> Unit = { paint() }
    private var t = Theme.tokens(ctx)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    /** The height the row takes above the keyboard while shown (0: hidden). */
    var rowHeight = 0
    /** What the row and the solid PC keyboard take at the bottom together: [rowHeight] plus [extraBottom] (0: nothing). */
    var shownHeight = 0
    /** The solid PC keyboard's whole height, keys plus strip (0: hidden, a bubble or pass-through). */
    var extraBottom: () -> Int = { 0 }
    /** The row is not wanted now (the PC keyboard is chosen). */
    var hideRow: () -> Boolean = { false }
    /** The window's content ends above the keyboard and the row (else they overlay it and the caret slides into view). */
    var shrinking = false
    /** What the desktop does while the keyboard is open: `resize`, `zoom` or `lift`, as the system's setting was when it opened. */
    var mode = "lift"
    /** Resize only: the text cursor is below the shrunk picture (a window placed low), where sliding cannot show it: the picture lifts instead until the keyboard closes. */
    var fallback = false
    /** The PC keyboard lies over the picture (less than 240 dp would be left): Zoom slides the caret into view like Lift. */
    var overlayLift = false
    fun effective() = if ((mode == "resize" && fallback) || (mode == "zoom" && overlayLift)) "lift" else mode
    /** `lift`: how far the picture slides up (the height the keyboard and row cover), 0 while they are closed. */
    var liftBy = 0f
    /** Places the row and the content again (the configuration changed). */
    var update: () -> Unit = {}

    init {
        isFocusable = false
        isHorizontalScrollBarEnabled = false
        // the keys fade out at the row's edges while there is more to scroll to
        isHorizontalFadingEdgeEnabled = true
        setFadingEdgeLength((32 * d).toInt())
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; isFocusable = false; gravity = Gravity.CENTER_VERTICAL; setPadding((4 * d).toInt(), 0, (4 * d).toInt(), 0) }
        // the keyboard button: switches to the PC keyboard; the keyboard icon and "PC", so it reads as the way to it
        val pcBtn = TextView(ctx).apply {
            isFocusable = false
            isClickable = true
            text = "PC"
            textSize = 14f
            typeface = medium
            includeFontPadding = false
            gravity = Gravity.CENTER
            compoundDrawablePadding = (6 * d).toInt()
            setPadding((12 * d).toInt(), 0, (14 * d).toInt(), 0)
            minWidth = (44 * d).toInt()
            contentDescription = "Switch to the PC keyboard"
            setOnClickListener { Haptics.tick(this, Haptics.Kind.KEY); ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE).edit().putString(PcPrefs.KIND, PcPrefs.KIND_PC).apply() }
        }
        row.addView(pcBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (44 * d).toInt()).apply { setMargins((2 * d).toInt(), 0, (6 * d).toInt(), 0) })
        keyButton = pcBtn
        for (k in KEYS) {
            val b = TextView(ctx).apply {
                text = k.label
                textSize = 14f
                typeface = medium
                includeFontPadding = false
                gravity = Gravity.CENTER
                minWidth = (52 * d).toInt()
                compoundDrawablePadding = (5 * d).toInt()
                setPadding((12 * d).toInt(), 0, (12 * d).toInt(), 0)
                isFocusable = false
                isClickable = true
                contentDescription = k.spoken
            }
            b.setOnTouchListener { v, e -> touch(v as TextView, k, e) }
            row.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (44 * d).toInt()).apply { setMargins((2 * d).toInt(), 0, (2 * d).toInt(), 0) })
            buttons += b to k
        }
        addView(row, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        paint()
    }

    /** A theme change: the row is drawn again with the new tokens. */
    fun retheme(tokens: Theme.Tokens) { t = tokens; paint() }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); StickyMods.listeners += refresh; paint() }
    override fun onDetachedFromWindow() { StickyMods.listeners -= refresh; super.onDetachedFromWindow() }

    /** One finger on one key: the row takes no second finger (a key's state is the finger's). */
    private var active: TextView? = null
    private var pending: Runnable? = null
    private var sent = false
    private var locking = false

    private fun touch(v: TextView, k: Key, e: MotionEvent): Boolean {
        val mod = StickyMods.isModifier(k.code)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (active != null) return false
                active = v; v.isPressed = true; sent = false; locking = false
                paint()
                pending = if (mod) Runnable {
                    locking = true; Haptics.tick(v, Haptics.Kind.KEY_LOCK); StickyMods.lock(k.code, root)
                }.also { handler.postDelayed(it, LONG_MS) }
                // pressed a moment later: a finger that starts scrolling the row presses nothing
                else Runnable { sent = true; Haptics.tick(v, Haptics.Kind.KEY); key(root, k.code, true) }
                    .also { handler.postDelayed(it, PRESS_MS) }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active !== v) return false
                active = null; v.isPressed = false
                pending?.let { handler.removeCallbacks(it) }; pending = null
                val up = e.actionMasked == MotionEvent.ACTION_UP
                if (mod) {
                    if (!locking && up) StickyMods.tap(k.code, root)
                } else if (sent || up) {
                    if (!sent) key(root, k.code, true)
                    key(root, k.code, false)
                    StickyMods.afterKey()
                }
                paint()
            }
        }
        return true
    }

    private fun paint() {
        setBackgroundColor(t.rowbg)
        keyButton?.let {
            it.setCompoundDrawablesRelativeWithIntrinsicBounds(PathIcon(QuickPanel.KEYBOARD_ICON, t.kbdtext, (22 * d).toInt()), null, null, null)
            it.setTextColor(t.kbdtext)
            it.background = GradientDrawable().apply { cornerRadius = 8 * d; setColor(t.rowkey) }
        }
        for ((b, k) in buttons) {
            val s = StickyMods.state(k.code)
            // locked: the accent fill; latched: the key's own fill with a 2 dp accent outline
            val fill = when { s == 2 -> t.accent; b.isPressed -> t.sel; else -> t.rowkey }
            b.background = GradientDrawable().apply {
                cornerRadius = 8 * d
                setColor(fill)
                if (s == 1) setStroke((2 * d).toInt(), t.accent)
            }
            b.setTextColor(when (s) { 2 -> t.onaccent; 1 -> t.text; else -> t.kbdtext })
            b.setCompoundDrawablesRelativeWithIntrinsicBounds(if (s == 2) LockGlyph((12 * d).toInt(), t.onaccent) else null, null, null, null)
            b.contentDescription = k.spoken + when (s) { 2 -> ", locked"; 1 -> ", on for the next key"; else -> "" }
        }
    }

    companion object {
        private const val LONG_MS = 450L
        private const val PRESS_MS = 90L
        private val KEYS = listOf(
            Key("Esc", 1), Key("Tab", 15), Key("Ctrl", 29), Key("Alt", 56), Key("Shift", 42), Key("Super", 125),
            Key("←", 105, "Left"), Key("↓", 108, "Down"), Key("↑", 103, "Up"), Key("→", 106, "Right"),
            Key("Home", 102), Key("End", 107), Key("PgUp", 104, "Page Up"), Key("PgDn", 109, "Page Down"), Key("Del", 111, "Delete"), Key("Ins", 110, "Insert"),
        ) + (1..12).map { Key("F$it", if (it <= 10) 58 + it else 76 + it) }

        /** Sends evdev key [code] to window [r] (0: the desktop). */
        fun key(r: Int, code: Int, down: Boolean) {
            val now = SystemClock.uptimeMillis()
            if (r == 0) Compositor.input(Compositor.KEY, code, if (down) 1 else 0, time = now)
            else Compositor.inputFrom(r, Compositor.KEY, code, if (down) 1 else 0, time = now)
        }

        const val TAG = "kestrel-keyrow"

        /** The height window [v]'s row takes above the keyboard while shown (0: hidden or none). */
        fun shownHeight(v: View): Int = (v.rootView.findViewWithTag<KeyRow>(TAG))?.shownHeight ?: 0

        /** The keyboard mode in force for window [v]. */
        fun mode(v: View): String = (v.rootView.findViewWithTag<KeyRow>(TAG))?.effective() ?: "lift"

        /** Resize mode found the cursor below the shrunk picture: lift instead, until the keyboard closes. */
        fun fallbackToLift(v: View) { (v.rootView.findViewWithTag<KeyRow>(TAG))?.let { if (!it.fallback) { it.fallback = true; it.update() } } }

        /** `lift` mode: the height the picture slides up by now (0: not lifted). */
        fun liftBy(v: View): Float = (v.rootView.findViewWithTag<KeyRow>(TAG))?.liftBy ?: 0f

        /** The window's content is shrunk above the keyboard and row (so nothing needs to slide). */
        fun shrinks(v: View): Boolean = (v.rootView.findViewWithTag<KeyRow>(TAG))?.shrinking ?: false

        /** The keyboard mode of the active system. */
        private fun keyboardMode(ctx: Context): String =
            app.kestrel.linux.session.Systems.of(ctx).get(app.kestrel.linux.session.Paths(ctx).system)?.keyboardMode ?: "lift"

        private fun prefs(ctx: Context) = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)

        /**
         * A hardware keyboard is in use: the configuration says it is folded away (`hardKeyboardHidden`
         * YES: not), or says it is there (`keyboard` QWERTY, not hidden), else an enabled non-virtual
         * alphabetic keyboard in the input device list.
         */
        fun hardwareKeyboard(ctx: Context): Boolean {
            val c = ctx.resources.configuration
            if (c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_YES) return false
            if (c.keyboard == Configuration.KEYBOARD_QWERTY && c.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO) return true
            return InputDevice.getDeviceIds().any { id ->
                val dev = InputDevice.getDevice(id)
                dev != null && dev.isEnabled && !dev.isVirtual && dev.supportsSource(InputDevice.SOURCE_KEYBOARD) && dev.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
            }
        }

        /**
         * The row shows: it is on in Settings, and either no hardware keyboard is in use or the
         * on-screen keyboard is ([tallIme]: an inset of a real keyboard's height), and then while
         * Android's keyboard is up ([imeShown]). With a hardware keyboard and Settings forcing the
         * row, also whenever a Linux text field is active ([textInput]), before any key is typed.
         */
        fun wanted(ctx: Context, imeShown: Boolean, tallIme: Boolean, textInput: Boolean): Boolean {
            val p = prefs(ctx)
            // the PC keyboard is chosen: Android's keyboard never shows, so neither does its row
            if (PcPrefs.isPc(p)) return false
            if (!p.getBoolean("key_row", true)) return false
            if (tallIme || !hardwareKeyboard(ctx)) return imeShown
            return p.getBoolean("key_row_hw", false) && (imeShown || textInput)
        }

        /**
         * Puts [content] (the activity's view) and a key row for window [r] in the activity. What
         * is open at the bottom, Android's keyboard or Samsung's toolbar and the row, is never over
         * Linux: [content] ends above them (its bottom margin), and grows back when they close.
         */
        fun attach(a: Activity, content: View, r: Int): KeyRow {
            val outer = KeyboardFrame(a)
            outer.tag = KeyboardFrame.TAG
            val contentLp = FrameLayout.LayoutParams(-1, -1)
            outer.addView(content, contentLp)
            val row = KeyRow(a, r).apply { tag = TAG }
            val h = (52 * a.resources.displayMetrics.density).toInt()
            row.visibility = View.GONE
            outer.addView(row, FrameLayout.LayoutParams(-1, h, Gravity.BOTTOM))
            val pc = PcKeyboard(a, outer, row, r)
            outer.keyboard = pc
            row.extraBottom = { pc.extraBottom() }
            row.hideRow = { PcPrefs.isPc(prefs(a)) }
            a.setContentView(outer)
            var imeShown = false
            // the keyboard's height as the insets say (a window that Android does not resize or pan: the desktop's)
            var imeInset = 0
            var open = false
            val minLinux = (240 * a.resources.displayMetrics.density).toInt()
            val tallIme = (120 * a.resources.displayMetrics.density).toInt()
            fun place() {
                // the keyboard's top: the bottom of the window's visible frame (as KestrelView finds it)
                val visible = Rect().also { outer.getWindowVisibleDisplayFrame(it) }
                val loc = IntArray(2).also { outer.getLocationOnScreen(it) }
                // a floating keyboard (DeX) covers nothing: nothing is then taken from Linux either
                val gap = (outer.rootView.height - (loc[1] + outer.height)).coerceAtLeast(0)
                // One UI gives a free-form (pop-up) window no keyboard inset at all: only its visible frame ends above the
                // keyboard. A keyboard's height taken from the focused window's frame counts as the keyboard being up (Q3),
                // plus the part of the window below the screen's edge (a window larger than the screen)
                val byFrame = (loc[1] + outer.height - visible.bottom).coerceAtLeast(0)
                val frameIme = !imeShown && byFrame >= tallIme && outer.hasWindowFocus()
                val below = if (frameIme) (loc[1] + outer.height - a.windowManager.maximumWindowMetrics.bounds.bottom).coerceAtLeast(0) else 0
                val ime = imeShown || frameIme
                val covered = if (imeShown) maxOf(byFrame, imeInset - gap).coerceAtLeast(0) else if (frameIme) byFrame + below else 0
                val show = wanted(a, ime, covered >= tallIme, ImeBridge.wantsEditor(r)) && !row.hideRow()
                val vis = if (show) View.VISIBLE else View.GONE
                if (row.visibility != vis) {
                    row.visibility = vis
                    // the row went away: nothing is left held that it no longer shows
                    if (vis == View.GONE) StickyMods.releaseAll()
                }
                if (row.translationY != -covered.toFloat()) row.translationY = -covered.toFloat()
                row.rowHeight = if (vis == View.VISIBLE) h else 0
                row.shownHeight = row.rowHeight + row.extraBottom()
                // the system's keyboard mode is read when the keyboard opens: a change applies the next time
                val bottom = covered + row.shownHeight
                if (bottom > 0 && !open) row.mode = keyboardMode(a)
                if (bottom == 0) row.fallback = false
                open = bottom > 0
                val fits = outer.height - bottom >= minLinux
                row.overlayLift = !fits && bottom > 0 && row.extraBottom() > 0
                // resize: Linux ends above the keyboard (or its toolbar) and the row, if the session can follow
                // and enough is left; else they overlay it and the caret slides into view
                val shrink = row.effective() == "resize" && bottom > 0 && fits
                row.shrinking = shrink
                val margin = if (shrink) bottom else 0
                if (contentLp.bottomMargin != margin) { contentLp.bottomMargin = margin; content.layoutParams = contentLp }
                // zoom: the whole picture, scaled about the middle of its top edge to fit above them (centred, its top stays at
                // the top of the Linux area); nothing is resized
                val scale = if (row.effective() == "zoom" && bottom > 0 && fits) (outer.height - bottom).toFloat() / outer.height else 1f
                if (content.pivotX != content.width / 2f || content.pivotY != 0f) { content.pivotX = content.width / 2f; content.pivotY = 0f }
                SlideAnim.zoom(content).to(scale)
                // lift: the picture keeps its size and slides up by what they cover (the cursor may bring it back down)
                val lift = if (row.effective() == "lift" && bottom > 0 && (fits || row.overlayLift)) bottom.toFloat() else 0f
                if (row.liftBy != lift || row.effective() != "resize") { row.liftBy = lift; ImeBridge.reslide(r) }
            }
            row.update = { place() }
            outer.setOnApplyWindowInsetsListener { v, insets ->
                imeShown = insets.isVisible(android.view.WindowInsets.Type.ime())
                imeInset = if (imeShown) insets.getInsets(android.view.WindowInsets.Type.ime()).bottom else 0
                // at once, so the resize comes with this frame's layout (not after the content slid)
                place()
                insets
            }
            SlideAnim.follow(outer, content)
            outer.viewTreeObserver.addOnGlobalLayoutListener { place() }
            // a free-form window's keyboard is known from its frame only while it has the focus (Q3)
            outer.viewTreeObserver.addOnWindowFocusChangeListener { outer.post { place() } }
            // a keyboard plugged in or out, the settings changed (also from a window beside this one), a new theme
            val im = a.getSystemService(InputManager::class.java)
            val devices = object : InputManager.InputDeviceListener {
                override fun onInputDeviceAdded(id: Int) { outer.post { place() } }
                override fun onInputDeviceRemoved(id: Int) { outer.post { place() } }
                override fun onInputDeviceChanged(id: Int) { outer.post { place() } }
            }
            val textState: () -> Unit = { outer.post { place() } }
            val settings = SharedPreferences.OnSharedPreferenceChangeListener { _, k -> if (k == "key_row" || k == "key_row_hw" || k == PcPrefs.KIND) outer.post { place() } }
            outer.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    im.registerInputDeviceListener(devices, Handler(Looper.getMainLooper()))
                    prefs(a).registerOnSharedPreferenceChangeListener(settings)
                    ImeBridge.stateListeners += textState
                    place()
                }
                override fun onViewDetachedFromWindow(v: View) {
                    im.unregisterInputDeviceListener(devices)
                    prefs(a).unregisterOnSharedPreferenceChangeListener(settings)
                    ImeBridge.stateListeners -= textState
                }
            })
            Theme.listen(a) { row.retheme(it) }
            return row
        }
    }
}

/** The lock on a locked modifier (a padlock: a body and a shackle). Shared by the key row and the PC keyboard. */
internal class LockGlyph(private val px: Int, color: Int) : android.graphics.drawable.Drawable() {
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; style = android.graphics.Paint.Style.STROKE; strokeWidth = px / 12f; strokeCap = android.graphics.Paint.Cap.ROUND
    }
    init { setBounds(0, 0, px, px) }
    override fun getIntrinsicWidth() = px
    override fun getIntrinsicHeight() = px
    override fun draw(c: android.graphics.Canvas) {
        val u = px / 24f
        c.drawRoundRect(5 * u, 11 * u, 19 * u, 21 * u, 2 * u, 2 * u, p)
        c.drawArc(8 * u, 4 * u, 16 * u, 12 * u, 180f, 180f, false, p)
        c.drawLine(8 * u, 8 * u, 8 * u, 11 * u, p)
        c.drawLine(16 * u, 8 * u, 16 * u, 11 * u, p)
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
