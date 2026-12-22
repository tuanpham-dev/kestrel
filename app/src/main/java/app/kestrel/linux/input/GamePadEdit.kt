package app.kestrel.linux.input

import app.kestrel.linux.pad.PadCode
import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme

/**
 * The assign sheet and the "reset all" question of the Game layout's Edit mode: in-frame cards
 * over a dim layer, not dialogs, so the window keeps its focus and nothing is released. Every change is reported at once through
 * [onChange] (the controller saves it); the sheet's pick keyboard sends nothing to Linux. Main thread only.
 */
class GamePadEdit(
    private val activity: Activity,
    private val frame: FrameLayout,
    /** The keyboard layout the pick keyboard shows (never the phone landscape one). */
    private val pickLayout: () -> PcLayout,
    private val onChange: (String, Assign) -> Unit,
    /** "Remove" was chosen: the controller takes the control (or its whole group) out; the sheet closes. */
    private val onRemove: (String) -> Unit,
    /** Whether the control came from the Gamepad defaults, so its sheet offers "Reset to default". */
    private val canReset: (String) -> Boolean,
    /** "Reset to default": the controller resets the control (action, shape, place) and gives its assignment now, or null. */
    private val onReset: (String) -> Assign?,
    /** A single button's shape was picked. */
    private val onShape: (String, Shape) -> Unit,
    /** The sheet or the question went away. */
    private val onClosed: () -> Unit,
) {
    private val d = activity.resources.displayMetrics.density
    private val card = FrameCard(activity, frame)
    private var kind = 0
    private var picked = ArrayList<Int>()
    private var cur = Assign()
    private var shape = Shape.RECT
    private var ctl: Control? = null
    private var pick: PcKeyboardView? = null
    /** The open sheet's footer is in two rows (its buttons do not fit one on a narrow card). */
    private var footStacked = false
    private lateinit var body: LinearLayout
    private lateinit var kit: Kit

    /** A sheet or the question is up (it covers the whole frame). */
    val isOpen: Boolean get() = card.isOpen

    /** The id of the control the sheet is for (null: none, or the question). */
    var openId: String? = null
        private set

    private fun dp(v: Int) = (v * d).toInt()

    private fun layer(): FrameLayout {
        close(notify = false)
        return card.layer()
    }

    fun pickView(): PcKeyboardView? = pick

    /** The "reset all" question's Reset, while the question is up. */
    private var resetYes: (() -> Unit)? = null
    /** The tokens a card opened by [retheme] takes (the activity's resources may not have the new uiMode yet). */
    private var themed: Theme.Tokens? = null

    /**
     * The theme changed to [t]: the sheet or the question that is up is opened again in it, in the same state (what the sheet shows
     * is what was applied: the kind of action, the keys picked and the shape stay).
     */
    fun retheme(t: Theme.Tokens) {
        if (!card.isOpen || !::kit.isInitialized || kit.t == t) return
        themed = t
        try {
            val c = ctl
            val yes = resetYes
            if (c != null) {
                val k = kind; val p = ArrayList(picked); val sh = shape
                open(c, cur)
                kind = k; picked = p; shape = sh
                render()
            } else if (yes != null) confirmReset(yes)
        } finally { themed = null }
    }

    /** Closes whatever is up. */
    fun close(notify: Boolean = true) {
        if (!card.isOpen) return
        card.remove()
        pick = null; openId = null; ctl = null; resetYes = null
        if (notify) onClosed()
    }

    /** The card: a scrolling column (returned), and with [pinned] a footer under it that never scrolls away. */
    private fun cardIn(s: FrameLayout, widthDp: Int, pinned: Boolean = false, footerDp: Int = FrameCard.FOOTER_DP, stacked: Boolean = false): LinearLayout =
        card.cardIn(kit, s, widthDp, pinned, outside = { close() }, footerDp = footerDp, stacked = stacked)

    private fun label(s: String): TextView = kit.note(s)

    /** The "Reset every control to its default?" question; [yes] runs on Reset. */
    fun confirmReset(yes: () -> Unit) {
        kit = Kit(activity, themed ?: Theme.tokens(activity))
        val s = layer()
        resetYes = yes
        val col = cardIn(s, 460)
        col.contentDescription = "Reset all controls"
        col.addView(kit.sectionTitle("Reset every control to its default?"))
        val row = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        row.addView(kit.outlineButton("Cancel") { close() }, LinearLayout.LayoutParams(-2, dp(48)).apply { rightMargin = dp(8) })
        row.addView(kit.primaryButton("Reset") { close(); yes() }, LinearLayout.LayoutParams(-2, dp(48)))
        col.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
    }

    /** Opens the sheet of [c], which is now set to [current]. */
    fun open(c: Control, current: Assign) {
        kit = Kit(activity, themed ?: Theme.tokens(activity))
        val tablet = PcLayouts.isTablet(activity)
        val s = layer()
        ctl = c; openId = c.id
        cur = current
        shape = c.shape
        loadFrom(current)
        // the footer in one row where its buttons fit at their natural widths, else in two (Remove above Reset to default and Done)
        val widthDp = if (tablet) 760 else 600
        val room = minOf(frame.width - dp(24), dp(widthDp)) - dp(40)
        fun natural(v: TextView) = v.apply { measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED) }.measuredWidth
        val need = natural(kit.outlineButton(removeTextOf(c)) {}) + dp(16) + natural(kit.primaryButton("Done") {}) +
            (if (canReset(c.id)) natural(kit.outlineButton("Reset to default") {}) + dp(8) else 0)
        footStacked = need > room
        val col = if (footStacked) cardIn(s, widthDp, pinned = true, footerDp = 18 + 48 + 8 + 48 + 14, stacked = true)
            else cardIn(s, widthDp, pinned = true)
        col.contentDescription = "Assign ${c.name}"
        col.addView(kit.sectionTitle(if (c.kind == Kind.BUTTON) "${c.name} sends" else c.name))
        if (c.kind == Kind.BUTTON) {
            val v = PcKeyboardView(activity).apply {
                pickMode = true
                heightSetting = "s"
                layout = pickLayout()
                onPick = { code -> picks(code) }
                retheme(kit.t)
            }
            pick = v
        }
        body = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        col.addView(body, LinearLayout.LayoutParams(-1, -2))
        render()
    }

    private fun loadFrom(a: Assign) {
        picked = ArrayList()
        when (val act = a.action) {
            is Action.Key -> { kind = 0; picked.add(act.code) }
            is Action.Combo -> { kind = 1; picked.addAll(act.codes) }
            is Action.Mouse -> kind = 2
            is Action.Pad -> kind = 3
            null -> kind = 0
        }
    }

    private fun apply(a: Assign) {
        val id = openId ?: return
        cur = a
        onChange(id, a)
    }

    private fun picks(code: Int) {
        if (kind == 0) { picked = arrayListOf(code) }
        else if (code in picked) picked.remove(code)
        else if (picked.size < 4) picked.add(code)
        else return
        GamePadStore.complete(GamePadStore.Pick.KEYS, picked)?.let { apply(cur.copy(action = it)) }
        render()
    }

    private fun later(f: () -> Unit) { frame.post { if (isOpen && openId != null) f() } }

    private fun render() {
        val c = ctl ?: return
        body.removeAllViews()
        fun add(v: View, top: Int = 12) = body.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })
        when (c.kind) {
            Kind.BUTTON -> {
                add(kit.segmented(listOf("Key", "Combination", "Mouse button", "Controller"), kind) { i -> kind = i; later { render() } })
                if (kind == 3) {
                    add(label("Controller button:"), 14)
                    val sel = (cur.action as? Action.Pad)?.code
                    for (line in PAD_ROWS) add(kit.segmented(line.map { PadCode.NAMES.getValue(it) }, line.indexOf(sel)) { i ->
                        apply(cur.copy(action = Action.Pad(line[i]))); later { render() }
                    }.also { seg -> for (i in line.indices) seg.getChildAt(i).contentDescription = PadCode.spoken(line[i]) }, 6)
                } else if (kind == 2) {
                    val sel = (cur.action as? Action.Mouse)?.let { it.button - 272 } ?: -1
                    add(label("Mouse button:"), 14)
                    add(kit.segmented(listOf("Left", "Right", "Middle"), sel) { i ->
                        GamePadStore.complete(GamePadStore.Pick.MOUSE, listOf(272 + i))?.let { apply(cur.copy(action = it)) }
                        later { render() }
                    }, 6)
                } else {
                    add(label(if (kind == 0) "Tap a key below" else "Tap up to four keys, in order"), 14)
                    val chips = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    val scroll = android.widget.HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(chips) }
                    if (picked.isEmpty()) chips.addView(label("nothing chosen"))
                    for ((i, code) in picked.withIndex()) {
                        if (i > 0) chips.addView(TextView(activity).apply { text = "+"; setTextColor(kit.t.text2); gravity = Gravity.CENTER; setPadding(dp(6), 0, dp(6), 0) })
                        chips.addView(kit.chip(GamePadView.keyName(code), true) { picks(code) })
                    }
                    add(scroll, 6)
                    pick?.let { p ->
                        p.picked = picked
                        (p.parent as? android.view.ViewGroup)?.removeView(p)
                        add(p, 10)
                    }
                }
                val hold = column("Hold behaviour", kit.segmented(listOf("Held", "Toggle", "Repeat"), cur.hold.ordinal) { i ->
                    apply(cur.copy(hold = Hold.values()[i])); later { render() }
                })
                // a single button's shape; group members have their group's
                val shapes = if (c.group == null) column("Shape", shapeRow()) else null
                if (shapes != null && PcLayouts.isTablet(activity)) {
                    // the tablet's sheet: hold and shape side by side
                    val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
                    line.addView(hold, LinearLayout.LayoutParams(0, -2, 0.45f))
                    line.addView(shapes, LinearLayout.LayoutParams(0, -2, 0.55f).apply { marginStart = dp(16) })
                    add(line, 14)
                } else {
                    add(hold, 14)
                    if (shapes != null) add(shapes, 14)
                }
            }
            Kind.STICK -> {
                val sel = when (cur.stickPad) { StickPad.LEFT -> 2; StickPad.RIGHT -> 3; StickPad.NONE -> if (cur.stickArrows) 1 else 0 }
                add(label("Keys, or a stick of a game controller:"), 4)
                add(kit.segmented(listOf("W A S D", "Arrow keys", "Left stick", "Right stick"), sel) { i ->
                    apply(cur.copy(stickArrows = i == 1, stickPad = when (i) { 2 -> StickPad.LEFT; 3 -> StickPad.RIGHT; else -> StickPad.NONE }))
                    later { render() }
                }, 6)
            }
            Kind.LOOK -> {
                add(label("Speed of the mouse movement:"), 4)
                val speeds = listOf(0.5f, 1f, 2f)
                add(kit.segmented(listOf("Slow", "Normal", "Fast"), speeds.indexOf(cur.lookSpeed)) { i ->
                    apply(cur.copy(lookSpeed = speeds[i])); later { render() }
                }, 6)
            }
        }
        // the pinned footer: Remove on the left (a group member removes its whole group, and says so), Reset to default and Done on the right
        val removeText = removeTextOf(c)
        val foot = card.footer ?: return
        foot.removeAllViews()
        // stacked (a narrow card): Remove on its own line, then Reset to default and Done at the end of the next one
        val row = if (!footStacked) foot else LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        val first = if (!footStacked) row else LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        if (footStacked) {
            foot.addView(first, LinearLayout.LayoutParams(-1, dp(48)))
            foot.addView(row, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) })
        }
        first.addView(kit.outlineButton(removeText) {
            val id = openId ?: return@outlineButton
            close(notify = false); onRemove(id); onClosed()
        }.also {
            it.setTextColor(kit.t.danger)
            it.contentDescription = if (c.group == null) "Remove ${c.name}" else removeText
        }, LinearLayout.LayoutParams(-2, dp(48)))
        if (!footStacked) row.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
        if (canReset(c.id)) row.addView(kit.outlineButton("Reset to default") {
            val id = openId ?: return@outlineButton
            val now = onReset(id) ?: return@outlineButton
            cur = now; loadFrom(now)
            PadRepo.current.items.firstOrNull { it.id == id }?.let { shape = it.shape }
            later { render() }
        }, LinearLayout.LayoutParams(-2, dp(48)).apply { rightMargin = dp(8) })
        row.addView(kit.primaryButton("Done") { close() }, LinearLayout.LayoutParams(-2, dp(48)))
    }

    /** The sheet's Remove: a group member removes its whole group, and says so. */
    private fun removeTextOf(c: Control) = when (PadRepo.current.groups.firstOrNull { it.id == c.group }?.type) {
        null -> "Remove"
        GroupType.DPAD -> "Remove D-pad"
        GroupType.DIAMOND -> "Remove buttons"
        GroupType.ROW -> "Remove keys"
    }

    /** A label over a control, as the sheet's rows. */
    private fun column(title: String, v: View) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(label("$title:"))
        addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
    }

    private val PAD_ROWS = listOf(
        listOf(PadCode.A, PadCode.B, PadCode.X, PadCode.Y, PadCode.UP, PadCode.DOWN, PadCode.LEFT, PadCode.RIGHT),
        listOf(PadCode.L1, PadCode.R1, PadCode.L2, PadCode.R2, PadCode.L3, PadCode.R3),
        listOf(PadCode.SELECT, PadCode.START, PadCode.MODE),
    )

    /** The Shape choice: five drawn shapes in a segmented row, each named for TalkBack. */
    private fun shapeRow(): LinearLayout {
        val all = Shape.values().toList()
        val names = listOf("Circle", "Rectangle", "Pill", "Left shoulder", "Right shoulder")
        val seg = kit.segmented(all.map { "" }, all.indexOf(shape)) { i ->
            val id = openId ?: return@segmented
            shape = all[i]
            onShape(id, all[i])
            later { render() }
        }
        for (i in 0 until seg.childCount) {
            val v = seg.getChildAt(i)
            val on = all[i] == shape
            v.contentDescription = names[i]
            v.foreground = LineIcon.shape(all[i], if (on) kit.t.onaccent else kit.t.text2, dp(30), dp(18))
            v.foregroundGravity = Gravity.CENTER
            v.setPadding(dp(2), 0, dp(2), 0)
        }
        return seg
    }

}
