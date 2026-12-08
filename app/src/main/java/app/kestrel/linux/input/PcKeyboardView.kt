package app.kestrel.linux.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.Rect
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.view.View.MeasureSpec
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import app.kestrel.linux.Compositor
import app.kestrel.linux.ui.Theme

/**
 * The PC keyboard's keys, drawn: one
 * custom `View`, no child views, no touch handling (the frame routes the fingers; [keyAt] and
 * [setPressed] are all it needs). For TalkBack it is one virtual node per key ([getAccessibilityNodeProvider]);
 * a double tap there is [onTapKey]. Labels come from [KeyLabels]; a latched modifier has a 2 dp accent
 * outline, a locked one is filled with the accent and a padlock, Caps Lock is lit while Linux has it
 * on, and Fn shows the same states. Main thread only.
 */
class PcKeyboardView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var t = Theme.tokens(ctx)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = medium; textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    private val arrow = Path()

    var layout: PcLayout = PcLayouts.TABLET
        set(v) { field = v; relayout(); requestLayout(); invalidate() }
    /** `s`, `m` or `l` (the Keyboard height setting). */
    var heightSetting = PcPrefs.DEFAULT_HEIGHT
        set(v) { if (field != v) { field = v; relayout(); requestLayout(); invalidate() } }
    /** A dragged height: every key row this many dp tall instead of [heightSetting]'s (null: the preset). */
    var customRowDp: Float? = null
        set(v) { if (field != v) { field = v; relayout(); requestLayout(); invalidate() } }

    /** The key rows' height in dp now. */
    fun rowDp(): Float = customRowDp ?: PcGeometry.rowDp(layout, heightSetting)
    /** See-through and the overlay layouts: keys are drawn translucent and the background is clear. */
    var alphaMode = false
        set(v) { field = v; invalidate() }
    /** The Fn state of the keyboard's key state: 0 off, 1 latched, 2 locked, 3 held. */
    var fnState: () -> Int = { 0 }

    /** TalkBack's click on a key: a tap, down and up (set by the controller). */
    var onTapKey: (Placed) -> Unit = {}

    /**
     * Pick mode (the Game layout's assign sheet): no latch, lock or send. A tap on a key calls [onPick] with its code (a modifier
     * its own code, an Fn-layer key its `fn.code`); Fn toggles the local Fn layer; keys that need Shift are dimmed; [picked] are filled.
     */
    var pickMode = false
        set(v) { field = v; invalidate() }
    var picked: List<Int> = emptyList()
        set(v) { field = v; invalidate() }
    var onPick: (Int) -> Unit = {}
    /**
     * Pick mode for the layout name card: what each key types, by its code; a key it gives no label for is drawn
     * dimmed and taps nothing, Fn included. Null: the keys read and pick as in the assign sheet.
     */
    var pickLabels: ((Int) -> String?)? = null
        set(v) { field = v; invalidate() }
    private var pickFn = false
    private var pickDown: Placed? = null

    private fun fnNow() = if (pickMode) (if (pickFn) 2 else 0) else fnState()

    private fun dimmed(k: PcKey) = pickMode && ((pickFn && k.fn?.shift == true) || pickLabels?.let { it(k.code) == null } == true)

    private fun pickedCode(k: PcKey): Int = if (pickFn && k.fn != null) k.fn.code else k.code

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!pickMode) return super.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { pickDown = keyAt(e.x, e.y, exact = true); return pickDown != null }
            MotionEvent.ACTION_UP -> {
                val down = pickDown; pickDown = null
                val up = keyAt(e.x, e.y, exact = true)
                if (down != null && up == down) tapPick(down)
                return true
            }
            MotionEvent.ACTION_CANCEL -> { pickDown = null; return true }
        }
        return pickDown != null
    }

    private fun tapPick(p: Placed) {
        val k = p.key
        when {
            k.role == Role.SPACER -> {}
            dimmed(k) -> {}
            k.role == Role.FN -> { pickFn = !pickFn; invalidate() }
            else -> {
                val code = pickedCode(k)
                if (code > 0) { Haptics.tick(this, Haptics.Kind.KEY); onPick(code) }
            }
        }
    }

    private var placed: List<Placed> = emptyList()
    private var a11yFocus = -1
    private var pressed: Set<Placed> = emptySet()

    private val repaint: () -> Unit = { invalidate() }
    private val keymap: () -> Unit = { KeyLabels.load(Compositor.keymapText); invalidate() }

    /** The keys, in pixels of this view. */
    fun keys(): List<Placed> = placed

    /** The Fn layer is on now (latched, locked or held): keys with an Fn-layer key read and send that key. */
    fun fnOn(): Boolean = fnNow() != 0

    /** What [p] reads now (for its preview). */
    fun labelFor(p: Placed): String = labelOf(p.key, fnOn())

    /** The key under ([x], [y]); [exact]: only inside the drawn shape, else the nearest within [reach] px. */
    fun keyAt(x: Float, y: Float, exact: Boolean, reach: Float = 14 * d): Placed? = PcGeometry.hit(placed, x, y, exact, reach)

    fun setPressed(keys: Set<Placed>) { if (keys != pressed) { pressed = keys; invalidate() } }

    /** A theme change: the keys are drawn again with the new tokens. */
    fun retheme(tokens: Theme.Tokens) { t = tokens; invalidate() }

    /** The keyboard's height in pixels for the current layout and setting. */
    fun wantedHeight() = PcGeometry.heightForRow(layout, d, rowDp())

    private fun relayout() {
        placed = if (width > 0) PcGeometry.rectsForRow(layout, width, d, rowDp()) else emptyList()
        pressed = emptySet()
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthSpec), wantedHeight())
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); relayout() }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        StickyMods.listeners += repaint
        Compositor.keymapListeners += keymap
        keymap()
    }

    override fun onDetachedFromWindow() {
        StickyMods.listeners -= repaint
        Compositor.keymapListeners -= keymap
        super.onDetachedFromWindow()
    }

    private fun lerp(a: Int, b: Int, f: Float) = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * f).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * f).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * f).toInt(),
    )

    private fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    private fun shiftOn() = StickyMods.state(PcLayouts.SHIFT) != 0 || StickyMods.state(PcLayouts.RSHIFT) != 0 ||
        StickyMods.down(PcLayouts.SHIFT) || StickyMods.down(PcLayouts.RSHIFT)

    private fun level3On(): Boolean {
        val c = KeyLabels.level3Code
        return c != 0 && (StickyMods.state(c) != 0 || StickyMods.down(c))
    }

    /** What the key reads now: the Fn layer's key when Fn is on and it has one, else its own. */
    private fun labelOf(k: PcKey, fnOn: Boolean): String {
        if (pickMode) {
            pickLabels?.let { table -> return table(k.code) ?: KeyLabels.label(k.code, false, false, false) }
            val f = if (fnOn) k.fn else null
            return if (f != null) KeyLabels.label(f.code, f.shift, false, false) else KeyLabels.label(k.code, false, false, false)
        }
        val caps = Compositor.capsLock
        val f = if (fnOn) k.fn else null
        if (f != null) return KeyLabels.label(f.code, f.shift, caps, false)
        return KeyLabels.label(k.code, shiftOn(), caps, level3On())
    }

    override fun onDraw(c: Canvas) {
        if (!alphaMode) c.drawColor(t.kbd)
        val fn = fnNow()
        val fnOn = fn != 0
        val keyAlpha = if (alphaMode) (if (t.dark) 0xCC else 0xD9) else 0xFF
        val modBg = t.kbdmod
        val modFg = t.kbdmodtext
        val fnBg = if (t.dark) 0xFF3A2A20.toInt() else 0xFFFBE7D8.toInt()
        val fnFg = if (t.dark) 0xFFFFD8C2.toInt() else 0xFF7A3508.toInt()
        val radius = KEY_RADIUS_DP * d
        // the phone's top two rows (Esc ... PgDn) are all special keys
        val phoneTop = if (layout.id == PcLayouts.PHONE.id) placed.firstOrNull { it.key.code == 2 }?.y ?: 0f else 0f
        val baseSp = (if (layout.tablet) 15f else 14f) * resources.displayMetrics.scaledDensity
        for (p in placed) {
            val k = p.key
            val state = when {
                pickMode -> if (k.role == Role.FN) fn else 0
                k.role == Role.FN -> fn
                k.role == Role.MODIFIER && !(fnOn && k.fn != null) -> if (StickyMods.state(k.code) != 0) StickyMods.state(k.code) else if (StickyMods.down(k.code)) 3 else 0
                else -> 0
            }
            val caps = !pickMode && k.role == Role.KEY && k.code == PcLayouts.CAPS && Compositor.capsLock
            val locked = state == 2 || caps
            val latched = state == 1
            val isPressed = p in pressed || state == 3
            val swapped = fnOn && k.fn != null
            val special = k.role == Role.MODIFIER || k.role == Role.FN || (k.role == Role.KEY && (k.code in SPECIAL || p.y < phoneTop))
            var bg = if (special) modBg else t.kbdkey
            var fg = if (special) modFg else t.kbdtext
            if (swapped) { bg = fnBg; fg = fnFg }
            if (isPressed) bg = t.sel
            var a = keyAlpha
            val isPicked = pickMode && k.role != Role.SPACER && pickedCode(k) in picked && k.role != Role.FN
            if (isPicked) { bg = t.kbdaccent; fg = t.onkbdaccent; a = 0xFF }
            // a key that picks nothing is dimmed, its label too (the name card's untypeable keys at about 35 %)
            if (dimmed(k)) { a = 0x55; fg = withAlpha(fg, 0x59) }
            if (locked) { bg = t.kbdaccent; fg = t.onkbdaccent; a = 0xFF }
            if (latched) fg = t.text
            fill.color = withAlpha(bg, a)
            rect.set(p.x, p.y, p.x + p.w, p.y + p.h)
            c.drawRoundRect(rect, radius, radius, fill)
            if (latched) {
                stroke.color = t.kbdaccent; stroke.strokeWidth = 2 * d
                rect.inset(d, d)
                c.drawRoundRect(rect, radius, radius, stroke)
            } else if (alphaMode) {
                // a hairline so the keys read on a white and on a black window
                stroke.color = withAlpha(t.kbdtext, 0x55); stroke.strokeWidth = d
                rect.inset(d / 2, d / 2)
                c.drawRoundRect(rect, radius, radius, stroke)
            }
            // the tablet layout's space bar is blank
            val label = if (layout.tablet && k.code == PcLayouts.SPACE && !(fnOn && k.fn != null)) "" else labelOf(k, fnOn)
            if (label.isEmpty()) continue
            // arrows are drawn, so the four are one size and centred (the font's arrows differ)
            val dir = ARROWS.indexOf(label)
            if (dir >= 0) { drawArrow(c, p, dir, fg); continue }
            text.color = fg
            var size = if (label.codePointCount(0, label.length) > 3) baseSp - 3 * resources.displayMetrics.scaledDensity else baseSp
            text.textSize = size
            val glyph = if (state == 2) (12 * d).toInt() else 0
            val room = p.w - 6 * d - glyph
            while (size > 8 * d && text.measureText(label) > room) { size -= d; text.textSize = size }
            val tw = text.measureText(label)
            val cx = p.x + p.w / 2 + glyph / 2f
            c.drawText(label, cx, p.y + p.h / 2 - (text.ascent() + text.descent()) / 2, text)
            if (glyph > 0) {
                val g = LockGlyph(glyph, t.onkbdaccent)
                val gx = (cx - tw / 2 - glyph - 2 * d).toInt()
                val gy = (p.y + p.h / 2 - glyph / 2).toInt()
                c.save(); c.translate(gx.toFloat(), gy.toFloat()); g.draw(c); c.restore()
            }
        }
    }

    /** An arrow key's glyph: a shaft and a head, 14 dp long, pointing [dir] (0 left, 1 up, 2 right, 3 down). */
    private fun drawArrow(c: Canvas, p: Placed, dir: Int, color: Int) {
        val cx = p.x + p.w / 2
        val cy = p.y + p.h / 2
        val half = 7 * d
        val head = 4.5f * d
        arrow.reset()
        arrow.moveTo(-half, 0f); arrow.lineTo(half, 0f)
        arrow.moveTo(half - head, -head); arrow.lineTo(half, 0f); arrow.lineTo(half - head, head)
        stroke.color = color; stroke.strokeWidth = 1.75f * d
        stroke.strokeCap = Paint.Cap.ROUND; stroke.strokeJoin = Paint.Join.ROUND
        c.save()
        c.translate(cx, cy)
        // the path points right
        c.rotate(when (dir) { 0 -> 180f; 1 -> -90f; 3 -> 90f; else -> 0f })
        c.drawPath(arrow, stroke)
        c.restore()
        stroke.strokeCap = Paint.Cap.BUTT; stroke.strokeJoin = Paint.Join.MITER
    }

    companion object {
        /** The keys' corner radius (7 px); the strip's buttons and the key preview use it too. */
        const val KEY_RADIUS_DP = 7f
        /** Keys drawn in the modifier style though they are not modifiers. */
        private val SPECIAL = setOf(
            PcLayouts.ESC, PcLayouts.BACKSPACE, PcLayouts.TAB, PcLayouts.CAPS, PcLayouts.ENTER, PcLayouts.PRTSC, PcLayouts.INS,
            PcLayouts.DEL, PcLayouts.HOME, PcLayouts.END, PcLayouts.PGUP, PcLayouts.PGDN,
            PcLayouts.UP, PcLayouts.DOWN, PcLayouts.LEFT, PcLayouts.RIGHT,
        ) + (59..68) + listOf(87, 88)
        private val ARROWS = listOf("←", "↑", "→", "↓")

        /**
         * What a screen reader says for key [code] of a keyboard that types [label] (the name card's table): a letter
         * upper case, a digit as it is, "Hyphen", a modifier its name and "on" or "off" by [on] (the card's own Shift), the rest its
         * name. Null when the key types nothing ([label] null): it is left out of the tree.
         */
        fun pickSpoken(code: Int, label: String?, modifier: Boolean, on: Boolean): String? = when {
            label == null -> null
            modifier -> "${KeyLabels.spoken(code)}, ${if (on) "on" else "off"}"
            label == "-" -> "Hyphen"
            label.length == 1 && label[0].isLetter() -> label.uppercase()
            label.length == 1 && label[0].isDigit() -> label
            else -> KeyLabels.spoken(code)
        }
    }

    // --- TalkBack: one virtual node per key ------------------------------------------------

    /** What a screen reader says for [p]: its name, then "on for the next key", "locked" or "on" while it is. */
    fun spokenFor(p: Placed): String {
        val k = p.key
        // the name card's keyboard reads its own table, Shift by the card's flag (never the Linux key state)
        pickLabels?.let { table -> return pickSpoken(k.code, table(k.code), k.role == Role.MODIFIER, k.code in picked) ?: "" }
        if (k.role == Role.FN) {
            return when (fnState()) { 1 -> "Function, on for the next key"; 2 -> "Function, locked"; 3 -> "Function, held"; else -> "Function" }
        }
        val fnOn = fnState() != 0 && k.fn != null
        val raw = if (fnOn) k.fn!!.let { f -> if (f.shift) KeyLabels.label(f.code, true, Compositor.capsLock, false) else KeyLabels.spoken(f.code) } else KeyLabels.spoken(k.code)
        val name = if (raw.length == 1 && raw[0].isLetter()) raw.uppercase() else raw
        if (k.role == Role.MODIFIER && !fnOn) {
            return when (StickyMods.state(k.code)) {
                1 -> "$name, on for the next key"
                2 -> "$name, locked"
                else -> if (StickyMods.down(k.code)) "$name, held" else name
            }
        }
        if (k.role == Role.KEY && k.code == PcLayouts.CAPS && !fnOn) return if (Compositor.capsLock) "$name, on" else name
        return name
    }

    /** A key the screen reader reaches: not a gap, and on the name card's keyboard one that types something. */
    private fun inTree(p: Placed) = p.key.role != Role.SPACER && pickLabels?.let { it(p.key.code) != null } != false

    private val provider = object : AccessibilityNodeProvider() {
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
            val host = this@PcKeyboardView
            if (virtualViewId == HOST_VIEW_ID) {
                val info = AccessibilityNodeInfo.obtain(host)
                host.onInitializeAccessibilityNodeInfo(info)
                info.contentDescription = if (pickLabels != null) "Layout name keyboard" else "PC keyboard"
                for ((i, p) in placed.withIndex()) if (inTree(p)) info.addChild(host, i)
                return info
            }
            val p = placed.getOrNull(virtualViewId)?.takeIf { inTree(it) } ?: return null
            val info = AccessibilityNodeInfo.obtain()
            info.setSource(host, virtualViewId)
            info.setParent(host)
            info.packageName = context.packageName
            info.className = "android.widget.Button"
            info.contentDescription = spokenFor(p)
            info.isClickable = true
            info.isEnabled = true
            info.isFocusable = true
            info.isVisibleToUser = true
            info.isAccessibilityFocused = virtualViewId == a11yFocus
            val r = Rect(p.x.toInt(), p.y.toInt(), (p.x + p.w).toInt(), (p.y + p.h).toInt())
            info.setBoundsInParent(r)
            val loc = IntArray(2); host.getLocationOnScreen(loc)
            r.offset(loc[0], loc[1])
            info.setBoundsInScreen(r)
            info.addAction(if (virtualViewId == a11yFocus) AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS else AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            info.addAction(AccessibilityNodeInfo.ACTION_CLICK)
            return info
        }

        override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            val p = placed.getOrNull(virtualViewId)?.takeIf { inTree(it) } ?: return false
            when (action) {
                AccessibilityNodeInfo.ACTION_CLICK -> { onTapKey(p); sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED); return true }
                AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                    if (a11yFocus == virtualViewId) return false
                    a11yFocus = virtualViewId
                    sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                    return true
                }
                AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                    if (a11yFocus != virtualViewId) return false
                    a11yFocus = -1
                    sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                    return true
                }
            }
            return false
        }
    }

    /** A modifier's state changed by a click: the screen reader hears the key's new description. */
    fun announceChanged() { if (a11yFocus >= 0) sendEvent(a11yFocus, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) }

    /** The layout changed: the screen reader's focus on a key that no longer exists is cleared. */
    fun resetA11yFocus() {
        val old = a11yFocus
        if (old < 0) return
        sendEvent(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
        a11yFocus = -1
    }

    private fun sendEvent(id: Int, type: Int) {
        if (!(context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)?.isEnabled ?: false)) return
        val e = AccessibilityEvent.obtain(type)
        e.setSource(this, id)
        e.className = "android.widget.Button"
        e.packageName = context.packageName
        placed.getOrNull(id)?.let { e.contentDescription = spokenFor(it) }
        parent?.requestSendAccessibilityEvent(this, e)
    }

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = provider

    /** Touch exploration: the key under a hovering finger takes the screen reader's focus. */
    override fun dispatchHoverEvent(e: MotionEvent): Boolean {
        val am = context.getSystemService(android.view.accessibility.AccessibilityManager::class.java)
        if (am?.isEnabled == true && am.isTouchExplorationEnabled) {
            when (e.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    val i = placed.indexOfFirst { inTree(it) && e.x >= it.x && e.x < it.x + it.w && e.y >= it.y && e.y < it.y + it.h }
                    if (i >= 0 && i != a11yFocus) {
                        val old = a11yFocus
                        a11yFocus = i
                        if (old >= 0) sendEvent(old, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
                        sendEvent(i, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                        sendEvent(i, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
                    }
                    return true
                }
                MotionEvent.ACTION_HOVER_EXIT -> return true
            }
        }
        return super.dispatchHoverEvent(e)
    }
}

/**
 * The resize handle on the PC keyboard's top edge: a small rounded bar, centred, in the theme's dim key-label colour. It
 * only draws and speaks; [KeyboardFrame] routes its touches ([KeyboardFrame.Grip]) and [PcKeyboard] does the resizing. For
 * TalkBack it is "Resize keyboard" with Make taller and Make shorter actions ([onStep]). Main thread only.
 */
class PcResizeGrip(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var t = Theme.tokens(ctx)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bar = RectF()
    /** TalkBack's Taller ([up] true) or Shorter: true when the height changed. */
    var onStep: (up: Boolean) -> Boolean = { false }

    init {
        isClickable = false
        isFocusable = false
        contentDescription = "Resize keyboard"
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun retheme(tokens: Theme.Tokens) { t = tokens; invalidate() }

    /** The touch target: [TARGET_W_DP] wide, at least [TARGET_H_DP] tall ([minH] px: the strip's height when it is taller). */
    fun widthPx() = (TARGET_W_DP * d).toInt()
    fun heightPx(minH: Int) = maxOf((TARGET_H_DP * d).toInt(), minH)

    override fun onDraw(c: Canvas) {
        val w = BAR_W_DP * d; val h = BAR_H_DP * d
        val l = (width - w) / 2
        val top = BAR_TOP_DP * d
        bar.set(l, top, l + w, top + h)
        paint.color = t.kbdmodtext
        c.drawRoundRect(bar, h / 2, h / 2, paint)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.SeekBar"
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(R_TALLER, "Make taller"))
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(R_SHORTER, "Make shorter"))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean = when (action) {
        R_TALLER -> onStep(true)
        R_SHORTER -> onStep(false)
        else -> super.performAccessibilityAction(action, arguments)
    }

    companion object {
        const val TARGET_W_DP = 96f
        const val TARGET_H_DP = 48f
        private const val BAR_W_DP = 36f
        private const val BAR_H_DP = 4f
        /** The bar sits in the strip's padding above its pills (5 or 6 dp). */
        private const val BAR_TOP_DP = 1f
        private val R_TALLER = app.kestrel.linux.R.id.kbd_action_taller
        private val R_SHORTER = app.kestrel.linux.R.id.kbd_action_shorter
    }
}
