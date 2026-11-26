package app.kestrel.linux.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.desktop.QuickPanel
import app.kestrel.linux.ui.PathIcon
import app.kestrel.linux.ui.Theme

/**
 * The strip above the PC keyboard's keys: Paste, Layout, See-through, Edit
 * (Game layout only), Android's keyboard, Bubble and Hide, as buttons of at least 44 dp with the keys' corner radius
 * ([PcKeyboardView.KEY_RADIUS_DP]). Paste, Layout and
 * See-through sit on the left, the rest on the right. It only draws and reports taps through [Actions];
 * [PcKeyboard] decides what they do. The labels follow the strip's own measured width: full words, then
 * short ones, then icons; if even those do not fit, left-hand pills drop away (Paste, See-through, Layout,
 * Edit in that order) and the right-hand group (Android, Bubble, Hide) stays. Main thread only.
 *
 * In the Game layout the layout's name pill sits after Layout; it is never dropped and
 * shows the layers icon at the icon level. In Edit mode the strip shows only the name, Add, Undo, Reset all and Done (at the right
 * end); when they do not fit the name is cut down to 64 dp, then becomes the icon, then Reset all is hidden ([resetHidden]).
 */
class PcStrip(ctx: Context, private val phone: Boolean) : LinearLayout(ctx) {
    interface Actions {
        fun paste()
        fun layout()
        fun see()
        fun edit()
        fun resetAll()
        fun android()
        fun bubble()
        fun hide()
        /** The name pill: the layout list. */
        fun layouts()
        /** Edit mode's Add: the picker. */
        fun add()
        /** Edit mode's Undo. */
        fun undo()
    }

    /** A pill: text, or (when [icon] is set and there is no text) a line icon in the middle; the name pill has a chevron after its text. */
    private inner class Pill(val short: String?, val iconPath: String?) : TextView(this@PcStrip.context) {
        var icon: PathIcon? = null
        var chevron: PathIcon? = null
        override fun onDraw(c: Canvas) {
            super.onDraw(c)
            if (text.isNotEmpty()) {
                val ch = chevron ?: return
                val s = (12 * d).toInt()
                val r = width - paddingRight + (2 * d).toInt()
                ch.setBounds(r, (height - s) / 2, r + s, (height + s) / 2)
                ch.draw(c)
                return
            }
            val i = icon ?: return
            val s = (22 * d).toInt()
            i.setBounds((width - s) / 2, (height - s) / 2, (width + s) / 2, (height + s) / 2)
            i.draw(c)
        }
    }

    var actions: Actions? = null
    /** A touch reached the strip (the Game layout restarts its fold-back timer). */
    var onTouched: () -> Unit = {}

    override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean {
        onTouched()
        return super.dispatchTouchEvent(e)
    }

    private val d = resources.displayMetrics.density
    private var t = Theme.tokens(ctx)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    private val paste = pill("Paste", "Paste", CLIP) { actions?.paste() }
    private val layoutBtn = pill("Layout: Full", "Full", null) { actions?.layout() }
    private val nameBtn = pill("Gamepad", null, LAYERS) { actions?.layouts() }.apply { ellipsize = TextUtils.TruncateAt.END }
    private val seeBtn = pill("See-through", "See", EYE) { actions?.see() }
    private val editBtn = pill("Edit", "Edit", null) { actions?.edit() }
    private val addBtn = pill("Add", "Add", null) { actions?.add() }
    private val undoBtn = pill("Undo", "Undo", null) { if (canUndo) actions?.undo() }
    private val resetBtn = pill("Reset all", "Reset", null) { actions?.resetAll() }
    private val androidBtn = pill("Android's keyboard", "Android", QuickPanel.KEYBOARD_ICON) { actions?.android() }
    private val bubbleBtn = pill("Bubble", "Bubble", CIRCLE) { actions?.bubble() }
    private val hideBtn = pill("Hide", "Hide", CHEVRON) { actions?.hide() }
    private val spacer = View(ctx)
    private val buttons = listOf(paste, layoutBtn, nameBtn, seeBtn, editBtn, addBtn, undoBtn, resetBtn, androidBtn, bubbleBtn, hideBtn)
    private val names = listOf("paste", "layout", "name", "see", "edit", "add", "undo", "reset", "android", "bubble", "hide")
    /** The pills on the left and right in play, and in the Game layout's Edit mode. */
    private val playLeft = listOf(paste, layoutBtn, nameBtn, seeBtn, editBtn)
    private val playRight = listOf(androidBtn, bubbleBtn, hideBtn)
    private val editLeft = listOf(nameBtn, addBtn, undoBtn, resetBtn)
    private val editRight = listOf(editBtn)
    private var left = playLeft
    private var right = playRight

    private var seeOn = false
    private var game = false
    private var editing = false
    private var canPaste = true
    private var alphaMode = false
    private var layoutName = "Gamepad"
    private var canUndo = false
    /** 0 full words, 1 short words, 2 icons; and how many left pills were dropped for width. */
    private var level = 0
    private var dropped = 0
    /** The name pill shows the layers icon instead of the name; its widest size while it shows the name (px). */
    private var nameIcon = false
    private var nameMax = 0
    /** Edit mode: Reset all did not fit and is hidden (the layout list offers it then). */
    var resetHidden = false
        private set
    private var lastWidth = -1
    private var dirty = true

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        val side = ((if (phone) 6 else 10) * d).toInt()
        setPadding(side, (padY * d).toInt(), side, (padY * d).toInt())
        clipChildren = false
        arrange()
        update(see = false, game = false, editing = false, canPaste = true, alphaMode = false)
    }

    /** Puts the pills of the mode in their order: the left ones, the spacer, the right ones (Edit mode's Done sits at the right end). */
    private fun arrange() {
        val l = if (game && editing) editLeft else playLeft
        val r = if (game && editing) editRight else playRight
        if (l == left && r == right && childCount > 0) return
        left = l; right = r
        removeAllViews()
        for (b in l) addView(b, LayoutParams(-2, (PILL_H_DP * d).toInt()))
        addView(spacer, LayoutParams(0, 1, 1f))
        for (b in r) addView(b, LayoutParams(-2, (PILL_H_DP * d).toInt()))
        // the pills of the other mode stay children (hidden), so describe() and hits() see one list
        for (b in buttons) if (b !in l && b !in r) addView(b, LayoutParams(-2, (PILL_H_DP * d).toInt()))
    }

    private fun pill(label: String, short: String?, iconPath: String?, onTap: () -> Unit) = Pill(short, iconPath).apply {
        text = label
        icon = iconPath?.let { PathIcon(it, t.text, (22 * d).toInt()) }
        isClickable = true
        isFocusable = false
        gravity = Gravity.CENTER
        includeFontPadding = false
        typeface = medium
        textSize = if (phone) 12f else 13f
        minWidth = (44 * d).toInt()
        maxLines = 1
        setOnClickListener { Haptics.tick(this, Haptics.Kind.KEY); onTap() }
    }

    /** Space above and below the pills, the same on both sides. */
    private val padY get() = if (phone) 5 else 6

    /** The strip's own height: the pills and the same padding above and below them. */
    fun heightPx(): Int = (padY * d).toInt() * 2 + (PILL_H_DP * d).toInt()

    private fun labelOf(b: Pill, lv: Int): String = when {
        b === layoutBtn -> if (lv == 0) (if (game) "Layout: Game" else "Layout: Full") else (if (game) "Game" else "Full")
        b === editBtn -> if (editing) "Done" else "Edit"
        b === nameBtn -> if (nameIcon) "" else layoutName
        lv == 0 -> b.text0()
        lv == 1 -> b.short ?: b.text0()
        else -> if (b.iconPath != null) "" else (b.short ?: b.text0())
    }

    private fun Pill.text0(): String = when {
        this === paste -> "Paste"
        this === seeBtn -> "See-through"
        this === androidBtn -> "Android's keyboard"
        this === bubbleBtn -> "Bubble"
        this === resetBtn -> "Reset all"
        this === addBtn -> "Add"
        this === undoBtn -> "Undo"
        else -> "Hide"
    }

    private fun padFor(lv: Int) = ((when (lv) { 0 -> if (phone) 8 else 14; 1 -> 8; else -> 4 }) * d).toInt()
    private fun gapFor(lv: Int) = ((if (lv == 0 && !phone) 8 else 4) * d).toInt()
    /** The name pill's room for its chevron, after the text. */
    private fun chevRoom() = (14 * d).toInt()

    private fun wantedWidth(b: Pill, lv: Int): Int {
        if (b === nameBtn) {
            if (nameIcon) return (44 * d).toInt()
            val p = b.paint
            p.textSize = b.textSize
            val natural = Math.ceil(p.measureText(layoutName).toDouble()).toInt() + 2 * padFor(lv) + chevRoom()
            return maxOf((44 * d).toInt(), minOf(natural, nameMax))
        }
        val label = labelOf(b, lv)
        val p = b.paint
        p.textSize = b.textSize
        return maxOf((44 * d).toInt(), Math.ceil(p.measureText(label).toDouble()).toInt() + 2 * padFor(lv))
    }

    private fun shownWidth(shown: List<Pill>, lv: Int): Int {
        var sum = 0
        for (b in shown) sum += wantedWidth(b, lv)
        return sum + gapFor(lv) * (shown.size - 1).coerceAtLeast(0)
    }

    /** Whether the pills that stay fit [avail] px at [lv] with [drop] left pills gone. */
    private fun fits(avail: Int, lv: Int, drop: Int): Boolean {
        val order = listOf(paste, seeBtn, layoutBtn, editBtn)
        val shown = buttons.filter { visibleBase(it) && (it !in order.take(drop)) }
        return shownWidth(shown, lv) <= avail
    }

    private fun visibleBase(b: Pill): Boolean = when {
        game && editing -> b in editLeft || b in editRight
        b === addBtn || b === undoBtn || b === resetBtn -> false
        b === editBtn || b === nameBtn -> game
        else -> true
    }

    private fun choose(w: Int) {
        val avail = w - paddingLeft - paddingRight
        var lv = 0
        var drop = 0
        val full = (120 * d).toInt()
        resetHidden = false
        if (game && editing) { val was = level; chooseEdit(avail); lv = level; level = was }
        else {
            // play: the name at full words and short words (cut at 120 dp), the layers icon at the icon level
            nameMax = full
            search@ for (l in 0..2) {
                nameIcon = l == 2
                if (fits(avail, l, 0)) { lv = l; drop = 0; break@search }
                lv = l
                if (l == 2) {
                    drop = 0
                    while (drop < 4 && !fits(avail, 2, drop)) drop++
                }
            }
        }
        // the name's room and Reset all can change with the width alone: applied every time
        level = lv; dropped = drop; applyLevel()
        dirty = false
        lastWidth = w
    }

    /** Edit mode's fit: name at up to 120 dp, then cut down to 64 dp, then the icon, then Reset all hidden; Add, Undo and Done stay. */
    private fun chooseEdit(avail: Int) {
        val full = (120 * d).toInt()
        val least = (64 * d).toInt()
        for (lv in listOf(0, 2)) {
            level = lv
            nameIcon = false; nameMax = full
            val rest = editFixed(listOf(addBtn, undoBtn, resetBtn, editBtn).map { wantedWidth(it, lv) }, gapFor(lv))
            if (rest + wantedWidth(nameBtn, lv) <= avail) return
            if (avail - rest >= least) { nameMax = avail - rest; return }
            nameIcon = true
            if (rest + (44 * d).toInt() <= avail) return
            val noReset = editFixed(listOf(addBtn, undoBtn, editBtn).map { wantedWidth(it, lv) }, gapFor(lv))
            resetHidden = true
            if (noReset + (44 * d).toInt() <= avail || lv == 2) return
            resetHidden = false
        }
    }

    private fun applyLevel() {
        val order = listOf(paste, seeBtn, layoutBtn, editBtn)
        for (b in buttons) {
            b.text = labelOf(b, level)
            val pad = padFor(level)
            b.setPadding(pad, 0, if (b === nameBtn && !nameIcon) pad + chevRoom() else pad, 0)
            val dropNow = !(game && editing) && b in order.take(dropped)
            b.visibility = if (!visibleBase(b) || dropNow || (b === resetBtn && resetHidden)) GONE else VISIBLE
            (b.layoutParams as LayoutParams).apply {
                leftMargin = 0; rightMargin = 0
            }
        }
        nameBtn.maxWidth = if (nameIcon) Int.MAX_VALUE else nameMax.coerceAtLeast((44 * d).toInt())
        val gap = gapFor(level)
        for (b in left) (b.layoutParams as LayoutParams).rightMargin = gap
        for ((i, b) in right.withIndex()) (b.layoutParams as LayoutParams).leftMargin = if (i > 0) gap else 0
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        if (w > 0 && (w != lastWidth || dirty)) choose(w)
        super.onMeasure(widthSpec, heightSpec)
    }

    /** True when ([x], [y]) in this strip's pixels is on a visible pill (a finger there is the pill's, not the keyboard's). */
    fun hits(x: Float, y: Float): Boolean = buttons.any { b ->
        b.visibility == VISIBLE && x >= b.left && x < b.right && y >= b.top && y < b.bottom
    }

    /**
     * Debug: one line per visible pill, `strip <name> x y w h on|off` in screen pixels (names: paste, layout, name, see, edit, add,
     * undo, reset, android, bubble, hide; Paste and Undo are off when they have nothing to do), then `strip-level N dropped M`.
     */
    fun describe(): List<String> {
        val loc = IntArray(2)
        val out = buttons.mapIndexedNotNull { i, b ->
            if (b.visibility != VISIBLE) return@mapIndexedNotNull null
            b.getLocationOnScreen(loc)
            val on = (b !== paste || canPaste) && (b !== undoBtn || canUndo)
            "strip ${names[i]} ${loc[0]} ${loc[1]} ${b.width} ${b.height} ${if (on) "on" else "off"}"
        }
        return out + "strip-level $level dropped $dropped width $width name-icon $nameIcon reset-hidden $resetHidden"
    }

    fun retheme(tokens: Theme.Tokens) {
        t = tokens
        for (b in buttons) (b as Pill).icon = b.iconPath?.let { PathIcon(it, t.text, (22 * d).toInt()) }
        paint()
    }

    /**
     * [see] See-through is on; [game] the Game layout is chosen (Edit shows, Layout reads Game, the name pill shows); [editing] Edit
     * mode (the Edit pill reads Done; in the Game layout only the name, Add, Undo, Reset all and Done show); [canPaste] there is text on
     * Android's clipboard (Paste is dimmed, not disabled: a tap with nothing to paste does nothing); [alphaMode] the keys are drawn
     * translucent, so the pills are too; [layoutName] the current Game layout's name; [canUndo] Edit mode has a step to undo (Undo is
     * dimmed otherwise, not disabled: the tap stays the strip's, so it never reaches Linux, and does nothing).
     */
    fun update(see: Boolean, game: Boolean, editing: Boolean, canPaste: Boolean, alphaMode: Boolean, layoutName: String = this.layoutName, canUndo: Boolean = false) {
        seeOn = see; this.game = game; this.editing = editing; this.canPaste = canPaste; this.alphaMode = alphaMode
        this.layoutName = layoutName; this.canUndo = canUndo
        arrange()
        layoutBtn.contentDescription = if (game) "Layout: Game" else "Layout: Full"
        seeBtn.contentDescription = if (see) "See-through, on" else "See-through, off"
        editBtn.contentDescription = if (editing) "Done" else "Edit controls"
        paste.contentDescription = if (canPaste) "Paste" else "Paste, nothing to paste"
        resetBtn.contentDescription = "Reset all controls to their defaults"
        nameBtn.contentDescription = "Game layout: $layoutName"
        addBtn.contentDescription = "Add a control"
        undoBtn.contentDescription = if (canUndo) "Undo" else "Undo, nothing to undo"
        androidBtn.contentDescription = "Android's keyboard"
        bubbleBtn.contentDescription = "Shrink to a bubble"
        hideBtn.contentDescription = "Hide keyboard"
        dirty = true
        applyLevel()
        requestLayout()
        paint()
    }

    private fun paint() {
        val dark = t.dark
        val modBg = t.kbdmod
        val a = if (alphaMode) (if (dark) 0xCC else 0xD9) else 0xFF
        for (b in buttons) {
            val active = b === seeBtn && seeOn || b === editBtn && editing
            val bg = if (active) t.kbdaccent else modBg
            val g = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = PcKeyboardView.KEY_RADIUS_DP * d
                setColor(Color.argb(if (active) 0xFF else a, Color.red(bg), Color.green(bg), Color.blue(bg)))
                if (alphaMode && !active) setStroke(d.toInt().coerceAtLeast(1), Color.argb(0x55, Color.red(t.kbdtext), Color.green(t.kbdtext), Color.blue(t.kbdtext)))
            }
            b.background = g
            val ink = if (active) t.onkbdaccent else t.text
            b.setTextColor(ink)
            (b as Pill).icon = b.iconPath?.let { PathIcon(it, ink, (22 * d).toInt()) }
            if (b === nameBtn) b.chevron = PathIcon(CHEV, ink, (12 * d).toInt(), 3.6f)
            b.alpha = if (b === paste && !canPaste || b === undoBtn && !canUndo) 0.45f else 1f
            b.invalidate()
        }
        // the Game layout's strip sits over the picture: it gets a translucent band
        background = if (game) GradientDrawable().apply { setColor(if (dark) 0x8C0A0D10.toInt() else 0x99DCE0E5.toInt()) } else null
    }

    companion object {
        /** Height of the strip's pills (their width stays at least 44 dp). */
        const val PILL_H_DP = 36
        private const val CLIP = "M9 3L15 3L15 6L9 6Z M7 5L5 5L5 21L19 21L19 5L17 5"
        private const val EYE = "M2 12C5 7 8 5 12 5C16 5 19 7 22 12C19 17 16 19 12 19C8 19 5 17 2 12Z M11 12L13 12"
        private const val CIRCLE = "M12 5A7 7 0 1 0 12 19A7 7 0 1 0 12 5Z"
        private const val CHEVRON = "M5 8L12 15L19 8 M5 19L19 19"
        /** The name pill's icon (layers) and the small chevron after its text. */
        private const val LAYERS = "M12 3.3L21.8 8.2L12 13.1L2.2 8.2Z M2.2 12.5L12 17.5L21.8 12.5 M2.2 16.9L12 21.8L21.8 16.9"
        private const val CHEV = "M5 9L12 16L19 9"

        /**
         * Edit mode's room for the pills beside the name (Add, Undo, Reset all when shown, Done), [widths] in px: each comes with one
         * [gap], as [applyLevel] lays them out (the left pills, the name among them, each have the gap after them; Done has none).
         */
        internal fun editFixed(widths: List<Int>, gap: Int): Int = widths.sum() + gap * widths.size
    }
}
