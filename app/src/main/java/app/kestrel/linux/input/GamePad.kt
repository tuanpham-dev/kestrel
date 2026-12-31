package app.kestrel.linux.input

import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max

/** What a control is: the movement stick, a button, or the look area. */
enum class Kind { STICK, BUTTON, LOOK }

/** How a control is drawn and hit: the five shapes. */
enum class Shape { CIRCLE, RECT, PILL, SHOULDER_L, SHOULDER_R }

/**
 * What a button does: a key, two to four different keys pressed in order, a mouse button (evdev 272 left, 273 right, 274 middle), or a
 * button of the virtual controller ([app.kestrel.linux.pad.PadCode]).
 */
sealed class Action {
    data class Key(val code: Int) : Action()
    data class Combo(val codes: List<Int>) : Action()
    data class Mouse(val button: Int) : Action()
    data class Pad(val code: Int) : Action()
}

/** How a button holds its action. */
enum class Hold { HELD, TOGGLE, REPEAT }

/** Which side of the frame a control belongs to (the keyboard's [Anchor] has no centre, so the pad has its own). */
enum class PadAnchor { LEFT, RIGHT, CENTER }

/**
 * A control's place as fractions of the frame: [x], [y] its centre over the frame's width and height, [size] its height over the
 * frame's shorter side, [aspect] its width over its height. [PadGeometry.controls] hands them out already raised to the 44 dp minimum.
 */
data class Control(
    val id: String,
    val kind: Kind,
    val name: String,
    val x: Float,
    val y: Float,
    val size: Float,
    val anchor: PadAnchor,
    val aspect: Float = 1f,
    val shape: Shape = Shape.RECT,
    /** The id of the group (D-pad, button group, key row) the control belongs to, else null. */
    val group: String? = null,
)

/**
 * What a v1 text (`pc_kbd_pad`, before named layouts) saved of the places and hidden flags: [pos] is arrangement
 * ("tablet", "phone_land", "portrait") to control id to the centre as fractions of the frame; [hidden] holds ids. Only read, by
 * [GamePadStore.load] for the migration ([PadStore.migrate]).
 */
data class Placement(
    val pos: Map<String, Map<String, Pair<Float, Float>>> = emptyMap(),
    val hidden: Set<String> = emptySet(),
)

/** A rectangle in dp. */
data class PadBox(val l: Float, val t: Float, val r: Float, val b: Float) {
    /** Overlapping by more than [tol] dp on both axes: boxes that only touch are not overlapping. */
    fun overlaps(o: PadBox, tol: Float = 0.5f) = l < o.r - tol && o.l < r - tol && t < o.b - tol && o.t < b - tol
}

/** What a stick moves: four keys, or a stick of the virtual controller. */
enum class StickPad { NONE, LEFT, RIGHT }

/**
 * What a control is set to: [action] (null for the stick and the look area), [hold], the stick's keys ([stickArrows]) or, instead of
 * keys, the controller stick it is ([stickPad]), and the look speed.
 */
data class Assign(
    val action: Action? = null,
    val hold: Hold = Hold.HELD,
    val stickArrows: Boolean = false,
    val lookSpeed: Float = 1f,
    val stickPad: StickPad = StickPad.NONE,
) {
    /** It sends to the virtual controller. */
    val usesPad: Boolean get() = action is Action.Pad || stickPad != StickPad.NONE
}

/** The default arrangements (tablet, phone landscape, portrait) and the 44 dp minimum. */
object GamePadLayout {
    const val MIN_DP = 44f
    /** Every default control keeps this far (dp) inside the frame's edges (on frames of at least 480 x 320 dp). */
    const val EDGE_DP = 8f
    /**
     * On the tablet the bottom row (Select, Start, Combination) ends this far (dp) above the frame's edge: clear of XFCE's bottom panel
     * (its dock spans 1729 to 1806 of 1848 px on the Tab S9 Ultra at 1.75 px/dp, so its top is 68 dp up) with an 8 dp gap.
     */
    const val TABLET_DOCK_DP = 76f
    private const val PHONE_SCALE = 0.62f
    /** The tablet arrangement's frame at full scale: the default per-app window on the tablet (1280 x 960 px at 1.75). */
    internal const val TABLET_MIN_W = 731f
    internal const val TABLET_MIN_H = 549f
    internal const val PORTRAIT_W = 390f
    internal const val PORTRAIT_H = 844f

    /** Ids in drawing and saving order. */
    val IDS = listOf(
        "stick", "dpad_up", "dpad_right", "dpad_down", "dpad_left", "a", "b", "x", "y",
        "l1", "l2", "r1", "r2", "select", "start", "combo", "look",
    )

    /** The controls only the Game controller layout has ([PadDocs.controller]), at [extras]' places; it has no look area and no combination. */
    val EXTRA_IDS = listOf("rstick", "l3", "r3")

    fun kindOf(id: String): Kind? = when (id) {
        "stick" -> Kind.STICK
        "look" -> Kind.LOOK
        "rstick" -> Kind.STICK
        in IDS, in EXTRA_IDS -> Kind.BUTTON
        else -> null
    }

    // Builds the controls from the arrangement's measures (dp, centre x/y, width, height) on a frame of [fw] by [fh] dp.
    private class Builder(val fw: Float, val fh: Float) {
        val out = mutableListOf<Control>()
        /** The boxes placed so far (dp), the look area's apart. */
        val boxes = mutableListOf<PadBox>()
        var lookBox: PadBox? = null
        fun add(id: String, name: String, cx: Float, cy: Float, w: Float, h: Float, anchor: PadAnchor) {
            out += Control(id, GamePadLayout.kindOf(id)!!, name, cx / fw, cy / fh, h / minOf(fw, fh), anchor, w / h)
            val box = PadBox(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
            if (id == "look") lookBox = box else boxes += box
        }

        /**
         * Adds a control at ([cx], [cy]) if it is free there, else at the nearest free place (rings of 4 dp around it) below [top]
         * and inside the frame, [gap] dp clear of every control placed before: first also clear of the look area, then over it
         * (buttons may lie over the look area). On a frame with room (the arrangement's own) the place is the arrangement's.
         */
        /** Whether a [w] x [h] box at ([x], [y]) is where [addFree] would take it as it is (inside, below [top], [gap] clear, off the look area). */
        fun isFree(x: Float, y: Float, w: Float, h: Float, top: Float, gap: Float): Boolean {
            if (x - w / 2 < EDGE_DP || x + w / 2 > fw - EDGE_DP || y - h / 2 < top || y + h / 2 > fh - EDGE_DP) return false
            val b = PadBox(x - w / 2 - gap, y - h / 2 - gap, x + w / 2 + gap, y + h / 2 + gap)
            return boxes.none { it.overlaps(b) } && lookBox?.overlaps(PadBox(x - w / 2, y - h / 2, x + w / 2, y + h / 2)) != true
        }

        fun addFree(id: String, name: String, cx: Float, cy: Float, w: Float, h: Float, anchor: PadAnchor, top: Float, gap: Float) {
            fun free(x: Float, y: Float, look: Boolean): Boolean {
                if (x - w / 2 < EDGE_DP || x + w / 2 > fw - EDGE_DP || y - h / 2 < top || y + h / 2 > fh - EDGE_DP) return false
                val b = PadBox(x - w / 2 - gap, y - h / 2 - gap, x + w / 2 + gap, y + h / 2 + gap)
                return boxes.none { it.overlaps(b) } && !(look && lookBox?.overlaps(PadBox(x - w / 2, y - h / 2, x + w / 2, y + h / 2)) == true)
            }
            val step = 4f
            val rings = (max(fw, fh) / step).toInt() + 1
            for (look in listOf(true, false)) {
                for (n in 0..rings) {
                    val r = n * step
                    // the ring at distance r (Chebyshev), its points nearest to the start first
                    val pts = ArrayList<Pair<Float, Float>>()
                    if (n == 0) pts += cx to cy
                    else for (i in -n..n) {
                        val o = i * step
                        pts += (cx + o) to (cy + r); pts += (cx + o) to (cy - r)
                        if (i != -n && i != n) { pts += (cx + r) to (cy + o); pts += (cx - r) to (cy + o) }
                    }
                    pts.sortBy { (x, y) -> (x - cx) * (x - cx) + (y - cy) * (y - cy) }
                    for ((x, y) in pts) if (free(x, y, look)) { add(id, name, x, y, w, h, anchor); return }
                }
            }
            add(id, name, cx, cy, w, h, anchor)
        }
    }

    // The landscape arrangement: [s] is its scale (1 on the tablet, less on a tablet frame under 731 x 549 dp, 0.62 on the phone); sizes below 44 dp
    // are raised and the clusters' pitch with them. [tablet]: the strip is the tablet's.
    private fun board(fw: Float, fh: Float, s: Float, tablet: Boolean): List<Control> {
        val b = Builder(fw, fh)
        fun d(n: Float) = n * s
        val pillW = d(120f); val pillH = max(d(52f), MIN_DP)
        val stickRow = max(d(62f), pillH + 4f)
        // the shoulder row starts below the dropped-down strip (the strip is 24 dp from the top; the phone's is a little lower)
        val top = max(d(70f), PadMove.STRIP_TOP + PadMove.stripHeight(tablet)) + pillH / 2
        b.add("l2", "L2", d(40f) + pillW / 2, top, pillW, pillH, PadAnchor.LEFT)
        b.add("l1", "L1", d(40f) + pillW / 2, top + stickRow, pillW, pillH, PadAnchor.LEFT)
        b.add("r2", "R2", fw - d(40f) - pillW / 2, top, pillW, pillH, PadAnchor.RIGHT)
        b.add("r1", "R1", fw - d(40f) - pillW / 2, top + stickRow, pillW, pillH, PadAnchor.RIGHT)
        val stick = d(200f)
        // the stick sits below L1 even on a short frame
        val stickBottom = minOf(d(190f), fh - (top + stickRow + pillH / 2 + 4f) - stick).coerceAtLeast(EDGE_DP)
        b.add("stick", "Movement stick", d(70f) + stick / 2, fh - stickBottom - stick / 2, stick, stick, PadAnchor.LEFT)
        val dp = max(d(50f), MIN_DP); val dpPitch = max(d(50f), MIN_DP + 2f)
        val dcx = max(d(300f) + d(150f) / 2, d(70f) + stick + dpPitch + dp / 2) // right of the stick even where the shoulder row pushed it down
        // the cluster's lowest button keeps the edge margin (on a phone the 44 dp floor and its pitch reach below the arrangement's 40 dp)
        val dcy = minOf(fh - d(40f) - d(150f) / 2, fh - EDGE_DP - dpPitch - dp / 2)
        b.add("dpad_up", "D-pad up", dcx, dcy - dpPitch, dp, dp, PadAnchor.LEFT)
        b.add("dpad_left", "D-pad left", dcx - dpPitch, dcy, dp, dp, PadAnchor.LEFT)
        b.add("dpad_right", "D-pad right", dcx + dpPitch, dcy, dp, dp, PadAnchor.LEFT)
        b.add("dpad_down", "D-pad down", dcx, dcy + dpPitch, dp, dp, PadAnchor.LEFT)
        val rd = max(d(72f), MIN_DP); val rPitch = max(d(74f), rd + 2f)
        val acx = minOf(fw - d(80f) - d(220f) / 2, fw - EDGE_DP - rPitch - rd / 2)
        // below R1 on a short frame, but never closer to the bottom than the edge margin
        val acy = minOf(max(fh - d(170f) - d(220f) / 2, top + stickRow + pillH / 2 + 4f + rPitch + rd / 2), fh - EDGE_DP - rPitch - rd / 2)
        b.add("y", "Y", acx, acy - rPitch, rd, rd, PadAnchor.RIGHT)
        b.add("x", "X", acx - rPitch, acy, rd, rd, PadAnchor.RIGHT)
        b.add("b", "B", acx + rPitch, acy, rd, rd, PadAnchor.RIGHT)
        b.add("a", "A", acx, acy + rPitch, rd, rd, PadAnchor.RIGHT)
        // The look area may lie under buttons (they are hit first), so on a narrow frame (a per-app window) it would sit under the
        // stick and could not be reached: it gives way to the stick (left edge), the face buttons (right edge) and the D-pad (bottom).
        val gap = d(12f)
        var look = PadBox(fw - d(340f) - d(260f), d(210f), fw - d(340f), d(410f))
        val stickBox = PadBox(d(70f), fh - stickBottom - stick, d(70f) + stick, fh - stickBottom)
        if (look.overlaps(stickBox)) look = look.copy(l = stickBox.r + gap)
        val faceL = acx - rPitch - rd / 2
        if (look.r > faceL - gap && look.t < acy + rPitch + rd / 2 && acy - rPitch - rd / 2 < look.b) look = look.copy(r = faceL - gap)
        val dpadBox = PadBox(dcx - dpPitch - dp / 2, dcy - dpPitch - dp / 2, dcx + dpPitch + dp / 2, dcy + dpPitch + dp / 2)
        if (look.overlaps(dpadBox)) look = look.copy(b = dpadBox.t - gap)
        val lookW = max(look.r - look.l, MIN_DP); val lookH = max(look.b - look.t, MIN_DP)
        b.add("look", "Look area", look.l + lookW / 2, look.t + lookH / 2, lookW, lookH, PadAnchor.RIGHT)
        val sw = max(d(80f), MIN_DP); val sh = max(d(40f), MIN_DP)
        val half = max(d(56f), sw / 2 + 4f)
        // the bottom row: at the arrangement's places where they are free; on a narrow frame (a per-app window) the nearest free place,
        // clear of the D-pad, the face buttons and each other
        val rowTop = PadMove.STRIP_TOP + PadMove.stripHeight(tablet)
        val rowGap = 8f
        // on the tablet the bottom row keeps clear of the Linux desktop's bottom panel (XFCE's dock, measured on the tablet) where
        // that place is free; on a frame too small for it (a per-app window) it keeps the arrangement's
        val low = fh - max(d(24f), EDGE_DP) - sh / 2
        val raised = fh - TABLET_DOCK_DP - sh / 2
        val by = if (tablet && b.isFree(fw / 2 - half, raised, sw, sh, rowTop, rowGap) && b.isFree(fw / 2 + half, raised, sw, sh, rowTop, rowGap)) raised else low
        b.addFree("select", "Select", fw / 2 - half, by, sw, sh, PadAnchor.CENTER, rowTop, rowGap)
        b.addFree("start", "Start", fw / 2 + half, by, sw, sh, PadAnchor.CENTER, rowTop, rowGap)
        val cw = max(d(96f), MIN_DP); val ch = max(d(52f), MIN_DP)
        val comboX = fw - d(330f) - cw / 2
        val comboRaised = fh - max(d(40f), TABLET_DOCK_DP) - ch / 2
        val comboY = if (tablet && b.isFree(comboX, comboRaised, cw, ch, rowTop, rowGap)) comboRaised else fh - d(40f) - ch / 2
        b.addFree("combo", "Combination", comboX, comboY, cw, ch, PadAnchor.RIGHT, rowTop, rowGap)
        return b.out
    }

    // Portrait, in the same spirit: shoulders on top, the look area at the right, stick and D-pad at the left, buttons at the right.
    private fun portrait(): List<Control> {
        val b = Builder(PORTRAIT_W, PORTRAIT_H)
        b.add("l2", "L2", 60f, 120f, 80f, 48f, PadAnchor.LEFT)
        b.add("l1", "L1", 60f, 176f, 80f, 48f, PadAnchor.LEFT)
        b.add("r2", "R2", 330f, 120f, 80f, 48f, PadAnchor.RIGHT)
        b.add("r1", "R1", 330f, 176f, 80f, 48f, PadAnchor.RIGHT)
        b.add("look", "Look area", 250f, 380f, 200f, 200f, PadAnchor.RIGHT)
        b.add("dpad_up", "D-pad up", 95f, 462f, 46f, 46f, PadAnchor.LEFT)
        b.add("dpad_left", "D-pad left", 45f, 512f, 46f, 46f, PadAnchor.LEFT)
        b.add("dpad_right", "D-pad right", 145f, 512f, 46f, 46f, PadAnchor.LEFT)
        b.add("dpad_down", "D-pad down", 95f, 562f, 46f, 46f, PadAnchor.LEFT)
        b.add("stick", "Movement stick", 95f, 690f, 140f, 140f, PadAnchor.LEFT)
        b.add("y", "Y", 290f, 590f, 56f, 56f, PadAnchor.RIGHT)
        b.add("x", "X", 232f, 648f, 56f, 56f, PadAnchor.RIGHT)
        b.add("b", "B", 348f, 648f, 56f, 56f, PadAnchor.RIGHT)
        b.add("a", "A", 290f, 706f, 56f, 56f, PadAnchor.RIGHT)
        b.add("select", "Select", 150f, 800f, 70f, 44f, PadAnchor.CENTER)
        b.add("start", "Start", 235f, 800f, 70f, 44f, PadAnchor.CENTER)
        b.add("combo", "Combination", 335f, 800f, 80f, 44f, PadAnchor.RIGHT)
        return b.out
    }

    val ARRANGEMENTS = listOf("tablet", "phone_land", "portrait")

    /** Which arrangement a frame uses: portrait when taller than wide, else the tablet arrangement on a tablet display, else the phone landscape one. */
    fun arrangement(tablet: Boolean, wDp: Int, hDp: Int): String = if (hDp > wDp) "portrait" else if (tablet) "tablet" else "phone_land"

    /** The scale the arrangement's measures take on a frame (dp per arrangement dp): what [defaults] applies, for sizes of added controls. */
    internal fun scaleOf(arr: String, wDp: Int, hDp: Int): Float = when (arr) {
        "portrait" -> minOf(wDp / PORTRAIT_W, hDp / PORTRAIT_H)
        "tablet" -> minOf(1f, wDp / TABLET_MIN_W, hDp / TABLET_MIN_H).coerceAtLeast(PHONE_SCALE)
        else -> PHONE_SCALE
    }

    // The default places of an arrangement on a frame of [wDp] by [hDp], every size at least 44 dp.
    internal fun defaults(arr: String, wDp: Int, hDp: Int): List<Control> {
        val base = when (arr) {
            "portrait" -> portrait()
            // a tablet frame smaller than the default per-app window (731 x 549 dp) takes the arrangement scaled down, at most to the phone's scale
            "tablet" -> board(wDp.toFloat(), hDp.toFloat(), minOf(1f, wDp / TABLET_MIN_W, hDp / TABLET_MIN_H).coerceAtLeast(PHONE_SCALE), true)
            else -> board(wDp.toFloat(), hDp.toFloat(), PHONE_SCALE, false)
        }
        val short = minOf(wDp, hDp).toFloat()
        // the portrait one is measured on 390 x 844 dp: its sizes follow the frame, its places are fractions
        val k = if (arr == "portrait") minOf(wDp / PORTRAIT_W, hDp / PORTRAIT_H) * PORTRAIT_W / short else 1f
        return base.map { c ->
            val h0 = c.size * short * k; val w0 = h0 * c.aspect
            val h = max(h0, MIN_DP); val w = max(w0, MIN_DP)
            // the portrait arrangement's places are fractions, so a box the 44 dp floor made larger is kept the edge margin inside
            val (x, y) = if (arr == "portrait") inside(c.x * wDp, c.y * hDp, w, h, wDp, hDp) else c.x to c.y
            c.copy(x = x, y = y, size = h / short, aspect = w / h)
        }
    }

    /**
     * The places of [EXTRA_IDS] among the default controls: the right stick between the D-pad and the face buttons (in portrait where
     * the look area is), L3 and R3 above the D-pad and the right stick, each at the nearest place free of the others.
     */
    internal fun extras(arr: String, wDp: Int, hDp: Int, tablet: Boolean): List<Control> {
        val b = Builder(wDp.toFloat(), hDp.toFloat())
        val box = HashMap<String, PadBox>()
        for (c in defaults(arr, wDp, hDp)) if (c.id != "combo") PadMove.rect(c, wDp, hDp).let { box[c.id] = it; if (c.id != "look") b.boxes += it }
        val s = scaleOf(arr, wDp, hDp)
        val top = PadMove.STRIP_TOP + PadMove.stripHeight(tablet)
        val gap = 8f
        val dUp = box.getValue("dpad_up"); val dRight = box.getValue("dpad_right"); val x = box.getValue("x"); val look = box.getValue("look")
        val size = max(if (arr == "portrait") 130f * s else 160f * s, 88f)
        val small = max((if (arr == "portrait") 46f else 52f) * s, MIN_DP)
        val cx = if (arr == "portrait") (look.l + look.r) / 2 else x.l - gap * 2 - size / 2
        val cy = if (arr == "portrait") (look.t + look.b) / 2 else (dRight.t + dRight.b) / 2
        b.addFree("rstick", "Right stick", cx, cy, size, size, PadAnchor.RIGHT, top, gap)
        val r = b.boxes.last()
        b.addFree("l3", "L3", (dUp.l + dUp.r) / 2, dUp.t - gap - small / 2, small, small, PadAnchor.LEFT, top, gap)
        b.addFree("r3", "R3", (r.l + r.r) / 2, r.t - gap - small / 2, small, small, PadAnchor.RIGHT, top, gap)
        return b.out
    }

    // The centre nearest ([cx], [cy]) dp that keeps a [w] by [h] box EDGE_DP inside the frame (as fractions); on an axis the frame is
    // too small for (a tiny per-app window, below 480 x 320 dp) the arrangement's place stays.
    private fun inside(cx: Float, cy: Float, w: Float, h: Float, wDp: Int, hDp: Int): Pair<Float, Float> {
        val lx = EDGE_DP + w / 2; val hx = wDp - EDGE_DP - w / 2
        val ly = EDGE_DP + h / 2; val hy = hDp - EDGE_DP - h / 2
        val x = if (lx <= hx) cx.coerceIn(lx, hx) else cx
        val y = if (ly <= hy) cy.coerceIn(ly, hy) else cy
        return x / wDp to y / hDp
    }
}

/** Geometry for moving controls in Edit mode, in dp on a frame of [wDp] by [hDp]; places are centre fractions. */
object PadMove {
    /** The strip handle's touch box (56 x 44 dp at the top centre). */
    fun handleBox(wDp: Int) = PadBox(wDp / 2f - HANDLE_W_DP / 2, 0f, wDp / 2f + HANDLE_W_DP / 2, HANDLE_SIZE_DP)

    /** The strip handle's touch height (44 dp) and width (the drawn 56 dp): one constant for the view and the box. */
    const val HANDLE_SIZE_DP = 44f
    const val HANDLE_W_DP = 56f

    /** The dropped-down strip sits this far (dp) from the top of the frame. */
    const val STRIP_TOP = 24f

    /** The strip's height in dp (what `PcStrip.heightPx` gives): 44 + 8 on a tablet, 44 + 6 on a phone. */
    fun stripHeight(tablet: Boolean) = if (tablet) 52f else 50f

    /** The dropped-down strip's box in dp, as a control may never lie on it. */
    fun stripBox(wDp: Int, tablet: Boolean) = PadBox(0f, STRIP_TOP, wDp.toFloat(), STRIP_TOP + stripHeight(tablet))

    /** [c]'s bounding box with its centre at ([x], [y]) (default: where it is). */
    fun rect(c: Control, wDp: Int, hDp: Int, x: Float = c.x, y: Float = c.y): PadBox {
        val h = c.size * minOf(wDp, hDp); val w = h * c.aspect
        val cx = x * wDp; val cy = y * hDp
        return PadBox(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2)
    }

    /** The centre nearest ([x], [y]) that keeps the whole box inside the frame. */
    fun clamp(c: Control, x: Float, y: Float, wDp: Int, hDp: Int): Pair<Float, Float> {
        val b = rect(c, wDp, hDp, 0.5f, 0.5f)
        val hw = (b.r - b.l) / 2; val hh = (b.b - b.t) / 2
        val cx = (x * wDp).coerceIn(hw, max(hw, wDp - hw))
        val cy = (y * hDp).coerceIn(hh, max(hh, hDp - hh))
        return cx / wDp to cy / hDp
    }
}

/**
 * The defaults and the reading of the v1 text (`pc_kbd_pad`: one line per control, `id|type|codes|hold|extra`, after a `v1`
 * line, plus `@pos` and `@hide` lines), which only the migration to named layouts uses ([PadStore.migrate]); nothing writes it now.
 */
object GamePadStore {
    const val PREF = "pc_kbd_pad"
    private const val VERSION = "v1"

    private const val W = 17; private const val A = 30; private const val S = 31; private const val D = 32

    val DEFAULTS: Map<String, Assign> = linkedMapOf(
        "stick" to Assign(),
        "dpad_up" to Assign(Action.Key(2)),
        "dpad_left" to Assign(Action.Key(3)),
        "dpad_right" to Assign(Action.Key(4)),
        "dpad_down" to Assign(Action.Key(5)),
        "a" to Assign(Action.Key(PcLayouts.SPACE)),
        "b" to Assign(Action.Key(PcLayouts.CTRL)),
        "x" to Assign(Action.Key(33)),
        "y" to Assign(Action.Key(19)),
        "l1" to Assign(Action.Key(PcLayouts.SHIFT)),
        "l2" to Assign(Action.Key(16)),
        "r1" to Assign(Action.Key(18)),
        "r2" to Assign(Action.Mouse(272)),
        "select" to Assign(Action.Key(PcLayouts.TAB)),
        "start" to Assign(Action.Key(PcLayouts.ESC)),
        "combo" to Assign(Action.Combo(listOf(PcLayouts.CTRL, S))),
        "look" to Assign(),
    )

    /** The keys of the stick's two variants: up, down, left, right. */
    val WASD = listOf(W, S, A, D)
    val ARROWS = listOf(PcLayouts.UP, PcLayouts.DOWN, PcLayouts.LEFT, PcLayouts.RIGHT)

    /** The evdev codes of the Full layout's keys, base and Fn layers: what the sheet can offer and what loading accepts. */
    val PICKABLE: Set<Int> by lazy {
        val out = HashSet<Int>()
        for (b in PcLayouts.TABLET_NAV.blocks) for (r in b.rows) for (k in r) {
            if ((k.role == Role.KEY || k.role == Role.MODIFIER) && k.code > 0) out += k.code
            k.fn?.let { out += it.code }
        }
        out
    }

    /** The result of [load]: the map, and whether the text came from a newer version (the map is then [DEFAULTS]). */
    class Loaded(val map: Map<String, Assign>, val foreign: Boolean, val placement: Placement = Placement())

    /** What the sheet's segmented control chose: keys (one key or a combination) or a mouse button. */
    enum class Pick { KEYS, MOUSE }

    private val SPEEDS = listOf(0.5f, 1f, 2f)

    fun load(text: String?): Loaded {
        if (text.isNullOrBlank()) return Loaded(DEFAULTS, false)
        val lines = text.lines()
        if (lines.first().trim() != VERSION) return Loaded(DEFAULTS, true)
        val map = LinkedHashMap(DEFAULTS)
        for (line in lines.drop(1)) {
            val (id, a) = parse(line) ?: continue
            map[id] = a
        }
        return Loaded(map, false, parsePlacement(lines.drop(1)))
    }

    // The additive `@pos|arrangement|id|x|y` and `@hide|id` lines; a line that does not read is skipped. Older builds skip them as unreadable assignments.
    private fun parsePlacement(lines: List<String>): Placement {
        val pos = LinkedHashMap<String, LinkedHashMap<String, Pair<Float, Float>>>()
        val hidden = LinkedHashSet<String>()
        for (line in lines) {
            val f = line.trim().split("|")
            when (f[0]) {
                "@pos" -> {
                    if (f.size != 5 || f[1] !in GamePadLayout.ARRANGEMENTS || f[2] !in GamePadLayout.IDS) continue
                    val x = f[3].toFloatOrNull()?.takeIf { it in 0f..1f } ?: continue
                    val y = f[4].toFloatOrNull()?.takeIf { it in 0f..1f } ?: continue
                    pos.getOrPut(f[1]) { LinkedHashMap() }[f[2]] = x to y
                }
                "@hide" -> if (f.size == 2 && f[1] in GamePadLayout.IDS) hidden += f[1]
            }
        }
        return Placement(pos, hidden)
    }

    private fun parse(line: String): Pair<String, Assign>? {
        val f = line.trim().split("|")
        if (f.size < 5) return null
        val id = f[0]
        val kind = GamePadLayout.kindOf(id) ?: return null
        val codes = if (f[2].isEmpty()) emptyList() else f[2].split(",").map { it.trim().toIntOrNull() ?: return null }
        val hold = when (f[3]) { "held" -> Hold.HELD; "toggle" -> Hold.TOGGLE; "repeat" -> Hold.REPEAT; else -> return null }
        return when (kind) {
            Kind.STICK -> {
                if (f[1] != "stick" || codes.isNotEmpty() || hold != Hold.HELD) return null
                val arrows = when (f[4]) { "wasd" -> false; "arrows" -> true; else -> return null }
                id to Assign(stickArrows = arrows)
            }
            Kind.LOOK -> {
                if (f[1] != "look" || codes.isNotEmpty() || hold != Hold.HELD) return null
                val speed = f[4].toFloatOrNull()?.takeIf { it in SPEEDS } ?: return null
                id to Assign(lookSpeed = speed)
            }
            Kind.BUTTON -> {
                val action = when (f[1]) {
                    "key" -> codes.singleOrNull()?.takeIf { it in PICKABLE }?.let { Action.Key(it) }
                    "combo" -> codes.takeIf { it.size in 2..4 && it.distinct().size == it.size && it.all { c -> c in PICKABLE } }
                        ?.let { Action.Combo(it) }
                    "mouse" -> codes.singleOrNull()?.takeIf { it in 272..274 }?.let { Action.Mouse(it) }
                    else -> null
                } ?: return null
                id to Assign(action, hold)
            }
        }
    }

    /** The action a sheet's selection makes, or null (keep the previous one): one key is a [Action.Key], two to four a [Action.Combo]. */
    fun complete(kind: Pick, codes: List<Int>): Action? {
        val c = codes.distinct()
        if (c.any { it !in PICKABLE && kind == Pick.KEYS }) return null
        return when (kind) {
            Pick.KEYS -> when (c.size) { 1 -> Action.Key(c[0]); 2, 3, 4 -> Action.Combo(c); else -> null }
            Pick.MOUSE -> c.singleOrNull()?.takeIf { it in 272..274 }?.let { Action.Mouse(it) }
        }
    }
}

/**
 * The gamepad's touch logic: pointers on controls become key, mouse-button and motion [Effect]s. Pure, so
 * the view only feeds it touches. [tapSlopPx] is the look area's tap slop (8 dp), [slopPx] the Edit mode long-press slop (12 dp).
 * [assigns] is what the controls are set to; the view replaces it after a reload and calls [releaseAll] first.
 *
 * A [Effect.Tick] (haptic) goes out when a button is touched and when the stick enters a new direction. [Effect.Repaint] goes out
 * whenever something drawn changed (a button's pressed or toggled state, the stick's direction, Edit mode's touches).
 */
class GamePadState(
    private val tapSlopPx: Float = 8f,
    private val slopPx: Float = 12f,
    private val out: (Effect) -> Unit,
) {
    sealed class Effect {
        data class KeyDown(val code: Int) : Effect()
        data class KeyUp(val code: Int) : Effect()
        data class ButtonDown(val button: Int) : Effect()
        data class ButtonUp(val button: Int) : Effect()
        data class PadButton(val code: Int, val down: Boolean) : Effect()
        /** The controller's stick, [x] and [y] in -1..1 (right and down positive). */
        data class PadStick(val right: Boolean, val x: Float, val y: Float) : Effect()
        data class Motion(val dx: Float, val dy: Float) : Effect()
        data class Tap(val x: Float, val y: Float) : Effect()
        object Repaint : Effect() { override fun toString() = "Repaint" }
        object Tick : Effect() { override fun toString() = "Tick" }
    }

    var assigns: Map<String, Assign> = GamePadStore.DEFAULTS

    /** In Edit mode touches only repaint; turning it on releases everything. */
    var editing: Boolean = false
        set(v) {
            // both ways: a pointer put down in Edit mode holds no keys, but must not outlive it as a play pointer
            if (v != field) releaseAll()
            field = v
        }

    private class Rep(val action: Action, var phaseStart: Long, var isDown: Boolean)

    private class Ptr(
        val id: String,
        val kind: Kind,
        val x0: Float,
        val y0: Float,
        val t0: Long,
    ) {
        var held: Action? = null          // BUTTON + HELD
        var rep: Rep? = null              // BUTTON + REPEAT
        var cx = 0f; var cy = 0f; var radius = 1f
        var stickKeys: List<Int> = emptyList()
        var stickPad = StickPad.NONE
        var sector = -1
        var speed = 1f
        var lastX = x0; var lastY = y0
        var moved = false
        var left = false                  // left the long-press slop in Edit mode
    }

    private val ptrs = HashMap<Int, Ptr>()
    private val keyCount = HashMap<Int, Int>()
    private val buttonCount = HashMap<Int, Int>()
    private val padCount = HashMap<Int, Int>()
    private val toggled = LinkedHashMap<String, Action>()

    fun isOn(id: String) = toggled.containsKey(id)

    /** True while a finger rests on the control (for drawing it pressed). */
    fun isTouched(id: String) = ptrs.values.any { it.id == id }

    /** True while a Repeat button is held, so the view runs [repeatTick]. */
    fun hasRepeat() = ptrs.values.any { it.rep != null }

    private fun press(a: Action) {
        when (a) {
            is Action.Key -> pressKey(a.code)
            is Action.Combo -> a.codes.forEach { pressKey(it) }
            is Action.Mouse -> if (buttonCount.merge(a.button, 1, Int::plus) == 1) out(Effect.ButtonDown(a.button))
            is Action.Pad -> if (padCount.merge(a.code, 1, Int::plus) == 1) out(Effect.PadButton(a.code, true))
        }
    }

    private fun release(a: Action) {
        when (a) {
            is Action.Key -> releaseKey(a.code)
            is Action.Combo -> a.codes.asReversed().forEach { releaseKey(it) }
            is Action.Mouse -> {
                val n = (buttonCount[a.button] ?: 0) - 1
                if (n <= 0) { buttonCount.remove(a.button); if (n == 0) out(Effect.ButtonUp(a.button)) } else buttonCount[a.button] = n
            }
            is Action.Pad -> {
                val n = (padCount[a.code] ?: 0) - 1
                if (n <= 0) { padCount.remove(a.code); if (n == 0) out(Effect.PadButton(a.code, false)) } else padCount[a.code] = n
            }
        }
    }

    private fun pressKey(code: Int) {
        if (keyCount.merge(code, 1, Int::plus) == 1) out(Effect.KeyDown(code))
    }

    private fun releaseKey(code: Int) {
        val n = (keyCount[code] ?: return) - 1
        if (n <= 0) { keyCount.remove(code); out(Effect.KeyUp(code)) } else keyCount[code] = n
    }

    /**
     * A pointer lands on [control] at ([x], [y]). For the stick, ([cx], [cy]) and [radius] are its centre and radius in the same
     * units; a pointer that already owns something lets it go first.
     */
    fun down(pointer: Int, control: Control, x: Float, y: Float, now: Long, cx: Float = x, cy: Float = y, radius: Float = 1f) {
        if (ptrs.containsKey(pointer)) cancel(pointer)
        val p = Ptr(control.id, control.kind, x, y, now)
        ptrs[pointer] = p
        if (editing) { out(Effect.Repaint); return }
        val a = assigns[control.id] ?: GamePadStore.DEFAULTS[control.id] ?: Assign()
        when (control.kind) {
            Kind.BUTTON -> {
                out(Effect.Tick)
                val act = a.action
                if (act != null) when (a.hold) {
                    Hold.HELD -> { p.held = act; press(act) }
                    Hold.TOGGLE -> {
                        val on = toggled.remove(control.id)
                        if (on != null) release(on) else { toggled[control.id] = act; press(act) }
                    }
                    Hold.REPEAT -> { p.rep = Rep(act, now, true); press(act) }
                }
                out(Effect.Repaint)
            }
            Kind.STICK -> {
                p.cx = cx; p.cy = cy; p.radius = max(radius, 1f)
                p.stickKeys = if (a.stickArrows) GamePadStore.ARROWS else GamePadStore.WASD
                p.stickPad = a.stickPad
                if (a.stickPad != StickPad.NONE) out(Effect.Tick)
                stickTo(p, x, y)
            }
            Kind.LOOK -> p.speed = a.lookSpeed
        }
    }

    fun move(pointer: Int, x: Float, y: Float, now: Long) {
        val p = ptrs[pointer] ?: return
        if (editing) {
            if (!p.left && hypot(x - p.x0, y - p.y0) > slopPx) p.left = true
            return
        }
        when (p.kind) {
            Kind.STICK -> stickTo(p, x, y)
            Kind.LOOK -> {
                if (!p.moved && hypot(x - p.x0, y - p.y0) > tapSlopPx) p.moved = true
                if (p.moved) {
                    out(Effect.Motion((x - p.lastX) * p.speed, (y - p.lastY) * p.speed))
                    p.lastX = x; p.lastY = y
                }
            }
            Kind.BUTTON -> {}
        }
    }

    fun up(pointer: Int, now: Long) {
        val p = ptrs.remove(pointer) ?: return
        if (editing) { out(Effect.Repaint); return }
        if (p.kind == Kind.LOOK && !p.moved && now - p.t0 < TAP_MS) out(Effect.Tap(p.x0, p.y0))
        letGo(p)
    }

    /** The pointer is gone without a lift (a cancelled gesture): everything it holds is released, a look touch is not a tap. */
    fun cancel(pointer: Int) {
        val p = ptrs.remove(pointer) ?: return
        if (editing) { out(Effect.Repaint); return }
        letGo(p)
    }

    // Lets go of what the pointer held; toggled buttons stay on.
    private fun letGo(p: Ptr) {
        when (p.kind) {
            Kind.BUTTON -> {
                p.held?.let { release(it) }
                p.rep?.let { if (it.isDown) release(it.action) }
                if (p.held != null || p.rep != null) out(Effect.Repaint)
            }
            Kind.STICK -> {
                val changed = p.sector != -1
                for (c in keysOf(p, p.sector).asReversed()) releaseKey(c)
                p.sector = -1
                centre(p)
                if (changed) out(Effect.Repaint)
            }
            Kind.LOOK -> {}
        }
    }

    /** Every [REPEAT_MS] while [hasRepeat]: a held Repeat button goes down, then up, then down again (ten presses a second). */
    fun repeatTick(now: Long) {
        for (p in ptrs.values) {
            val r = p.rep ?: continue
            if (now - r.phaseStart < REPEAT_MS - 10) continue
            r.phaseStart = now
            if (r.isDown) { r.isDown = false; release(r.action) } else { r.isDown = true; press(r.action) }
        }
    }

    /** Lets go of everything: stick keys, held, toggled and repeating buttons. */
    fun releaseAll() {
        val had = ptrs.isNotEmpty() || toggled.isNotEmpty()
        val all = ptrs.values.toList()
        ptrs.clear()
        for (p in all) when (p.kind) {
            Kind.BUTTON -> { p.held?.let { release(it) }; p.rep?.let { if (it.isDown) release(it.action) } }
            Kind.STICK -> { for (c in activeKeys(p).asReversed()) releaseKey(c); p.sector = -1; centre(p) }
            Kind.LOOK -> {}
        }
        for (a in toggled.values.toList()) release(a)
        toggled.clear()
        // anything still counted (a shared key whose owner was already gone) must not stay down
        for (c in keyCount.keys.sorted()) out(Effect.KeyUp(c))
        for (b in buttonCount.keys.sorted()) out(Effect.ButtonUp(b))
        for (b in padCount.keys.sorted()) out(Effect.PadButton(b, false))
        keyCount.clear(); buttonCount.clear(); padCount.clear()
        if (had) out(Effect.Repaint)
    }

    /** In Edit mode: the pointer has moved beyond the slop from where it landed (it drags rather than long-presses). */
    fun hasLeft(pointer: Int): Boolean = ptrs[pointer]?.left == true

    /** In Edit mode: the id of the control a pointer has rested on for 450 ms without leaving the slop, else null (a query). */
    fun longPressed(pointer: Int, now: Long): String? {
        val p = ptrs[pointer] ?: return null
        return if (editing && !p.left && now - p.t0 >= LONG_MS) p.id else null
    }

    // --- stick

    // The sector 0..7 (0 right, 1 up-right, 2 up, ... 7 down-right) for a vector from the centre, or -1 inside the dead zone.
    private fun sectorOf(p: Ptr, x: Float, y: Float): Int {
        val dx = x - p.cx; val dy = y - p.cy
        if (hypot(dx, dy) < DEAD * p.radius) return -1
        val deg = Math.toDegrees(atan2((-dy).toDouble(), dx.toDouble()))
        return ((Math.round(deg / 45.0).toInt() % 8) + 8) % 8
    }

    // Keys of a sector, vertical first: [up, down, left, right] picks from the pointer's key set.
    private fun keysOf(p: Ptr, s: Int): List<Int> {
        if (s < 0) return emptyList()
        val (up, down, left, right) = p.stickKeys
        return when (s) {
            0 -> listOf(right)
            1 -> listOf(up, right)
            2 -> listOf(up)
            3 -> listOf(up, left)
            4 -> listOf(left)
            5 -> listOf(down, left)
            6 -> listOf(down)
            else -> listOf(down, right)
        }
    }

    private fun activeKeys(p: Ptr): List<Int> = keysOf(p, p.sector)

    private fun centre(p: Ptr) { if (p.stickPad != StickPad.NONE) out(Effect.PadStick(p.stickPad == StickPad.RIGHT, 0f, 0f)) }

    // A controller's stick: the distance from the centre counts, full at PAD_FULL of the radius, from the edge of a small dead zone
    private fun padTo(p: Ptr, x: Float, y: Float) {
        val dx = (x - p.cx) / p.radius; val dy = (y - p.cy) / p.radius
        val r = hypot(dx, dy)
        val v = ((r - PAD_DEAD) / (PAD_FULL - PAD_DEAD)).coerceIn(0f, 1f)
        out(if (v == 0f) Effect.PadStick(p.stickPad == StickPad.RIGHT, 0f, 0f) else Effect.PadStick(p.stickPad == StickPad.RIGHT, dx / r * v, dy / r * v))
    }

    private fun stickTo(p: Ptr, x: Float, y: Float) {
        if (p.stickPad != StickPad.NONE) { padTo(p, x, y); return }
        val next = sectorOf(p, x, y)
        if (next == p.sector) return
        val old = keysOf(p, p.sector)
        val new = keysOf(p, next)
        p.sector = next
        if (next >= 0) out(Effect.Tick)
        for (c in new) if (c !in old) pressKey(c)
        for (c in old.asReversed()) if (c !in new) releaseKey(c)
        out(Effect.Repaint)
    }

    private companion object {
        const val TAP_MS = 200L
        const val LONG_MS = 450L
        const val REPEAT_MS = 50L
        const val DEAD = 0.25f
        const val PAD_DEAD = 0.08f
        const val PAD_FULL = 0.85f
    }
}
