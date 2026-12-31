package app.kestrel.linux.input

import app.kestrel.linux.pad.PadCode
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeProvider
import app.kestrel.linux.Compositor
import app.kestrel.linux.R
import app.kestrel.linux.ui.Theme
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** A control's rectangle in this view's pixels: [round] controls (a stick, a circle button) are circles. */
class PadRect(val c: Control, val cx: Float, val cy: Float, val w: Float, val h: Float) {
    val round: Boolean get() = c.kind == Kind.STICK || c.shape == Shape.CIRCLE
    val left get() = cx - w / 2
    val top get() = cy - h / 2
    fun contains(x: Float, y: Float): Boolean =
        if (round) hypot(x - cx, y - cy) <= min(w, h) / 2 else x >= left && x < left + w && y >= top && y < top + h
}

/**
 * The Game layout's gamepad, drawn: a transparent view
 * as big as the frame. It has no touch handling (the frame routes the fingers and [hit] says what is under one); in Edit mode it
 * draws the controls outlined with their names, the selection with its handle and action bar, and the hint line. For
 * TalkBack it is one virtual node per control, "<name>, <action>". Main thread only.
 */
class GamePadView(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var t = Theme.tokens(ctx)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val bold = Typeface.create("sans-serif", Typeface.BOLD)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val rect = RectF()
    /** The Edit-mode outline's dashes (6 on, 4 off). */
    private val dash = DashPathEffect(floatArrayOf(6 * d, 4 * d), 0f)

    /** The layout shown: its controls, places and assignments. */
    var doc: PadDoc = PadDocs.gamepad("l1", "Gamepad")
        set(v) { field = v; assigns = PadDocs.assigns(v); relayout(); invalidate() }
    /** What each control is set to, by id (from [doc]). */
    var assigns: Map<String, Assign> = PadDocs.assigns(doc)
        private set
    /** How many units of [doc] have no room on this frame. */
    var notFitting = 0
        private set
    /** The touch logic, asked which controls are pressed or toggled on. */
    var state: GamePadState? = null
    /** Edit mode: controls are outlined and named, a dim layer lies under them. */
    var editing = false
        set(v) { field = v; if (!v) { selected = null; barPressed = null; cancelDrag() }; invalidate() }
    /** Whether the display is a tablet (picks the arrangement). */
    var tablet = false
        set(v) { field = v; relayout(); invalidate() }
    /** The box (dp) the dropped-down strip takes, or null: a dragged control may not lie on it. */
    var stripBox: () -> PadBox? = { null }
    /** A drag ended on a free place: the control and its new centre as fractions (the controller saves it). */
    var onMoved: (String, Float, Float) -> Unit = { _, _, _ -> }
    /** See-through: the fills are translucent; else opaque. */
    var see = false
        set(v) { field = v; invalidate() }
    // the thumb on each stick held now (this view's pixels), by control id; the knob follows it, clamped to the rim (two sticks)
    private val thumbs = HashMap<String, PointF>()

    /** The thumb on stick [id] is at [p] (null: lifted). */
    fun setThumb(id: String, p: PointF?) {
        if (p == null) { if (thumbs.remove(id) != null) invalidate() } else { thumbs[id] = p; invalidate() }
    }

    fun clearThumbs() { if (thumbs.isNotEmpty()) { thumbs.clear(); invalidate() } }
    /** The control whose sheet is open (outlined in the accent). */
    var highlight: String? = null
        set(v) { field = v; invalidate() }
    /** TalkBack's click on a control: a whole touch in play, a selection in Edit mode (set by the controller). */
    var onTapControl: (Control) -> Unit = {}
    /** TalkBack's custom action on the selected unit: "larger", "smaller", "assign" or "remove". */
    var onA11yAction: (Control, String) -> Unit = { _, _ -> }
    /** A resize ended: the unit and its new geometry for the current arrangement (the controller saves it). */
    var onResized: (String, Geom) -> Unit = { _, _ -> }

    /** Edit mode's selection: a unit id (a single control's id or its group's), or null. */
    var selected: String? = null
        set(v) { if (field != v) { field = v; invalidate(); a11yChanged() } }

    /** A message for the hint line under the strip (such as "No room"), shown for [HINT_MS]; null: none. */
    private var flash: String? = null
    private val unflash = Runnable { flash = null; invalidate() }

    /** Shows [msg] on the hint line for four seconds. */
    fun flashHint(msg: String) {
        removeCallbacks(unflash)
        flash = msg
        postDelayed(unflash, HINT_MS)
        invalidate()
    }

    // what is drawn, hit and spoken
    private var rects: List<PadRect> = emptyList()
    private var a11yFocus = -1

    // a unit (a control or a whole group) being dragged in Edit mode, or going back to its start: its members are drawn shifted by
    // (dragDx, dragDy) in this view's pixels from where they are laid out
    private var dragUnit: String? = null
    private var dragPointer = -1
    private var dragStartX = 0f; private var dragStartY = 0f
    private var dragDx = 0f; private var dragDy = 0f
    private var dragBlocked = false
    private var backUnit: String? = null
    private var backAnim: android.animation.ValueAnimator? = null

    // the selected unit being resized by its handle: the finger's offset to the unit's bottom right corner, the geometry it would
    // get, and its members drawn at that geometry
    private var resizeUnit: String? = null
    private var resizePointer = -1
    private var grabDx = 0f; private var grabDy = 0f
    private var resizeGeom: Geom? = null
    private var resizeRects: Map<String, PadRect> = emptyMap()

    private val keymap: () -> Unit = { invalidate() }

    fun retheme(tokens: Theme.Tokens) { t = tokens; invalidate() }

    fun rects(): List<PadRect> = rects

    /** The arrangement the frame uses now ("tablet", "phone_land" or "portrait"). */
    fun arrangement(): String = GamePadLayout.arrangement(tablet, Math.round(width / d), Math.round(height / d))

    fun rectOf(id: String): PadRect? = rects.firstOrNull { it.c.id == id }

    private data class LaidKey(val doc: PadDoc, val w: Int, val h: Int, val tablet: Boolean)
    private var laidCache: Pair<LaidKey, PadGeometry.Laid>? = null

    private fun relayout() {
        cancelDrag()
        if (width <= 0 || height <= 0) { rects = emptyList(); notFitting = 0; return }
        val wDp = Math.round(width / d); val hDp = Math.round(height / d)
        // the same document on the same frame lays out the same: a relayout that changes neither (a cancel, a resize of nothing) reuses it
        val key = LaidKey(doc, wDp, hDp, tablet)
        val laid = laidCache?.takeIf { it.first == key }?.second
            ?: PadGeometry.controls(doc, wDp, hDp, tablet).also { laidCache = key to it }
        notFitting = laid.notFitting
        rects = laid.controls.map { pxRect(it, wDp, hDp) }
        // a selection whose unit is gone (removed, or no room on this frame) goes too
        if (selected != null && rects.none { unitOf(it.c) == selected }) selected = null
    }

    /** [c]'s rectangle in pixels: its dp box on the [wDp] x [hDp] frame scaled per axis ([PadGeometry.pxBox]), so touching never overlaps. */
    private fun pxRect(c: Control, wDp: Int, hDp: Int): PadRect {
        val b = PadGeometry.pxBox(c, wDp, hDp, width, height)
        return PadRect(c, (b.l + b.r) / 2, (b.t + b.b) / 2, b.r - b.l, b.b - b.t)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) { super.onSizeChanged(w, h, oldw, oldh); relayout() }

    private fun unitOf(c: Control) = c.group ?: c.id
    private fun wDp() = Math.round(width / d)
    private fun hDp() = Math.round(height / d)

    /** The unit of the control [id] (its group's id or its own). */
    fun unitOfId(id: String): String? = rects.firstOrNull { it.c.id == id }?.let { unitOf(it.c) }

    /** The members of unit [u] as drawn now (moved by a drag, or at a resize's geometry). */
    private fun unitRects(u: String): List<PadRect> = rects.filter { unitOf(it.c) == u }.map { live(it) }

    /** The box around unit [u]'s members (this view's pixels), as drawn now; null when it is not shown. */
    private fun unionOf(u: String): RectF? {
        val ms = unitRects(u)
        if (ms.isEmpty()) return null
        return RectF(ms.minOf { it.left }, ms.minOf { it.top }, ms.maxOf { it.left + it.w }, ms.maxOf { it.top + it.h })
    }

    // --- dragging a unit in Edit mode (a group member drags its whole group)

    /** True while a finger drags a control or a group. */
    val dragging: Boolean get() = dragUnit != null

    /** The pointer that drags, or -1. */
    fun dragPointerId(): Int = if (dragUnit != null) dragPointer else -1

    /** Starts dragging the unit of control [id] with [pointer], which is at ([x], [y]); the unit keeps its offset to the finger. */
    fun beginDrag(id: String, pointer: Int, x: Float, y: Float): Boolean {
        if (dragUnit != null || resizeUnit != null) return false
        backAnim?.cancel(); backAnim = null; backUnit = null
        val u = unitOfId(id) ?: return false
        dragUnit = u; dragPointer = pointer; dragStartX = x; dragStartY = y
        dragDx = 0f; dragDy = 0f; dragBlocked = false
        invalidate()
        return true
    }

    /**
     * The finger is at ([x], [y]): the unit follows, clamped so all its members stay inside the frame; blocked when one member box
     * would lie on another control, the handle or the strip ([PadGeometry.moveBlocked]).
     */
    fun dragTo(x: Float, y: Float) {
        val u = dragUnit ?: return
        val ms = rects.filter { unitOf(it.c) == u }
        if (ms.isEmpty()) return
        val l = ms.minOf { it.left }; val t0 = ms.minOf { it.top }
        val r = ms.maxOf { it.left + it.w }; val b = ms.maxOf { it.top + it.h }
        dragDx = (x - dragStartX).coerceIn(min(0f, -l), max(0f, width - r))
        dragDy = (y - dragStartY).coerceIn(min(0f, -t0), max(0f, height - b))
        val fx = ((l + r) / 2 + dragDx) / width; val fy = ((t0 + b) / 2 + dragDy) / height
        dragBlocked = PadGeometry.moveBlocked(rects.map { it.c }, u, fx, fy, wDp(), hDp(), stripBox())
        invalidate()
    }

    /** The finger lifted: a free place is kept ([onMoved] with the unit's new centre), a blocked one sends the unit back. */
    fun endDrag() {
        val u = dragUnit ?: return
        val ms = rects.filter { unitOf(it.c) == u }
        if (ms.isEmpty()) { cancelDrag(); return }
        if (dragBlocked) {
            val sx = dragDx; val sy = dragDy
            dragUnit = null; backUnit = u
            val a = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 160
                addUpdateListener { v ->
                    val f = v.animatedValue as Float
                    dragDx = sx * (1 - f); dragDy = sy * (1 - f)
                    invalidate()
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(an: android.animation.Animator) { if (backAnim === an) { backUnit = null; backAnim = null; invalidate() } }
                    override fun onAnimationCancel(an: android.animation.Animator) {}
                })
            }
            backAnim = a
            a.start()
            return
        }
        val l = ms.minOf { it.left }; val t0 = ms.minOf { it.top }
        val r = ms.maxOf { it.left + it.w }; val b = ms.maxOf { it.top + it.h }
        val fx = ((l + r) / 2 + dragDx) / width; val fy = ((t0 + b) / 2 + dragDy) / height
        // the controller swaps in the new placement before the drag is cleared, so the unit does not flash back
        onMoved(u, fx, fy)
        dragUnit = null
        invalidate()
    }

    /** A drag or a resize is dropped where it started and nothing is saved (cancel, Edit mode left, reload, relayout). */
    fun cancelDrag() {
        backAnim?.cancel(); backAnim = null; backUnit = null
        var was = false
        if (dragUnit != null) { dragUnit = null; was = true }
        if (resizeUnit != null) { resizeUnit = null; resizeGeom = null; resizeRects = emptyMap(); was = true }
        if (was) invalidate()
    }

    // --- resizing the selection by its handle

    /** True while a finger drags the selection's handle. */
    val resizing: Boolean get() = resizeUnit != null

    /** The pointer that resizes, or -1. */
    fun resizePointerId(): Int = if (resizeUnit != null) resizePointer else -1

    /** Starts resizing the selection with [pointer], which landed at ([x], [y]) on the handle. */
    fun beginResize(pointer: Int, x: Float, y: Float): Boolean {
        if (dragUnit != null || resizeUnit != null) return false
        val u = selected ?: return false
        val box = unionOf(u) ?: return false
        backAnim?.cancel(); backAnim = null; backUnit = null
        resizeUnit = u; resizePointer = pointer
        grabDx = box.right - x; grabDy = box.bottom - y
        resizeGeom = null; resizeRects = emptyMap()
        invalidate()
        return true
    }

    /** The finger is at ([x], [y]): the unit's bottom right corner follows it within the limits ([PadGeometry.resize]); the top left stays. */
    fun resizeTo(x: Float, y: Float) {
        val u = resizeUnit ?: return
        val laid = rects.map { it.c }
        val wDp = wDp(); val hDp = hDp()
        val g = PadGeometry.resize(doc, laid, u, (x + grabDx) / d, (y + grabDy) / d, wDp, hDp, stripBox()) ?: return
        resizeGeom = g
        // the unit as it would be laid out with that geometry (a group's members at their places in the formation)
        val shown = PadGeometry.controls(PadDocs.setGeom(doc, arrangement(), u, g), wDp, hDp, tablet).controls
        resizeRects = shown.filter { unitOf(it) == u }.associate { c -> c.id to pxRect(c, wDp, hDp) }
        invalidate()
    }

    /** The finger lifted: the geometry reached is reported ([onResized]); nothing when the finger never moved. */
    fun endResize() {
        val u = resizeUnit ?: return
        val g = resizeGeom
        if (g != null) onResized(u, g)
        resizeUnit = null; resizeGeom = null; resizeRects = emptyMap()
        invalidate()
    }

    // the rectangle to draw and describe: the dragged (or returning) unit is where the finger or the animation has it, a resized one
    // at the geometry the handle gives
    private fun live(p: PadRect): PadRect {
        resizeRects[p.c.id]?.let { return it }
        val u = unitOf(p.c)
        return if (u == dragUnit || u == backUnit) PadRect(p.c, p.cx + dragDx, p.cy + dragDy, p.w, p.h) else p
    }

    // --- the selection's handle and action bar

    /** The handle's centre (this view's pixels): on the outline's bottom right corner, moved inside the frame and below the strip. */
    private fun handleCentre(): PointF? {
        if (!editing || dragUnit != null) return null
        val u = selected ?: return null
        val box = unionOf(u) ?: return null
        val g = (if (isGroup(u)) 8 else 4) * d
        val half = HANDLE_TOUCH_DP / 2 * d
        val top = (stripBox()?.b?.times(d) ?: 0f) + half
        val x = (box.right + g).coerceIn(half, max(half, width - half))
        val y = (box.bottom + g).coerceIn(min(top, height - half), max(top, height - half))
        return PointF(x, y)
    }

    private fun isGroup(u: String) = doc.groups.any { it.id == u }

    /** The action bar's buttons ("assign", "remove") and their rectangles, under the unit or above it, inside the frame; none while a finger moves or resizes it. */
    private fun barButtons(): List<Pair<String, RectF>> {
        if (!editing || dragUnit != null || resizeUnit != null) return emptyList()
        val u = selected ?: return emptyList()
        val box = unionOf(u) ?: return emptyList()
        val items = if (isGroup(u)) listOf("remove") else listOf("assign", "remove")
        fun bw(i: String) = (if (i == "assign") 96 else 104) * d
        val gap = 8 * d; val pad = 4 * d
        val w = items.sumOf { bw(it).toDouble() }.toFloat() + gap * (items.size - 1) + 2 * pad
        val h = 52 * d
        val edge = 8 * d
        val top = (stripBox()?.b?.times(d) ?: 0f) + edge
        val x = (box.centerX() - w / 2).coerceIn(edge, max(edge, width - edge - w))
        var y = box.bottom + 26 * d
        if (y + h > height - edge) {
            y = box.top - 12 * d - h
            // no room above either (a control as tall as the frame): under it, pushed in from the bottom edge
            if (y < top) y = (box.bottom + 26 * d).coerceAtMost(height - edge - h).coerceAtLeast(top)
        }
        val out = ArrayList<Pair<String, RectF>>()
        var bx = x + pad
        for (i in items) {
            out += i to RectF(bx, y + pad, bx + bw(i), y + pad + 44 * d)
            bx += bw(i) + gap
        }
        barBox.set(x, y, x + w, y + h)
        return out
    }
    private val barBox = RectF()

    /** True when ([x], [y]) is on the selection's handle (its 44 dp touch box). */
    fun hitHandle(x: Float, y: Float): Boolean {
        val c = handleCentre() ?: return false
        val half = HANDLE_TOUCH_DP / 2 * d
        return x >= c.x - half && x < c.x + half && y >= c.y - half && y < c.y + half
    }

    /** The action bar's button under ([x], [y]) ("assign" / "remove"), or null; the bar's padding counts as no button. */
    fun hitBar(x: Float, y: Float): String? = barButtons().firstOrNull { it.second.contains(x, y) }?.first

    /** True when ([x], [y]) is on the action bar (a button or its padding). */
    fun onBar(x: Float, y: Float): Boolean = barButtons().isNotEmpty() && barBox.contains(x, y)

    /** The bar button a finger holds now (drawn pressed). */
    var barPressed: String? = null
        set(v) { if (field != v) { field = v; invalidate() } }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        Compositor.keymapListeners += keymap
    }

    override fun onDetachedFromWindow() {
        Compositor.keymapListeners -= keymap
        super.onDetachedFromWindow()
    }

    /** The control under ([x], [y]): buttons first, then the stick, then the look area (they may overlap at the edges). */
    fun hit(x: Float, y: Float): PadRect? {
        val order = rects.filter { it.c.kind == Kind.BUTTON } + rects.filter { it.c.kind == Kind.STICK } + rects.filter { it.c.kind == Kind.LOOK }
        return order.firstOrNull { it.contains(x, y) }
    }

    // --- labels

    private fun mouseName(b: Int) = when (b) { 272 -> "LMB"; 273 -> "RMB"; else -> "MMB" }
    private fun key(code: Int) = GamePadView.keyName(code)

    /** What a control reads: its key, the keys joined with "+", or the mouse button. */
    fun labelOf(id: String): String = when (val a = assigns[id]?.action) {
        is Action.Key -> key(a.code)
        is Action.Combo -> a.codes.joinToString("+") { key(it) }
        is Action.Mouse -> mouseName(a.button)
        is Action.Pad -> PadCode.NAMES[a.code] ?: "?"
        null -> ""
    }

    private fun spokenAction(id: String): String = when (val a = assigns[id]?.action) {
        is Action.Key -> spokenKey(a.code)
        is Action.Combo -> a.codes.joinToString(" plus ") { spokenKey(it) }
        is Action.Mouse -> when (a.button) { 272 -> "left mouse button"; 273 -> "right mouse button"; else -> "middle mouse button" }
        is Action.Pad -> PadCode.spoken(a.code)
        null -> ""
    }

    private fun withAlpha(c: Int, a: Int) = Color.argb(a, Color.red(c), Color.green(c), Color.blue(c))

    // --- drawing

    override fun onDraw(c: Canvas) {
        if (editing) c.drawColor(0x40000000)
        val dark = t.dark
        val glass = if (dark) Color.rgb(46, 45, 49) else Color.rgb(244, 246, 249)
        val ink = if (dark) 0xFFE8EAED.toInt() else 0xFF1A2128.toInt()
        val capInk = if (dark) 0xFFFFD8C2.toInt() else 0xFF7A3508.toInt()
        // 72 % glass with a hairline in both themes; see-through lets a little more of the picture through in dark
        val a = if (see && dark) 0x99 else 0xB8
        val edge = if (dark) 0x2EFFFFFF else 0x33000000
        val st = state
        // the unit being dragged or resized is drawn last, over the others
        val order = rects.sortedBy { val u = unitOf(it.c); u == dragUnit || u == backUnit || u == resizeUnit }
        for (p0 in order) {
            val p = live(p0)
            val id = p.c.id
            when (p.c.kind) {
                Kind.STICK -> drawStick(c, p, glass, a, capInk, edge)
                Kind.LOOK -> drawLook(c, p, ink, st?.isTouched(id) == true)
                Kind.BUTTON -> {
                    val on = st?.isOn(id) == true
                    val touched = st?.isTouched(id) == true && !editing
                    // a button without an action: a fainter fill, a dashed outline and "?"
                    val none = assigns[id]?.action == null
                    var bg = glass; var alpha = if (none) (if (dark) 0x73 else 0x8C) else a; var fg = ink; var cap = capInk
                    if (touched) { bg = t.sel; alpha = 0xFF }
                    // a toggle that is on: the keyboard's accent pair, as a locked key
                    if (on) { bg = t.kbdaccent; alpha = 0xFF; fg = t.onkbdaccent; cap = t.onkbdaccent }
                    val path = shapePath(p)
                    fill.color = withAlpha(bg, alpha)
                    c.drawPath(path, fill)
                    if (none && !editing) {
                        line.color = ink; line.strokeWidth = 2 * d; line.pathEffect = dash
                        c.drawPath(path, line)
                    } else if (!none) {
                        line.color = edge; line.strokeWidth = d; line.pathEffect = null
                        c.drawPath(path, line)
                    }
                    if (editing) {
                        line.color = withAlpha(t.kbdaccent, 0xE0); line.strokeWidth = 2 * d
                        line.pathEffect = if (id == highlight) null else dash
                        if (id == highlight) line.strokeWidth = 3 * d
                        c.drawPath(path, line)
                    }
                    line.pathEffect = null
                    for (l in labels(p)) drawLabel(c, l, if (l.small) cap else fg)
                }
            }
            if (unitOf(p.c) == dragUnit && dragBlocked) warn(c, p)
        }
        if (editing) drawSelection(c)
        // Edit mode: the selected control's name (a selected group's own name) outside it, over the other controls; none
        // without a selection, so the names do not cover the controls
        if (editing) selectedName()?.let { n ->
            fill.color = withAlpha(if (dark) Color.rgb(34, 33, 37) else Color.rgb(244, 246, 249), 0xE0)
            c.drawRoundRect(n.box, 6 * d, 6 * d, fill)
            drawLabel(c, n, ink)
        }
        if (editing) { drawHandle(c); drawBar(c); drawHint(c) }
    }

    private val selPath = Path()

    /** The selection: a solid accent outline with a halo for any picture, 4 dp outside a control's shape, 8 dp around a group. */
    private fun drawSelection(c: Canvas) {
        val u = selected ?: return
        val ms = unitRects(u)
        if (ms.isEmpty()) return
        val halo = if (t.dark) 0xBF000000.toInt() else 0xE6FFFFFF.toInt()
        val group = isGroup(u)
        val path = selPath
        path.rewind()
        val p0 = ms[0]
        if (group) {
            rect.set(ms.minOf { it.left } - 8 * d, ms.minOf { it.top } - 8 * d, ms.maxOf { it.left + it.w } + 8 * d, ms.maxOf { it.top + it.h } + 8 * d)
            path.addRoundRect(rect, 16 * d, 16 * d, Path.Direction.CW)
        } else if (p0.c.kind == Kind.LOOK) {
            rect.set(p0.left - 4 * d, p0.top - 4 * d, p0.left + p0.w + 4 * d, p0.top + p0.h + 4 * d)
            path.addRoundRect(rect, 20 * d, 20 * d, Path.Direction.CW)
        } else path.set(shapePath(p0, 4 * d))
        // a group: outline and halo only, so a neighbour under its box stays visible
        line.pathEffect = null
        line.color = halo; line.strokeWidth = 6.5f * d
        c.drawPath(path, line)
        line.color = t.kbdaccent; line.strokeWidth = 3 * d
        c.drawPath(path, line)
    }

    /** The corner handle: drawn 20 dp in the accent inside a halo ring, with the resize arrows; a 44 dp ring while it is dragged. */
    private fun drawHandle(c: Canvas) {
        val h = handleCentre() ?: return
        if (resizeUnit != null) {
            fill.color = withAlpha(t.kbdaccent, if (t.dark) 0x29 else 0x24)
            c.drawCircle(h.x, h.y, 22 * d, fill)
            line.pathEffect = null; line.color = withAlpha(t.kbdaccent, 0xE0); line.strokeWidth = 1.5f * d
            c.drawCircle(h.x, h.y, 22 * d, line)
        }
        line.pathEffect = null
        line.color = if (t.dark) 0x8CFFFFFF.toInt() else 0x73000000; line.strokeWidth = d
        c.drawCircle(h.x, h.y, 12.5f * d, line)
        fill.color = if (t.dark) 0xBF000000.toInt() else 0xE6FFFFFF.toInt()
        c.drawCircle(h.x, h.y, 12 * d, fill)
        fill.color = t.kbdaccent
        c.drawCircle(h.x, h.y, 10 * d, fill)
        // the arrows: a diagonal with two corners, in a 14 dp box
        val s = d; val ox = h.x - 7 * s; val oy = h.y - 7 * s
        val arrows = selPath
        arrows.rewind()
        arrows.moveTo(ox + 3 * s, oy + 3 * s); arrows.lineTo(ox + 11 * s, oy + 11 * s)
        arrows.moveTo(ox + 11 * s, oy + 6 * s); arrows.lineTo(ox + 11 * s, oy + 11 * s); arrows.lineTo(ox + 6 * s, oy + 11 * s)
        arrows.moveTo(ox + 3 * s, oy + 8 * s); arrows.lineTo(ox + 3 * s, oy + 3 * s); arrows.lineTo(ox + 8 * s, oy + 3 * s)
        line.color = t.onkbdaccent; line.strokeWidth = 1.9f * d
        line.strokeCap = Paint.Cap.ROUND; line.strokeJoin = Paint.Join.ROUND
        c.drawPath(arrows, line)
        line.strokeCap = Paint.Cap.BUTT; line.strokeJoin = Paint.Join.MITER
    }

    /** The action bar: Assign and Remove (a group: Remove), 44 dp buttons on a card under the unit or above it. */
    private fun drawBar(c: Canvas) {
        val bs = barButtons()
        if (bs.isEmpty()) return
        fill.color = t.surface
        c.drawRoundRect(barBox, 11 * d, 11 * d, fill)
        line.pathEffect = null; line.color = t.line2; line.strokeWidth = d
        c.drawRoundRect(barBox, 11 * d, 11 * d, line)
        text.typeface = medium; text.textSize = 14 * d
        for ((k, r) in bs) {
            fill.color = if (k == barPressed) t.sel else t.surface2
            c.drawRoundRect(r, 7 * d, 7 * d, fill)
            text.color = if (k == "remove") t.danger else t.text
            c.drawText(if (k == "assign") "Assign" else "Remove", r.centerX(), r.centerY() - (text.ascent() + text.descent()) / 2, text)
        }
    }

    /** The hint line's text in Edit mode, or null. */
    private fun hintText(): String? = when {
        flash != null -> flash
        doc.items.isEmpty() -> "No controls. Tap Add."
        notFitting == 1 -> "1 control does not fit here"
        notFitting > 1 -> "$notFitting controls do not fit here"
        else -> null
    }

    /** The hint line: one centred line on its own scrim under the dropped strip; it never takes a touch. */
    private fun drawHint(c: Canvas) {
        val s = hintText() ?: return
        val r = hintBox(s)
        fill.color = if (t.dark) 0xEB222125.toInt() else 0xF0F4F6F9.toInt()
        c.drawRoundRect(r, 16 * d, 16 * d, fill)
        text.typeface = medium; text.textSize = 14 * d; text.color = t.text
        c.drawText(s, r.centerX(), r.centerY() - (text.ascent() + text.descent()) / 2, text)
    }

    private fun hintBox(s: String): RectF {
        text.typeface = medium; text.textSize = 14 * d
        val w = min(text.measureText(s) + 28 * d, width.toFloat())
        val h = text.descent() - text.ascent() + 12 * d
        val top = ((stripBox()?.b ?: (PadMove.STRIP_TOP + PadMove.stripHeight(tablet))) + 8) * d
        return RectF(width / 2f - w / 2, top, width / 2f + w / 2, top + h)
    }

    // The warning of a drag that would land on something: a solid red outline and a red tint, apart from the dashed edit outline.
    private fun warn(c: Canvas, p: PadRect) {
        val red = if (t.dark) 0xFFFF6B5E.toInt() else 0xFFC62828.toInt()
        val g = 2 * d
        fill.color = withAlpha(red, 0x4D)
        line.pathEffect = null
        // a light halo under the red keeps the outline at 3:1 on any picture
        line.color = if (t.dark) 0xCC000000.toInt() else 0xE6FFFFFF.toInt(); line.strokeWidth = 6 * d
        if (p.round) c.drawOval(p.left - g, p.top - g, p.left + p.w + g, p.top + p.h + g, line)
        else c.drawRoundRect(p.left - g, p.top - g, p.left + p.w + g, p.top + p.h + g, 16 * d, 16 * d, line)
        line.color = red; line.strokeWidth = 3 * d
        if (p.round) {
            c.drawOval(p.left - g, p.top - g, p.left + p.w + g, p.top + p.h + g, fill)
            c.drawOval(p.left - g, p.top - g, p.left + p.w + g, p.top + p.h + g, line)
        } else {
            c.drawRoundRect(p.left - g, p.top - g, p.left + p.w + g, p.top + p.h + g, 16 * d, 16 * d, fill)
            c.drawRoundRect(p.left - g, p.top - g, p.left + p.w + g, p.top + p.h + g, 16 * d, 16 * d, line)
        }
    }

    private val shapeP = Path()
    private val radii = FloatArray(8)

    /**
     * The outline of button [p]'s shape, grown by [g] px on every side: a circle on the box's
     * shorter side, a rectangle with 7 dp corners, a pill (half the height), a shoulder with one large upper outer corner of
     * min(0.7 h, 0.45 w) and 7 dp elsewhere. The same path fills, outlines and shows pressed and toggled states. Shared: copy to keep it.
     */
    private fun shapePath(p: PadRect, g: Float = 0f): Path {
        shapeP.rewind()
        if (p.round) { shapeP.addCircle(p.cx, p.cy, min(p.w, p.h) / 2 + g, Path.Direction.CW); return shapeP }
        rect.set(p.left - g, p.top - g, p.left + p.w + g, p.top + p.h + g)
        val k = 7 * d + g
        val big = min(p.h * 0.7f, p.w * 0.45f) + g
        val corners = when (p.c.shape) {
            Shape.PILL -> floatArrayOf(p.h / 2 + g, p.h / 2 + g, p.h / 2 + g, p.h / 2 + g)
            Shape.SHOULDER_L -> floatArrayOf(big, k, k, k)
            Shape.SHOULDER_R -> floatArrayOf(k, big, k, k)
            else -> floatArrayOf(k, k, k, k)
        }
        for (i in 0 until 4) { radii[2 * i] = corners[i]; radii[2 * i + 1] = corners[i] }
        shapeP.addRoundRect(rect, radii, Path.Direction.CW)
        return shapeP
    }

    /** A text drawn on the pad: centred at [x] on the baseline [base]; [box] is where its ink can be (for measuring). */
    private class Label(val text: String, val x: Float, val base: Float, val size: Float, val face: Typeface, val small: Boolean, val box: RectF)

    private fun label(s: String, x: Float, base: Float, size: Float, face: Typeface, small: Boolean = false): Label {
        text.typeface = face; text.textSize = size
        val w = text.measureText(s)
        return Label(s, x, base, size, face, small, RectF(x - w / 2, base + text.ascent(), x + w / 2, base + text.descent()))
    }

    private fun drawLabel(c: Canvas, l: Label, color: Int) {
        text.typeface = l.face; text.textSize = l.size; text.color = color
        c.drawText(l.text, l.x, l.base, text)
    }

    // A button shows its name (A, L1) over the key it sends when its name is that short; the D-pad, Select, Start and added buttons show
    // the key alone, a combination with "combo" under it. In Edit mode the name is drawn outside the control instead ([nameBox]).
    private fun shortName(c: Control) = c.kind == Kind.BUTTON && c.name.length <= 2

    /** The texts inside button [p]: the main one and, under it, the small one. */
    private fun labels(p: PadRect): List<Label> {
        val none = assigns[p.c.id]?.action == null
        val label = if (none) "?" else labelOf(p.c.id)
        val named = !editing && shortName(p.c) && !none
        val main = if (named) p.c.name else label
        val small = when {
            named -> if (label == main) "" else label
            assigns[p.c.id]?.action is Action.Combo -> "combo"
            else -> ""
        }
        if (main.isEmpty() && small.isEmpty()) return emptyList()
        val room = p.w - 8 * d
        text.typeface = bold
        var size = min(max(p.h * 0.34f, 12 * d), 22 * d)
        text.textSize = size
        while (size > 9 * d && text.measureText(main) > room) { size -= d; text.textSize = size }
        val hasSmall = small.isNotEmpty()
        val dy = if (hasSmall) -p.h * 0.1f else 0f
        val out = ArrayList<Label>()
        if (main.isNotEmpty()) out += label(main, p.cx, p.cy + dy - (text.ascent() + text.descent()) / 2, size, bold)
        if (hasSmall) {
            text.typeface = medium
            var s2 = min(max(p.h * 0.18f, 9 * d), 12 * d)
            text.textSize = s2
            while (s2 > 8 * d && text.measureText(small) > room) { s2 -= d; text.textSize = s2 }
            out += label(small, p.cx, p.cy + p.h * 0.27f - (text.ascent() + text.descent()) / 2, s2, medium, small = true)
        }
        return out
    }

    /** The stick's four key names (up, down, left, right) at its rim, or a controller stick's side. */
    private fun stickLabels(p: PadRect): List<Label> {
        val arrows = assigns[p.c.id]?.stickArrows == true
        val stick = assigns[p.c.id]?.stickPad ?: StickPad.NONE
        val names = if (arrows) listOf("↑", "↓", "←", "→") else GamePadStore.WASD.map { key(it) }
        val r = min(p.w, p.h) / 2
        val size = min(max(r * 0.14f, 11 * d), 15 * d)
        text.typeface = bold; text.textSize = size
        val ty = -(text.ascent() + text.descent()) / 2
        // a controller's stick has no keys: its side at the rim
        if (stick != StickPad.NONE) return listOf(label(if (stick == StickPad.LEFT) "L" else "R", p.cx, p.cy - r + r * 0.18f + ty, size, bold))
        return listOf(
            label(names[0], p.cx, p.cy - r + r * 0.18f + ty, size, bold),
            label(names[1], p.cx, p.cy + r - r * 0.18f + ty, size, bold),
            label(names[2], p.cx - r + r * 0.17f, p.cy + ty, size, bold),
            label(names[3], p.cx + r - r * 0.17f, p.cy + ty, size, bold),
        )
    }

    /**
     * Edit mode: where the control's name goes, on the name scrim: centred under its box, above it when there is no room below,
     * none when neither fits inside the frame. The look area's own words are its name, so it has none.
     */
    private fun nameBox(p: PadRect): Label? =
        if (p.c.kind == Kind.LOOK) null else nameBox(p.c.name, p.cx, p.top, p.top + p.h)

    /** The selected unit's name tag: a single control's name, or for a group the group's ("D-pad", "Four buttons", "Key row"). */
    private fun selectedName(): Label? {
        val u = selected ?: return null
        val ms = unitRects(u)
        if (ms.isEmpty()) return null
        val g = doc.groups.firstOrNull { it.id == u } ?: return nameBox(ms[0])
        val name = when (g.type) { GroupType.DPAD -> "D-pad"; GroupType.DIAMOND -> "Four buttons"; GroupType.ROW -> "Key row" }
        val l = ms.minOf { it.left }; val r = ms.maxOf { it.left + it.w }
        return nameBox(name, (l + r) / 2, ms.minOf { it.top }, ms.maxOf { it.top + it.h })
    }

    private fun nameBox(name: String, cx: Float, boxTop: Float, boxBottom: Float): Label? {
        val size = 12 * d
        text.typeface = bold; text.textSize = size
        val tw = text.measureText(name)
        val padX = 6 * d; val padY = 2 * d; val gap = 3 * d
        val h = text.descent() - text.ascent() + 2 * padY
        val w = tw + 2 * padX
        if (w > width) return null
        val l = (cx - w / 2).coerceIn(0f, width - w)
        val top = when {
            boxBottom + gap + h <= height -> boxBottom + gap
            boxTop - gap - h >= 0f -> boxTop - gap - h
            else -> return null
        }
        val base = top + padY - text.ascent()
        return Label(name, l + w / 2, base, size, bold, false, RectF(l, top, l + w, top + h))
    }

    private fun drawStick(c: Canvas, p: PadRect, glass: Int, a: Int, capInk: Int, edge: Int) {
        val r = min(p.w, p.h) / 2
        fill.color = withAlpha(glass, a)
        c.drawCircle(p.cx, p.cy, r, fill)
        line.color = edge; line.strokeWidth = d; line.pathEffect = null
        c.drawCircle(p.cx, p.cy, r, line)
        if (editing) {
            line.color = withAlpha(t.kbdaccent, 0xE0); line.strokeWidth = (if (p.c.id == highlight) 3 else 2) * d
            line.pathEffect = if (p.c.id == highlight) null else DashPathEffect(floatArrayOf(6 * d, 4 * d), 0f)
            c.drawCircle(p.cx, p.cy, r, line)
            line.pathEffect = null
        }
        for (l in stickLabels(p)) drawLabel(c, l, capInk)
        val kr = r * 0.38f
        var kx = p.cx; var ky = p.cy
        val th = thumbs[p.c.id]
        if (th != null && !editing) {
            val dx = th.x - p.cx; val dy = th.y - p.cy
            val dist = hypot(dx, dy)
            val lim = r - kr
            if (dist > lim && dist > 0f) { kx = p.cx + dx / dist * lim; ky = p.cy + dy / dist * lim } else { kx = th.x; ky = th.y }
        }
        fill.color = withAlpha(t.accent, 0xD9)
        c.drawCircle(kx, ky, kr, fill)
    }

    private fun drawLook(c: Canvas, p: PadRect, ink: Int, touched: Boolean) {
        rect.set(p.left, p.top, p.left + p.w, p.top + p.h)
        val strokeA = if (touched || editing) 0x80 else 0x59
        val tone = if (t.dark) Color.WHITE else Color.BLACK
        if (touched) { fill.color = withAlpha(tone, 0x14); c.drawRoundRect(rect, 16 * d, 16 * d, fill) }
        line.color = withAlpha(if (editing) t.accent else tone, strokeA)
        line.strokeWidth = 2 * d
        line.pathEffect = DashPathEffect(floatArrayOf(8 * d, 6 * d), 0f)
        c.drawRoundRect(rect, 16 * d, 16 * d, line)
        line.pathEffect = null
        if (p.c.id == highlight) { line.color = t.accent; line.strokeWidth = 3 * d; c.drawRoundRect(rect, 16 * d, 16 * d, line) }
        text.typeface = medium
        text.color = ink
        // the label fits the area: smaller type down to 9 dp, then the hint on two lines, then the name alone (a narrow per-app window)
        val room = p.w - 12 * d
        var size = min(max(p.h * 0.075f, 11 * d), 14 * d)
        fun widest(ls: List<String>): Float { text.textSize = size; return ls.maxOf { text.measureText(it) } }
        var lines = listOf("Look area", "drag = mouse move")
        while (size > 9 * d && widest(lines) > room) size -= d
        if (widest(lines) > room) lines = listOf("Look area", "drag =", "mouse move")
        if (widest(lines) > room || lines.size * size * 1.3f > p.h - 8 * d) lines = listOf("Look area")
        text.textSize = size
        val ty = -(text.ascent() + text.descent()) / 2
        val pitch = size * 1.3f
        val first = p.cy - pitch * (lines.size - 1) / 2
        // a scrim behind the words keeps them at 4.5:1 on any picture
        val tw = lines.maxOf { text.measureText(it) }
        rect.set(p.cx - tw / 2 - 8 * d, first - size * 0.9f - 2 * d, p.cx + tw / 2 + 8 * d, first + pitch * (lines.size - 1) + size * 0.9f + 2 * d)
        fill.color = withAlpha(if (t.dark) Color.rgb(34, 33, 37) else Color.rgb(244, 246, 249), 0xE0)
        c.drawRoundRect(rect, 8 * d, 8 * d, fill)
        for ((i, l) in lines.withIndex()) c.drawText(l, p.cx, first + pitch * i + ty, text)
    }

    // --- debug

    /**
     * Debug lines for the state command, in screen pixels: `notfit <n>`; per control `pad <id> x y w h <hold> on|off <shape> <group|-> <label>`
     * (the label last, it may contain spaces); in Edit mode `name <id> x y w h` for each name drawn outside its control, and `label <id>
     * x y w h` for each key label drawn on a control.
     */
    fun describe(): List<String> {
        val loc = IntArray(2).also { getLocationOnScreen(it) }
        fun box(r: RectF) = "${loc[0] + r.left.toInt()} ${loc[1] + r.top.toInt()} ${r.width().toInt()} ${r.height().toInt()}"
        val out = ArrayList<String>()
        out += "notfit $notFitting"
        for (p in rects) {
            val a = assigns[p.c.id]
            val hold = (a?.hold ?: Hold.HELD).name.lowercase()
            val label = when (p.c.kind) {
                Kind.STICK -> when (a?.stickPad) { StickPad.LEFT -> "padl"; StickPad.RIGHT -> "padr"; else -> if (a?.stickArrows == true) "arrows" else "wasd" }
                Kind.LOOK -> (a?.lookSpeed ?: 1f).toString()
                Kind.BUTTON -> labelOf(p.c.id)
            }
            out += "pad ${p.c.id} ${loc[0] + p.left.toInt()} ${loc[1] + p.top.toInt()} ${p.w.toInt()} ${p.h.toInt()} $hold ${if (state?.isOn(p.c.id) == true) "on" else "off"} ${p.c.shape.name.lowercase()} ${p.c.group ?: "-"} $label"
        }
        if (editing) selectedName()?.let { out += "name ${selected} ${box(it.box)}" }
        if (editing) for (p in rects) {
            val ls = when (p.c.kind) { Kind.STICK -> stickLabels(p); Kind.BUTTON -> labels(p); Kind.LOOK -> emptyList() }
            for (l in ls) out += "label ${p.c.id} ${box(l.box)}"
        }
        if (editing) {
            out += "sel ${selected ?: "none"}"
            handleCentre()?.let { h ->
                val half = HANDLE_TOUCH_DP / 2 * d
                out += "handle ${box(RectF(h.x - half, h.y - half, h.x + half, h.y + half))}"
            }
            for ((k, r) in barButtons()) out += "bar $k ${box(r)}"
            hintText()?.let { out += "hint $it" }
        }
        return out
    }

    // --- TalkBack: one virtual node per control

    private fun spokenFor(p: PadRect): String {
        val id = p.c.id
        return when (p.c.kind) {
            Kind.STICK -> "${p.c.name}, ${when (assigns[id]?.stickPad) { StickPad.LEFT -> "controller left stick"; StickPad.RIGHT -> "controller right stick"; else -> if (assigns[id]?.stickArrows == true) "arrow keys" else "W A S D" }}"
            Kind.LOOK -> "${p.c.name}, drag moves the mouse"
            Kind.BUTTON -> {
                if (assigns[id]?.action == null) return "${p.c.name}, no action"
                val hold = when (assigns[id]?.hold) { Hold.TOGGLE -> ", toggle" ; Hold.REPEAT -> ", repeat"; else -> "" }
                val on = if (state?.isOn(id) == true) ", on" else ""
                "${p.c.name}, ${spokenAction(id)}$hold$on"
            }
        }
    }

    private val provider = object : AccessibilityNodeProvider() {
        override fun createAccessibilityNodeInfo(virtualViewId: Int): AccessibilityNodeInfo? {
            val host = this@GamePadView
            if (virtualViewId == HOST_VIEW_ID) {
                val info = AccessibilityNodeInfo.obtain(host)
                host.onInitializeAccessibilityNodeInfo(info)
                info.contentDescription = "Game controls"
                for (i in rects.indices) info.addChild(host, i)
                return info
            }
            val p = rects.getOrNull(virtualViewId) ?: return null
            val info = AccessibilityNodeInfo.obtain()
            info.setSource(host, virtualViewId)
            info.setParent(host)
            info.packageName = context.packageName
            info.className = "android.widget.Button"
            info.contentDescription = spokenFor(p)
            // Edit mode: every control can be selected, the stick and the look area too
            val clickable = editing || p.c.kind == Kind.BUTTON
            info.isClickable = clickable
            val sel = editing && selected != null && unitOf(p.c) == selected
            info.isSelected = sel
            info.isEnabled = true
            info.isFocusable = true
            info.isVisibleToUser = true
            info.isAccessibilityFocused = virtualViewId == a11yFocus
            val r = Rect(p.left.toInt(), p.top.toInt(), (p.left + p.w).toInt(), (p.top + p.h).toInt())
            info.setBoundsInParent(r)
            val loc = IntArray(2); host.getLocationOnScreen(loc)
            r.offset(loc[0], loc[1])
            info.setBoundsInScreen(r)
            info.addAction(if (virtualViewId == a11yFocus) AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS else AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            if (clickable) info.addAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (sel) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACT_LARGER, "Make larger"))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACT_SMALLER, "Make smaller"))
                if (!isGroup(unitOf(p.c))) info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACT_ASSIGN, "Assign"))
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACT_REMOVE, "Remove"))
            }
            return info
        }

        override fun performAction(virtualViewId: Int, action: Int, arguments: Bundle?): Boolean {
            val p = rects.getOrNull(virtualViewId) ?: return false
            when (action) {
                AccessibilityNodeInfo.ACTION_CLICK -> {
                    if (!editing && p.c.kind != Kind.BUTTON) return false
                    onTapControl(p.c); sendEvent(virtualViewId, AccessibilityEvent.TYPE_VIEW_CLICKED); return true
                }
                ACT_LARGER, ACT_SMALLER, ACT_ASSIGN, ACT_REMOVE -> {
                    if (!editing || unitOf(p.c) != selected) return false
                    onA11yAction(p.c, when (action) { ACT_LARGER -> "larger"; ACT_SMALLER -> "smaller"; ACT_ASSIGN -> "assign"; else -> "remove" })
                    // a size or a removal changes the nodes (their ids are places in [rects]): the screen reader reads the tree again
                    if (action != ACT_ASSIGN) a11yChanged()
                    return true
                }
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

    /** The nodes changed (a selection): the screen reader reads the tree again. */
    private fun a11yChanged() {
        if (context.getSystemService(AccessibilityManager::class.java)?.isEnabled != true) return
        val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
        e.setSource(this)
        e.packageName = context.packageName
        parent?.requestSendAccessibilityEvent(this, e)
    }

    /** A toggled button changed by a click: the screen reader hears its new state. */
    fun announceChanged() { if (a11yFocus >= 0) sendEvent(a11yFocus, AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) }

    private fun sendEvent(id: Int, type: Int) {
        if (context.getSystemService(AccessibilityManager::class.java)?.isEnabled != true) return
        val e = AccessibilityEvent.obtain(type)
        e.setSource(this, id)
        e.className = "android.widget.Button"
        e.packageName = context.packageName
        rects.getOrNull(id)?.let { e.contentDescription = spokenFor(it) }
        parent?.requestSendAccessibilityEvent(this, e)
    }

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider = provider

    companion object {
        /** The handle's touch box side (dp). */
        const val HANDLE_TOUCH_DP = 44f
        /** How long the hint line shows a message (such as "No room"). */
        const val HINT_MS = 4000L
        // TalkBack's custom actions on the selected control: resource ids (res/values/ids.xml), as Android asks of custom actions
        private val ACT_LARGER = R.id.pad_action_larger
        private val ACT_SMALLER = R.id.pad_action_smaller
        private val ACT_ASSIGN = R.id.pad_action_assign
        private val ACT_REMOVE = R.id.pad_action_remove

        /** A key's name on a control: a letter in capitals (Q, E). */
        fun keyName(code: Int): String = KeyLabels.label(code, false, false, false).let { capLetter(it) }

        /** The name a screen reader says for a key on a control: a single letter in capitals, as it is drawn ("Button, G"). */
        fun spokenKey(code: Int): String = capLetter(KeyLabels.spoken(code))

        private fun capLetter(s: String) = if (s.length == 1 && s[0].isLetter()) s.uppercase() else s
    }
}

/**
 * The handle at the top centre of the Game layout: 56 x 28 dp drawn with a chevron, a 56 x 44 dp touch target. A tap shows
 * the strip under it. A white ring inside a dark one keeps it at 3:1 on light and on dark panels.
 */
class PadHandle(ctx: Context) : View(ctx) {
    private val d = resources.displayMetrics.density
    private var t = Theme.tokens(ctx)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = android.graphics.Path()
    var onTap: () -> Unit = {}

    init {
        isClickable = true
        isFocusable = false
        contentDescription = "Show keyboard strip"
        setOnClickListener { Haptics.tick(this, Haptics.Kind.KEY); onTap() }
    }

    fun retheme(tokens: Theme.Tokens) { t = tokens; invalidate() }

    fun widthPx() = (PadMove.HANDLE_W_DP * d).toInt()
    fun heightPx() = (PadMove.HANDLE_SIZE_DP * d).toInt()

    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(widthPx(), heightPx())

    override fun onDraw(c: Canvas) {
        val w = PadMove.HANDLE_W_DP * d - 3 * d; val h = 28 * d - 3 * d
        val l = (width - w) / 2; val top = 2 * d + 1.5f * d
        val r = h / 2
        paint.style = Paint.Style.FILL
        paint.color = if (t.dark) 0xF2222125.toInt() else 0xF2EEF1F4.toInt()
        c.drawRoundRect(l, top, l + w, top + h, r, r, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.5f * d
        paint.color = 0xE6FFFFFF.toInt()
        c.drawRoundRect(l, top, l + w, top + h, r, r, paint)
        paint.strokeWidth = d
        paint.color = 0x99000000.toInt()
        c.drawRoundRect(l - d, top - d, l + w + d, top + h + d, r + d, r + d, paint)
        // the chevron, pointing down (the strip drops under it)
        val cx = width / 2f; val cy = top + h / 2
        path.rewind()
        path.moveTo(cx - 6 * d, cy - 2.5f * d); path.lineTo(cx, cy + 3.5f * d); path.lineTo(cx + 6 * d, cy - 2.5f * d)
        paint.color = if (t.dark) 0xFFE8EAED.toInt() else 0xFF1A2128.toInt()
        paint.strokeWidth = 2.2f * d
        paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
        c.drawPath(path, paint)
        paint.style = Paint.Style.FILL
    }
}
