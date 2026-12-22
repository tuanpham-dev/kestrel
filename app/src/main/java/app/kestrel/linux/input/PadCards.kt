package app.kestrel.linux.input

import android.app.Activity
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.View.MeasureSpec
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme
import kotlin.math.min

/**
 * An in-frame card over a dim layer, shared by the assign sheet ([GamePadEdit]) and the customizer's cards ([PadCards]): not a dialog,
 * so the window keeps its focus and nothing is released. One layer at a time per owner. Main thread only.
 */
internal class FrameCard(private val activity: Activity, private val frame: FrameLayout) {
    private val d = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    /** The layer covering the frame while a card is up. */
    var scrim: FrameLayout? = null
        private set
    /** The card's pinned bottom row, when it has one: outside the scroll, so its buttons are always visible. */
    var footer: LinearLayout? = null
        private set

    val isOpen: Boolean get() = scrim != null

    /** A new layer over the whole frame (the caller closed any earlier one). */
    fun layer(): FrameLayout {
        val s = FrameLayout(activity)
        s.setBackgroundColor(0x80000000.toInt())
        s.isClickable = true
        frame.addView(s, FrameLayout.LayoutParams(-1, -1))
        scrim = s
        return s
    }

    /**
     * The layer goes: gone now, removed after the current dispatch (a close while Android dispatches the window's focus change to the
     * frame's children must not remove a child under that loop).
     */
    fun remove() {
        val s = scrim ?: return
        s.visibility = View.GONE
        frame.post { frame.removeView(s) }
        scrim = null; footer = null
    }

    private class Capped(ctx: android.content.Context, val cap: () -> Int) : ScrollView(ctx) {
        override fun onMeasure(w: Int, h: Int) {
            val max = minOf(MeasureSpec.getSize(h).takeIf { it > 0 } ?: Int.MAX_VALUE, cap())
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST))
        }
    }

    /**
     * The card on layer [s], [widthDp] wide (at most the frame less 12 dp a side): a scrolling column (returned) and with [pinned] a
     * footer under it that never scrolls away; the scroll fades at its edges. A tap on the layer outside the card runs [outside].
     */
    fun cardIn(
        kit: Kit, s: FrameLayout, widthDp: Int, pinned: Boolean, outside: () -> Unit, padX: Int = 20,
        footerDp: Int = FOOTER_DP, stacked: Boolean = false, note: View? = null, noteDp: Int = 0,
    ): LinearLayout {
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(padX), dp(18), dp(padX), if (pinned) dp(8) else dp(18))
        }
        val w = minOf(frame.width - dp(24), dp(widthDp))
        val footH = if (pinned) dp(footerDp) + (if (note != null) dp(noteDp) else 0) else 0
        val sv = Capped(activity) { frame.height - dp(24) - footH }.apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarSize = dp(3)
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(28))
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        sv.addView(col, FrameLayout.LayoutParams(-1, -2))
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.shape(kit.t.surface, 20)
            clipToOutline = true
        }
        card.addView(sv, LinearLayout.LayoutParams(-1, -2))
        if (pinned) {
            // a line pinned above the footer's divider (the layout list's reason), then the footer: one row, or [stacked] full-width buttons
            if (note != null) card.addView(note, LinearLayout.LayoutParams(-1, dp(noteDp)))
            val f = LinearLayout(activity).apply {
                if (stacked) { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(18), dp(20), dp(14)) }
                else { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END or Gravity.CENTER_VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(14)) }
            }
            footer = f
            card.addView(View(activity).apply { setBackgroundColor(kit.t.line) }, LinearLayout.LayoutParams(-1, 1))
            card.addView(f, LinearLayout.LayoutParams(-1, dp(footerDp)))
        }
        s.addView(card, FrameLayout.LayoutParams(w, -2, Gravity.CENTER))
        s.setOnClickListener { outside() }
        card.isClickable = true // a tap on the card is not a tap on the layer
        return col
    }

    companion object {
        /** The pinned footer's height: 48 dp buttons between 8 dp above and 14 dp below. */
        const val FOOTER_DP = 70
    }
}

/** A small line drawing in a [w] x [h] box of units, drawn at [wPx] x [hPx]: the picker's kinds and the sheet's shapes. */
internal class LineIcon(
    private val w: Float, private val h: Float, private val wPx: Int, private val hPx: Int, color: Int, private val stroke: Float,
    private val build: (LineIcon) -> Unit,
) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeWidth = stroke; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val solid = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.FILL }
    /** The outlines (stroked) and, apart, dashed outlines and filled dots, in units. */
    val lines = Path()
    val dashed = Path()
    val dots = Path()

    init { build(this) }

    override fun getIntrinsicWidth() = wPx
    override fun getIntrinsicHeight() = hPx
    override fun draw(c: Canvas) {
        val s = min(bounds.width() / w, bounds.height() / h)
        c.save()
        c.translate(bounds.left + (bounds.width() - w * s) / 2, bounds.top + (bounds.height() - h * s) / 2)
        c.scale(s, s)
        c.drawPath(lines, p)
        p.pathEffect = DashPathEffect(floatArrayOf(4f, 3f), 0f)
        c.drawPath(dashed, p)
        p.pathEffect = null
        c.drawPath(dots, solid)
        c.restore()
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha; solid.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf; solid.colorFilter = cf }
    @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT

    companion object {
        private fun rr(path: Path, l: Float, t: Float, r: Float, b: Float, rad: Float) = path.addRoundRect(RectF(l, t, r, b), rad, rad, Path.Direction.CW)

        /** The picker's icon of [kind], 40 units. */
        fun kind(kind: AddKind, color: Int, px: Int) = LineIcon(40f, 40f, px, px, color, 2f) { i ->
            when (kind) {
                AddKind.BUTTON -> {
                    i.dashed.addCircle(20f, 20f, 11f, Path.Direction.CW)
                    i.lines.moveTo(17f, 17.5f); i.lines.cubicTo(17f, 14f, 23f, 14f, 23f, 17.5f); i.lines.cubicTo(23f, 19.5f, 20f, 19.5f, 20f, 22f)
                    i.dots.addCircle(20f, 25.5f, 1.1f, Path.Direction.CW)
                }
                AddKind.STICK -> { i.lines.addCircle(20f, 20f, 13f, Path.Direction.CW); i.dots.addCircle(20f, 20f, 5f, Path.Direction.CW) }
                AddKind.LOOK -> rr(i.dashed, 6f, 9f, 34f, 31f, 5f)
                AddKind.DPAD -> { rr(i.lines, 15f, 5f, 25f, 15f, 2f); rr(i.lines, 5f, 15f, 15f, 25f, 2f); rr(i.lines, 25f, 15f, 35f, 25f, 2f); rr(i.lines, 15f, 25f, 25f, 35f, 2f) }
                AddKind.DIAMOND -> for ((x, y) in listOf(20f to 9f, 9f to 20f, 31f to 20f, 20f to 31f)) i.lines.addCircle(x, y, 5f, Path.Direction.CW)
                AddKind.ROW -> for (x in listOf(3f, 12f, 21f, 30f)) rr(i.lines, x, 15f, x + 8f, 25f, 2f)
            }
        }

        /** The sheet's icon of [shape]: the shape's outline in a 30 x 18 unit box. */
        fun shape(shape: Shape, color: Int, wPx: Int, hPx: Int) = LineIcon(30f, 18f, wPx, hPx, color, 1.8f) { i ->
            val x = 1.5f; val y = 1.5f; val w = 27f; val h = 15f
            when (shape) {
                Shape.CIRCLE -> i.lines.addCircle(x + w / 2, y + h / 2, min(w, h) / 2, Path.Direction.CW)
                Shape.RECT -> rr(i.lines, x, y, x + w, y + h, 2f)
                Shape.PILL -> rr(i.lines, x, y, x + w, y + h, h / 2)
                Shape.SHOULDER_L, Shape.SHOULDER_R -> {
                    val big = min(h * 0.7f, w * 0.45f); val r = 2f
                    val radii = if (shape == Shape.SHOULDER_L) floatArrayOf(big, big, r, r, r, r, r, r) else floatArrayOf(r, r, big, big, r, r, r, r)
                    i.lines.addRoundRect(RectF(x, y, x + w, y + h), radii, Path.Direction.CW)
                }
            }
        }
    }
}

/**
 * The customizer's in-frame cards: the Add picker and its Key row step; and the named layouts' cards: the
 * layout list, its row menu, the Delete question and the
 * name card with its own keyboard. Themed at open, rows at least 48 dp, every row and button labelled. Main thread only.
 */
class PadCards(private val activity: Activity, private val frame: KeyboardFrame, private val onClosed: () -> Unit) {
    private val d = activity.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val card = FrameCard(activity, frame)
    private lateinit var kit: Kit
    /** Which card is up ("picker", "rowopts", "list", "menu", "confirm", "name") and its rows and buttons by key, for [describe]. */
    private var which: String? = null
    private val rows = LinkedHashMap<String, View>()

    /** A card is up (it covers the whole frame). */
    val isOpen: Boolean get() = card.isOpen

    /** Opens the card that is up again in the same state (a light/dark switch draws it anew); null while none is up. */
    private var redo: (() -> Unit)? = null
    /** The tokens a card opened by [retheme] takes (the activity's resources may not have the new uiMode yet). */
    private var themed: Theme.Tokens? = null
    /** The row whose menu is open over the list. */
    private var menuAt: Int? = null

    /** The theme changed to [t]: the card that is up is opened again in it, in the same state (a light/dark switch). */
    fun retheme(t: Theme.Tokens) {
        if (!card.isOpen || !::kit.isInitialized || kit.t == t) return
        val r = redo ?: return
        themed = t
        try { r() } finally { themed = null }
    }

    /** Closes whatever is up; [notify]: tell the owner. */
    fun close(notify: Boolean = true) {
        if (!card.isOpen) return
        card.remove()
        which = null; rows.clear(); redo = null; menuAt = null
        menuShade = null; nameKbd = null; listArgs = null
        if (notify) onClosed()
    }

    /** Debug: `card <name>` and one `row <key> x y w h enabled|disabled` per row or button, in screen pixels. */
    fun describe(): List<String> {
        val w = which ?: return emptyList()
        val out = arrayListOf("card $w")
        val loc = IntArray(2)
        val vis = android.graphics.Rect()
        for ((k, v) in rows) {
            // a row scrolled (even partly) out of the card is not listed: a tap there would miss it
            if (!v.isShown || !v.getGlobalVisibleRect(vis) || vis.height() < v.height || vis.width() < v.width) continue
            v.getLocationOnScreen(loc)
            out += "row $k ${loc[0]} ${loc[1]} ${v.width} ${v.height} ${if (v.isEnabled) "enabled" else "disabled"}"
        }
        listArgs?.let { a -> for ((i, l) in a.layouts.withIndex()) out += "layoutrow $i ${l.id} ${if (l.id == a.currentId) "current" else "-"} ${l.name}" }
        if (w == "name") out += "namecard shift ${if (shift) "on" else "off"} save ${if (saveOk()) "enabled" else "disabled"} len ${typed.length} text ${typed}"
        return out
    }

    /** The name card's keyboard while it is up (its keys' rectangles for the debug `state`). */
    fun pickView(): PcKeyboardView? = nameKbd

    /** Debug: whether the name card's key [p] is wholly in view (a key scrolled out of a low card is not listed, so no tap misses it). */
    fun pickShown(p: Placed): Boolean {
        val v = nameKbd ?: return true
        val r = android.graphics.Rect()
        if (!v.getGlobalVisibleRect(r)) return false
        val loc = IntArray(2).also { v.getLocationInWindow(it) }
        val x = loc[0] + p.x; val y = loc[1] + p.y
        return x >= r.left && y >= r.top && x + p.w <= r.right && y + p.h <= r.bottom
    }

    private fun tablet() = PcLayouts.isTablet(activity)
    /** Phone landscape: the frame is wide and low (the picker takes two columns, the Key row step one line of choices). */
    private fun low() = !tablet() && frame.width > frame.height

    /** A new layer for card [name] (whatever was up goes, the owner is not told), themed now. */
    private fun begin(name: String): FrameLayout {
        val keep = listArgs
        close(notify = false)
        listArgs = keep
        kit = Kit(activity, themed ?: Theme.tokens(activity))
        val s = card.layer()
        which = name
        return s
    }

    private fun open(widthDp: Int, name: String): LinearLayout {
        val s = begin(name)
        listArgs = null
        // a tap outside the Add picker or the Key row step does nothing: Cancel, Back or Android's Back leave it
        return card.cardIn(kit, s, widthDp, pinned = true, outside = {}, padX = 12)
    }

    private fun title(s: String, padStart: Int = 12) = TextView(activity).apply {
        text = s; textSize = 18f; setTextColor(kit.t.text)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        includeFontPadding = false
        setPadding(dp(padStart), dp(4), dp(12), dp(14))
        isAccessibilityHeading = true
    }

    private fun caption(s: String, color: Int = kit.t.muted) = TextView(activity).apply {
        text = s; textSize = 13f; setTextColor(color); includeFontPadding = false
    }

    private val PICK = listOf(
        Triple(AddKind.BUTTON, "Button", "No action yet; its sheet opens"),
        Triple(AddKind.STICK, "Stick", "W A S D"),
        Triple(AddKind.LOOK, "Look area", "Drag moves the mouse"),
        Triple(AddKind.DPAD, "D-pad", "The four arrow keys"),
        Triple(AddKind.DIAMOND, "Four buttons", "Space, Ctrl, F, R"),
        Triple(AddKind.ROW, "Key row", "2 to 6 keys, 1 to 6"),
    )

    private fun keyOf(k: AddKind) = when (k) {
        AddKind.BUTTON -> "button"; AddKind.STICK -> "stick"; AddKind.LOOK -> "look"
        AddKind.DPAD -> "dpad"; AddKind.DIAMOND -> "diamond"; AddKind.ROW -> "row"
    }

    /** A picker row: the kind's icon, its name and a line under it (the reason when [reason] disables it), a chevron for a second step. */
    private fun row(kind: AddKind, name: String, line: String, reason: String?, chevron: Boolean, onTap: () -> Unit): View {
        val t = kit.t
        val r = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(60)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = kit.pressable(kit.shape(0, 12), 12)
        }
        val icon = ImageView(activity).apply {
            setImageDrawable(LineIcon.kind(kind, if (reason != null) t.disabled else t.text2, dp(40)))
            if (reason != null) alpha = 0.45f
        }
        r.addView(icon, LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(14) })
        val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(activity).apply {
            text = name; textSize = 16f; setTextColor(if (reason != null) t.disabled else t.text); includeFontPadding = false
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        texts.addView(caption(reason ?: line).apply { maxLines = 2 }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) })
        r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        if (chevron) r.addView(ImageView(activity).apply {
            setImageDrawable(app.kestrel.linux.ui.PathIcon("M9 5L16 12L9 19", if (reason != null) t.disabled else t.muted, dp(24), 2.2f))
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        r.contentDescription = if (reason != null) "$name, unavailable: $reason" else "$name, $line"
        r.isEnabled = reason == null
        r.isClickable = reason == null
        r.isFocusable = reason == null
        if (reason == null) r.setOnClickListener { onTap() }
        rows[keyOf(kind)] = r
        return r
    }

    private fun footerButton(key: String, v: TextView, widthDp: Int, gapBefore: Boolean = false) {
        val f = card.footer ?: return
        f.addView(v, LinearLayout.LayoutParams(dp(widthDp), dp(48)).apply { if (gapBefore) marginStart = dp(8) })
        rows[key] = v
    }

    /**
     * The Add picker: Button, Stick, Look area, D-pad, Four buttons, Key row; a kind with a reason in [reasons] is disabled and says
     * why. Key row opens its second step (count 2 to 6, horizontal or vertical); [rowReason] says why a count cannot be added.
     * [onPick] gets the kind, the key row's count and whether it is vertical; the card is closed first.
     */
    fun openPicker(reasons: Map<AddKind, String?>, rowReason: (Int) -> String?, onPick: (AddKind, Int, Boolean) -> Unit) {
        val two = low()
        val col = open(if (tablet()) 480 else if (two) 600 else 420, "picker")
        redo = { openPicker(reasons, rowReason, onPick) }
        col.contentDescription = "Add a control"
        col.addView(title("Add"))
        val views = PICK.map { (k, name, line) ->
            row(k, name, line, reasons[k], k == AddKind.ROW) {
                if (k == AddKind.ROW) openRowOptions(4, false, rowReason, onPick)
                else { close(notify = false); onPick(k, 0, false); onClosed() }
            }
        }
        if (two) {
            val cols = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            for (c in 0 until 2) {
                val v = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
                for (i in c * 3 until c * 3 + 3) v.addView(views[i], LinearLayout.LayoutParams(-1, -2).apply { if (i % 3 > 0) topMargin = dp(4) })
                cols.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (c > 0) marginStart = dp(8) })
            }
            col.addView(cols, LinearLayout.LayoutParams(-1, -2))
        } else for ((i, v) in views.withIndex()) col.addView(v, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(4) })
        footerButton("cancel", kit.outlineButton("Cancel") { close() }, 110)
    }

    /** The Key row step: how many keys (2 to 6) and the direction, a preview, then Add; Back returns to the picker. */
    private fun openRowOptions(n: Int, vertical: Boolean, rowReason: (Int) -> String?, onPick: (AddKind, Int, Boolean) -> Unit) {
        val compact = low()
        val col = open(if (tablet()) 480 else if (compact) 600 else 420, "rowopts")
        redo = { openRowOptions(n, vertical, rowReason, onPick) }
        col.contentDescription = "Key row"
        col.addView(title("Key row"))
        fun again(n2: Int, v2: Boolean) = frame.post { if (which == "rowopts") openRowOptions(n2, v2, rowReason, onPick) }
        val count = kit.segmented((2..6).map { "$it" }, n - 2) { i -> again(i + 2, vertical) }
        val dir = kit.segmented(listOf("Horizontal", "Vertical"), if (vertical) 1 else 0) { i -> again(n, i == 1) }
        for (i in 0 until count.childCount) count.getChildAt(i).let { it.contentDescription = "${i + 2} keys"; rows["n${i + 2}"] = it }
        rows["horizontal"] = dir.getChildAt(0); rows["vertical"] = dir.getChildAt(1)
        fun labelled(label: String, v: View) = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, dp(12), 0)
            addView(caption(label).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
            addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        if (compact) {
            val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            line.addView(labelled("How many keys", count), LinearLayout.LayoutParams(0, -2, 0.55f))
            line.addView(labelled("Direction", dir), LinearLayout.LayoutParams(0, -2, 0.45f))
            col.addView(line, LinearLayout.LayoutParams(-1, -2))
        } else {
            col.addView(labelled("How many keys", count), LinearLayout.LayoutParams(-1, -2))
            col.addView(labelled("Direction", dir), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        }
        // the preview: the keys as they will stand, on the keyboard's colour
        val t = kit.t
        val vert = vertical && !compact
        val prev = LinearLayout(activity).apply {
            orientation = if (vert) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = kit.shape(t.kbd, 12)
            setPadding(0, dp(10), 0, dp(10))
            contentDescription = "Preview: keys 1 to $n, ${if (vertical) "vertical" else "horizontal"}"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        for (i in 1..n) prev.addView(TextView(activity).apply {
            text = "$i"; textSize = 14f; setTextColor(t.kbdtext); gravity = Gravity.CENTER; includeFontPadding = false
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            background = kit.shape(t.kbdkey, 7)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(32), dp(32)).apply { if (i > 1) { if (vert) topMargin = dp(2) else marginStart = dp(4) } })
        col.addView(prev, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); marginStart = dp(12); marginEnd = dp(12) })
        val reason = rowReason(n)
        col.addView(caption(reason ?: "Keys 1 to $n. Each key can be changed in its sheet.", if (reason != null) t.danger else t.muted).apply {
            setPadding(dp(12), dp(8), dp(12), dp(4))
        })
        footerButton("back", kit.outlineButton("Back") { frame.post { if (which == "rowopts") openPicker(rowReasonsBack, rowReason, onPick) } }, 100)
        val add = kit.primaryButton("Add") { close(notify = false); onPick(AddKind.ROW, n, vertical); onClosed() }
        if (reason != null) { add.isEnabled = false; add.isClickable = false; primaryLook(add, false); add.contentDescription = "Add, unavailable: $reason" }
        footerButton("add", add, 100, gapBefore = true)
    }

    /** The picker's reasons, kept for Back from the Key row step. */
    private var rowReasonsBack: Map<AddKind, String?> = emptyMap()

    /** [openPicker] remembering [reasons] for the Key row step's Back. */
    fun openAdd(reasons: Map<AddKind, String?>, rowReason: (Int) -> String?, onPick: (AddKind, Int, Boolean) -> Unit) {
        rowReasonsBack = reasons
        openPicker(reasons, rowReason, onPick)
    }

    // --- the named layouts

    /** What the layout list asks of its owner. The owner acts, then opens what comes next (the list again, or nothing). */
    interface ListActions {
        /** A tap on a row: [id] becomes current; the list is closed first. */
        fun use(id: String)
        /** New layout's Save: [name] is clean (1 to 24 characters), not yet made unique. */
        fun create(name: String, start: PadRepo.Start)
        fun duplicate(id: String)
        /** Rename's Save: [name] is clean, not yet made unique. */
        fun rename(id: String, name: String)
        /** Delete, after the question. */
        fun delete(id: String)
        /** The Linux app in front (its id and what to call it), which can get a layout of its own; null: none is. */
        fun app(): Pair<String, String>?
        /** The app in front opens layout [id] from now on, or ([on] false) no longer does. */
        fun ownLayout(id: String, on: Boolean)
        /** Reset all (offered here only when the Edit-mode strip had no room for it); the list is closed first. */
        fun resetAll()
    }

    private class ListArgs(val layouts: List<PadDoc>, val currentId: String, val canCreate: Boolean, val showResetAll: Boolean, val cb: ListActions)
    /** The list's contents while the list or one of its cards (menu, question, name) is up: their Back and Cancel go back to it. */
    private var listArgs: ListArgs? = null
    /** The row menu's layer over the list (a tap on it outside the menu closes the menu). */
    private var menuShade: FrameLayout? = null

    private val medium = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)

    /** Back on a card: the row menu, the question and the name card go back to the list; the list and the picker close. */
    fun back() {
        when (which) {
            "menu" -> closeMenu()
            "confirm", "name" -> backToList()
            else -> close()
        }
    }

    private fun backToList() {
        val a = listArgs ?: run { close(); return }
        frame.post { if (which == "confirm" || which == "name") openList(a.layouts, a.currentId, a.canCreate, a.showResetAll, a.cb) }
    }

    private fun disable(v: TextView, reason: String, label: String) {
        v.isEnabled = false; v.isClickable = false; primaryLook(v, false)
        v.contentDescription = "$label, unavailable: $reason"
    }

    /**
     * A primary button's look: the accent fill, or while it cannot be used the grey of a dimmed strip pill in both themes (the
     * disabled text on the raised surface with an outline, about 4:1), not the accent faded to peach under white (1.8:1).
     */
    private fun primaryLook(b: TextView, on: Boolean) {
        val t = kit.t
        b.alpha = 1f
        if (on) { b.background = kit.pressable(kit.shape(t.accent, 12), 12); b.setTextColor(t.onaccent) }
        else { b.background = kit.shape(t.surface2, 12, t.line2); b.setTextColor(t.disabled) }
    }

    /**
     * The layout list: "Game layouts", one row per layout (the current one ticked and marked "current"), a 48 dp "⋮" for its
     * menu; "New layout" (disabled at [PadStore.MAX_LAYOUTS] with the reason pinned above the footer) and, with [showResetAll],
     * "Reset all". The rows scroll; the footer stays. A narrow card stacks its footer's buttons.
     */
    fun openList(layouts: List<PadDoc>, currentId: String, canCreate: Boolean, showResetAll: Boolean, cb: ListActions) {
        val a = ListArgs(layouts, currentId, canCreate, showResetAll, cb)
        val s = begin("list")
        listArgs = a
        redo = {
            val m = menuAt
            openList(layouts, currentId, canCreate, showResetAll, cb)
            // the row menu that was open over it opens again under its new "⋮" once the list is laid out
            if (m != null) frame.post { if (which == "list") rows["more$m"]?.let { openMenu(m, it) } }
        }
        val t = kit.t
        val wPx = minOf(frame.width - dp(24), dp(460))
        val stack = wPx < dp(300)
        val note = if (canCreate) null else caption(FULL_REASON).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(24), 0, dp(24), 0); maxLines = 2
        }
        val footDp = if (stack) 18 + 48 + 14 + (if (showResetAll) 56 else 0) else FrameCard.FOOTER_DP
        val col = card.cardIn(kit, s, 460, pinned = true, outside = {}, padX = 8, footerDp = footDp, stacked = stack, note = note, noteDp = 30)
        col.contentDescription = "Game layouts"
        col.addView(title("Game layouts", padStart = 16))
        for ((i, l) in layouts.withIndex()) {
            val cur = l.id == currentId
            val r = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(52)
                setPadding(dp(12), 0, 0, 0)
                background = kit.pressable(kit.shape(0, 12), 12)
            }
            r.addView(ImageView(activity).apply {
                if (cur) setImageDrawable(app.kestrel.linux.ui.PathIcon("M5 12.5L9.6 17L19 7.5", t.accent, dp(20), 2.6f))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginStart = dp(10); marginEnd = dp(24) })
            val texts = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(activity).apply {
                text = l.name; textSize = 16f; setTextColor(t.text); includeFontPadding = false
                typeface = if (cur) android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false) else medium
                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            })
            val apps = PadRepo.appsOf(l.id).joinToString(", ") { it.name }
            val sub = listOfNotNull(if (cur) "current" else null, if (apps.isEmpty()) null else "opens with $apps").joinToString(", ")
            if (sub.isNotEmpty()) texts.addView(caption(sub, t.muted).apply { textSize = 12f; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) })
            r.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
            val more = ImageView(activity).apply {
                setImageDrawable(dots(t.text2))
                scaleType = ImageView.ScaleType.CENTER
                background = kit.pressable(kit.shape(0, 24), 24)
                contentDescription = "More for ${l.name}"
                isClickable = true; isFocusable = true
            }
            more.setOnClickListener { if (which == "list") openMenu(i, more) }
            r.addView(more, LinearLayout.LayoutParams(dp(48), dp(48)).apply { marginEnd = dp(4) })
            r.contentDescription = if (sub.isEmpty()) l.name else "${l.name}, $sub"
            r.isSelected = cur
            r.isClickable = true; r.isFocusable = true
            r.setOnClickListener { if (which == "list") { close(notify = false); cb.use(l.id); onClosed() } }
            rows["use$i"] = r; rows["more$i"] = more
            col.addView(r, LinearLayout.LayoutParams(-1, -2).apply { if (i > 0) topMargin = dp(4) })
        }
        val f = card.footer ?: return
        val newBtn = kit.primaryButton("New layout") { if (which == "list") openName("New layout", "", true) { n, st -> cb.create(n, st) } }
        if (!canCreate) disable(newBtn, FULL_REASON, "New layout")
        val resetBtn = if (showResetAll) kit.outlineButton("Reset all") { if (which == "list") { close(notify = false); cb.resetAll(); onClosed() } } else null
        if (stack) {
            f.addView(newBtn, LinearLayout.LayoutParams(-1, dp(48)))
            resetBtn?.let { f.addView(it, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(8) }) }
        } else {
            resetBtn?.let {
                f.addView(it, LinearLayout.LayoutParams(dp(110), dp(48)))
                f.addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            }
            f.addView(newBtn, LinearLayout.LayoutParams(dp(140), dp(48)))
        }
        rows["new"] = newBtn
        resetBtn?.let { rows["reset"] = it }
    }

    /** Three dots, 24 dp: the rows' "⋮". */
    private fun dots(color: Int) = LineIcon(24f, 24f, dp(24), dp(24), color, 0f) { i ->
        for (y in listOf(5.5f, 12f, 18.5f)) i.dots.addCircle(12f, y, 2f, android.graphics.Path.Direction.CW)
    }

    /** Row [i]'s menu under its "⋮" ([anchor]; above it when there is no room): Duplicate, Rename, Delete, each disabled with its reason. */
    private fun openMenu(i: Int, anchor: View) {
        val a = listArgs ?: return
        val s = card.scrim ?: return
        val l = a.layouts.getOrNull(i) ?: return
        val t = kit.t
        val shade = FrameLayout(activity).apply { isClickable = true; setOnClickListener { closeMenu() } }
        // the list under the menu is out of the screen reader's reach until the menu goes
        s.getChildAt(0)?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        s.addView(shade, FrameLayout.LayoutParams(-1, -1))
        menuShade = shade
        which = "menu"
        menuAt = i
        val m = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = kit.shape(t.surface, 14, t.line2)
            elevation = 8 * d
            setPadding(dp(6), dp(8), dp(6), dp(8))
            isClickable = true
            contentDescription = "Layout ${l.name}"
        }
        fun item(key: String, label: String, reason: String?, danger: Boolean, act: () -> Unit) {
            val v = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(if (reason != null) 64 else 48)
                setPadding(dp(14), 0, dp(14), 0)
                background = kit.pressable(kit.shape(0, 10), 10)
            }
            v.addView(TextView(activity).apply {
                text = label; textSize = 15f; typeface = medium; includeFontPadding = false
                setTextColor(if (reason != null) t.disabled else if (danger) t.danger else t.text)
            })
            if (reason != null) v.addView(caption(reason).apply { textSize = 12f }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(3) })
            if (reason != null) { v.isEnabled = false; v.contentDescription = "$label, unavailable: $reason" }
            else { v.isClickable = true; v.isFocusable = true; v.contentDescription = label; v.setOnClickListener { if (which == "menu") act() } }
            rows[key] = v
            m.addView(v, LinearLayout.LayoutParams(-1, -2))
        }
        a.cb.app()?.let { (id, name) ->
            val own = PadRepo.appsOf(l.id).any { it.appId == id }
            item("app", if (own) "Do not open with $name" else "Open with $name", null, false) { close(notify = false); a.cb.ownLayout(l.id, !own); if (!isOpen) onClosed() }
        }
        item("dup", "Duplicate", if (a.canCreate) null else FULL_REASON, false) { close(notify = false); a.cb.duplicate(l.id); if (!isOpen) onClosed() }
        item("rename", "Rename", null, false) { openName("Rename", l.name, false) { n, _ -> a.cb.rename(l.id, n) } }
        item("delete", "Delete", if (a.layouts.size > 1) null else "The only layout cannot be deleted", true) { openConfirm(l) }
        // under the "⋮", its right edge at the button's; above it when it would leave the frame
        val w = minOf(dp(248), s.width - dp(24))
        m.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        val at = IntArray(2).also { anchor.getLocationInWindow(it) }
        val base = IntArray(2).also { s.getLocationInWindow(it) }
        val ax = at[0] - base[0]; val ay = at[1] - base[1]
        val x = (ax + anchor.width - w).coerceIn(dp(12), maxOf(dp(12), s.width - w - dp(12)))
        var y = ay + anchor.height + dp(2)
        if (y + m.measuredHeight > s.height - dp(12)) y = ay - m.measuredHeight - dp(2)
        y = y.coerceIn(dp(12), maxOf(dp(12), s.height - m.measuredHeight - dp(12)))
        shade.addView(m, FrameLayout.LayoutParams(w, -2, Gravity.TOP or Gravity.START).apply { leftMargin = x; topMargin = y })
    }

    private fun closeMenu() {
        val sh = menuShade ?: return
        menuShade = null; menuAt = null
        card.scrim?.let { it.removeView(sh); it.getChildAt(0)?.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO }
        rows.remove("app"); rows.remove("dup"); rows.remove("rename"); rows.remove("delete")
        if (which == "menu") which = "list"
    }

    /** The Delete question: Delete / Cancel; Cancel and Back go back to the list. */
    private fun openConfirm(l: PadDoc) {
        val a = listArgs ?: return
        val s = begin("confirm")
        redo = { openConfirm(l) }
        val col = card.cardIn(kit, s, 460, pinned = true, outside = {}, padX = 24)
        col.contentDescription = "Delete ${l.name}"
        col.addView(title("Delete \"${l.name}\"?", padStart = 0))
        col.addView(TextView(activity).apply {
            text = "Its controls and places go with it. Undo cannot bring it back."
            textSize = 14f; setTextColor(kit.t.muted); setLineSpacing(0f, 1.15f)
        }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        footerButton("cancel", kit.outlineButton("Cancel") { if (which == "confirm") backToList() }, 100)
        footerButton("confirm", kit.primaryButton("Delete") { if (which == "confirm") { close(notify = false); a.cb.delete(l.id); if (!isOpen) onClosed() } }.apply {
            contentDescription = "Delete ${l.name}"
        }, 100, gapBefore = true)
    }

    // the name card's state
    private val typed = StringBuilder()
    private var shift = false
    private var start = 0
    private var nameKbd: PcKeyboardView? = null
    private var fieldText: TextView? = null
    private var fieldCount: TextView? = null
    private var shiftBadge: TextView? = null
    private var emptyHint: View? = null
    private var saveBtn: TextView? = null
    private var field: View? = null

    private fun saveOk() = PadStore.cleanName(typed.toString()) != null

    /**
     * The name card: a name field with the count, for New the start choice, the card's own keyboard (letters, digits, space,
     * hyphen, Shift, Backspace; the rest dimmed) and Cancel / Save. Android's keyboard is never asked for: the window keeps its focus.
     * Save is disabled while the name is empty after trimming. [onSave] gets the clean name and the start (Gamepad for a rename).
     */
    fun openName(title: String, initial: String, withStart: Boolean, onSave: (String, PadRepo.Start) -> Unit) {
        val s = begin("name")
        val t = kit.t
        typed.setLength(0); typed.append(initial.take(PadStore.NAME_MAX))
        shift = false; start = 0
        redo = {
            // the name typed so far, Shift and the start choice stay
            val now = typed.toString(); val sh = shift; val st = start
            openName(title, now, withStart, onSave)
            shift = sh; start = st
            if (withStart) renderStartRef?.invoke()
            showTyped()
        }
        // beside the keyboard in phone landscape, and in any wide window too low for the stacked card (a tablet's per-app window)
        val stackedDp = if (withStart) 640 else 550
        val side = low() || (frame.width > frame.height && frame.width >= dp(700) && frame.height < dp(stackedDp + 24))
        val portrait = !tablet() && !side
        val col = card.cardIn(kit, s, if (side) 820 else 560, pinned = !side, outside = {}, padX = if (side) 20 else 24)
        col.contentDescription = title
        // the field: the name, a caret at its end, "Shift" while the card's Shift is on, the count
        val fText = TextView(activity).apply { textSize = 17f; typeface = medium; setTextColor(t.text); includeFontPadding = false; maxLines = 1 }
        val caret = View(activity).apply { setBackgroundColor(t.accent) }
        val badge = TextView(activity).apply {
            text = "Shift"; textSize = 12f; setTextColor(t.onaccent); includeFontPadding = false
            typeface = android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false)
            background = kit.shape(t.accent, 9); setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        val count = TextView(activity).apply { textSize = 13f; setTextColor(t.muted); includeFontPadding = false }
        val fieldV = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), 0, dp(14), 0)
            background = kit.shape(t.surface2, 12, t.accent, 2)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            addView(fText, LinearLayout.LayoutParams(-2, -2))
            addView(caret, LinearLayout.LayoutParams(dp(2), dp(24)).apply { marginStart = dp(1) })
            addView(View(activity), LinearLayout.LayoutParams(0, 1, 1f))
            addView(badge, LinearLayout.LayoutParams(-2, -2).apply { marginEnd = dp(10) })
            addView(count, LinearLayout.LayoutParams(-2, -2))
        }
        for (c in listOf(fText, caret, badge, count)) c.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        val hint = caption("Type a name to save it").apply { setPadding(0, dp(6), 0, 0) }
        fieldText = fText; fieldCount = count; shiftBadge = badge; emptyHint = hint; field = fieldV
        rows["field"] = fieldV
        // the start choice: a segmented row, three radio rows in portrait
        val startBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        fun renderStart() {
            startBox.removeAllViews()
            START_KEYS.forEach { rows.remove(it) }
            startBox.addView(caption("Start from").apply { typeface = medium }, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = dp(if (portrait) 4 else 10) })
            if (portrait) {
                for ((i, label) in START_NAMES.withIndex()) {
                    val on = i == start
                    val r = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = dp(48)
                        background = kit.pressable(kit.shape(0, 10), 10)
                        isClickable = true; isFocusable = true; isSelected = on
                        contentDescription = label
                        setOnClickListener { if (which == "name" && start != i) { start = i; frame.post { if (which == "name") renderStartRef?.invoke() } } }
                    }
                    val ring = android.graphics.drawable.LayerDrawable(arrayOf(
                        android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setStroke(dp(2), if (on) t.accent else t.line2) },
                        android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(if (on) t.accent else 0) },
                    )).apply { setLayerInset(1, dp(5), dp(5), dp(5), dp(5)) }
                    r.addView(View(activity).apply { background = ring; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                        LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(14) })
                    r.addView(TextView(activity).apply {
                        text = label; textSize = 15f; setTextColor(t.text); includeFontPadding = false
                        typeface = if (on) android.graphics.Typeface.create(android.graphics.Typeface.DEFAULT, 600, false) else medium
                        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    })
                    startBox.addView(r, LinearLayout.LayoutParams(-1, -2))
                    rows[START_KEYS[i]] = r
                }
            } else {
                val seg = kit.segmented(START_NAMES, start) { i -> if (which == "name" && start != i) { start = i; frame.post { if (which == "name") renderStartRef?.invoke() } } }
                for (i in 0 until seg.childCount) {
                    val c = seg.getChildAt(i)
                    if (side) c.layoutParams = LinearLayout.LayoutParams(-2, -2)
                    c.contentDescription = START_NAMES[i]
                    rows[START_KEYS[i]] = c
                }
                startBox.addView(seg, LinearLayout.LayoutParams(if (side) -2 else -1, -2))
            }
        }
        renderStartRef = { renderStart() }
        if (withStart) renderStart()
        // the keyboard: the phone layout at the small height, its keys typing the fixed table (never the Linux key layout)
        val kb = PcKeyboardView(activity).apply {
            pickMode = true
            heightSetting = "s"
            layout = PcLayouts.PHONE
            pickLabels = { code -> nameLabel(code) }
            onPick = { code -> nameTyped(code) }
            onTapKey = { p -> nameTyped(p.key.code) }
            retheme(t)
        }
        nameKbd = kb
        val save = kit.primaryButton("Save") { if (which == "name" && saveOk()) onSave(PadStore.cleanName(typed.toString()) ?: return@primaryButton, START_VALUES[start]) }
        val cancel = kit.outlineButton("Cancel") { if (which == "name") backToList() }
        saveBtn = save
        if (side) {
            // phone landscape: the field and the start choice beside the keyboard, so nothing scrolls while typing
            val line = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
            val left = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            left.addView(title(title, padStart = 0))
            left.addView(fieldV, LinearLayout.LayoutParams(-1, dp(52)))
            left.addView(hint)
            if (withStart) left.addView(startBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
            left.addView(View(activity), LinearLayout.LayoutParams(1, 0, 1f))
            val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            buttons.addView(cancel, LinearLayout.LayoutParams(dp(100), dp(48)))
            buttons.addView(save, LinearLayout.LayoutParams(dp(100), dp(48)).apply { marginStart = dp(8) })
            left.addView(buttons, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            line.addView(left, LinearLayout.LayoutParams(((minOf(frame.width - dp(24), dp(820)) - dp(60)) / 2).coerceAtLeast(dp(240)), -1))
            line.addView(kb, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(20) })
            col.addView(line, LinearLayout.LayoutParams(-1, -2))
            rows["cancel"] = cancel; rows["save"] = save
        } else {
            col.addView(title(title, padStart = 0))
            col.addView(fieldV, LinearLayout.LayoutParams(-1, dp(52)))
            col.addView(hint)
            if (withStart) col.addView(startBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            col.addView(kb, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16); bottomMargin = dp(8) })
            footerButton("cancel", cancel, 100)
            footerButton("save", save, 100, gapBefore = true)
        }
        showTyped()
    }

    private var renderStartRef: (() -> Unit)? = null

    private fun nameLabel(code: Int): String? = nameKeyLabel(code, shift)

    /** A key of the card's keyboard (or a hardware key's code mapped to it) was typed. */
    private fun nameTyped(code: Int) {
        if (which != "name") return
        when (code) {
            BACKSPACE -> if (typed.isNotEmpty()) typed.setLength(typed.length - 1)
            SHIFT -> shift = !shift
            else -> {
                val c = nameChar(code, shift) ?: return
                if (typed.length < PadStore.NAME_MAX) typed.append(c)
                shift = false
            }
        }
        showTyped()
    }

    private fun showTyped() {
        val txt = typed.toString()
        fieldText?.text = txt
        fieldCount?.text = "${txt.length} / ${PadStore.NAME_MAX}"
        shiftBadge?.visibility = if (shift) View.VISIBLE else View.GONE
        // its space stays, so the centred card keeps its height when the first letter is typed
        emptyHint?.visibility = if (saveOk()) View.INVISIBLE else View.VISIBLE
        field?.contentDescription = "Layout name"
        field?.stateDescription = (if (txt.isEmpty()) "empty" else "$txt, ${txt.length} of ${PadStore.NAME_MAX}") + (if (shift) ", Shift on" else "")
        nameKbd?.let { it.picked = if (shift) listOf(SHIFT) else emptyList(); it.invalidate() }
        saveBtn?.let { b ->
            val ok = saveOk()
            b.isEnabled = ok; b.isClickable = ok; primaryLook(b, ok)
            b.contentDescription = if (ok) "Save" else "Save, unavailable: type a name"
        }
    }

    /** Hardware keys keyed down while the name card is up (their ups are taken too). */
    private val hardDown = HashSet<Int>()

    /** The window lost its focus: a key held then is released elsewhere, so no later up of it is held back. */
    fun focusLost() { hardDown.clear() }

    /**
     * A hardware key that would reach Linux, while the name card is up: letters, digits, space and hyphen type, Backspace
     * deletes, Enter saves (when it can), Escape cancels; every other such key is taken too, so nothing reaches Linux. Null for a key
     * Android keeps ([leftToAndroid]: volume, power, media, a gamepad's buttons, the system's Back): Android handles it, card up or
     * not. False when the name card is not up (an up of a key pressed while it was goes on being taken, so Linux never sees it alone).
     */
    fun hardKey(e: KeyEvent): Boolean? {
        if (leftToAndroid(e)) return if (which == "name") null else false
        if (which != "name") {
            // a press outside the card: whatever was held from it is not (its up is Linux's again)
            if (e.action == KeyEvent.ACTION_DOWN) hardDown.remove(e.keyCode)
            else if (e.action == KeyEvent.ACTION_UP && hardDown.remove(e.keyCode)) return true
            return false
        }
        if (e.action == KeyEvent.ACTION_UP) { hardDown.remove(e.keyCode); return true }
        if (e.action != KeyEvent.ACTION_DOWN) return true
        hardDown += e.keyCode
        when (e.keyCode) {
            KeyEvent.KEYCODE_DEL -> nameTyped(BACKSPACE)
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> if (e.repeatCount == 0 && saveOk()) saveBtn?.performClick()
            KeyEvent.KEYCODE_ESCAPE -> if (e.repeatCount == 0) backToList()
            else -> {
                val ch = e.unicodeChar.toChar()
                val ok = (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == ' ' || ch == '-'
                if (ok && typed.length < PadStore.NAME_MAX) { typed.append(ch); showTyped() }
            }
        }
        return true
    }

    /**
     * Keys Android keeps while the name card is up: Android's system keys (volume, power, Home, media...) but a keyboard's own Back
     * key (it is a key like the others), media keys and a gamepad's buttons.
     */
    private fun leftToAndroid(e: KeyEvent): Boolean {
        val code = e.keyCode
        if (code == KeyEvent.KEYCODE_BACK) return BackRouter.fromKey(e) != BackRouter.KeyBack.KEY
        return e.isSystem || KeyEvent.isMediaSessionKey(code) || KeyEvent.isGamepadButton(code)
    }

    companion object {
        private const val BACKSPACE = 14
        private const val SHIFT = 42
        private const val SPACE = 57
        const val FULL_REASON = "20 layouts is the most. Delete one first."
        private val START_NAMES = listOf("Keys and mouse", "Game controller", "Copy of current", "Blank")
        private val START_KEYS = listOf("start_gamepad", "start_controller", "start_copy", "start_blank")
        private val START_VALUES = listOf(PadRepo.Start.GAMEPAD, PadRepo.Start.CONTROLLER, PadRepo.Start.COPY, PadRepo.Start.BLANK)

        /** What the name card's key [code] reads: the typing table's character (upper case with [shift]), Shift, Backspace, Space; null for the rest. */
        fun nameKeyLabel(code: Int, shift: Boolean): String? = when (code) {
            BACKSPACE, SHIFT, SPACE -> KeyLabels.label(code, false, false, false)
            else -> nameChar(code, shift)?.toString()
        }

        /**
         * The character the name card's key [code] types: a fixed US table (evdev q..p, a..l, z..m, the digits 1..9 and 0, the hyphen,
         * space), upper case with [shift]; null for every other key. Never from the Linux key layout, so a name is Latin letters,
         * digits, space and hyphen whatever that layout is.
         */
        fun nameChar(code: Int, shift: Boolean): Char? {
            val c = when (code) {
                in 16..25 -> "qwertyuiop"[code - 16]
                in 30..38 -> "asdfghjkl"[code - 30]
                in 44..50 -> "zxcvbnm"[code - 44]
                in 2..10 -> '0' + (code - 1)
                11 -> '0'
                12 -> '-'
                SPACE -> ' '
                else -> return null
            }
            return if (shift) c.uppercaseChar() else c
        }
    }
}
