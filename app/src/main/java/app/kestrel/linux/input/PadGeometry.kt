package app.kestrel.linux.input

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * A [PadDoc] on a frame: the [Control]s it shows, free places for new or displaced
 * controls, and the limits of moving and resizing. Pure. All sizes and places here are dp unless a name says fractions.
 */
object PadGeometry {
    /** What [controls] gives: the controls shown, and how many units had no room and are left out. */
    class Laid(val controls: List<Control>, val notFitting: Int)

    private const val MIN = GamePadLayout.MIN_DP
    private const val STICK_MIN = 88f
    /** A button, stick or group member is at most this share of the frame's shorter side. */
    private const val CAP = 0.6f
    private const val TOL = 0.01f

    private val DPAD_NAMES = listOf("D-pad up", "D-pad left", "D-pad right", "D-pad down")
    private val DIAMOND_NAMES = listOf("Button group top", "Button group left", "Button group right", "Button group bottom")

    /** The pitch of a group added by the picker (member sizes between centres). */
    fun templatePitch(type: GroupType): Float = when (type) {
        GroupType.DPAD -> 1.04f
        GroupType.DIAMOND -> 1.03f
        GroupType.ROW -> 1.08f
    }

    /** Where each member's centre is from the group's centre, in member sizes (times the pitch), by slot. */
    fun memberOffsets(type: GroupType, count: Int, vertical: Boolean): List<Pair<Float, Float>> = when (type) {
        GroupType.DPAD, GroupType.DIAMOND -> listOf(0f to -1f, -1f to 0f, 1f to 0f, 0f to 1f)
        GroupType.ROW -> (0 until count).map { i ->
            val o = i - (count - 1) / 2f
            if (vertical) 0f to o else o to 0f
        }
    }

    // --- default sizes of added things

    private class Dim(val w: Float, val h: Float)

    /** The size of an added unit (its member's, for a group) on an arrangement scaled by [s], before the 44 dp floor. */
    private fun addedDim(kind: Kind, type: GroupType?, s: Float): Dim = when {
        kind == Kind.STICK -> Dim(160f * s, 160f * s)
        kind == Kind.LOOK -> Dim(260f * s, 200f * s)
        type == GroupType.DPAD -> Dim(50f * s, 50f * s)
        type == GroupType.DIAMOND -> Dim(64f * s, 64f * s)
        type == GroupType.ROW -> Dim(48f * s, 48f * s)
        else -> Dim(64f * s, 64f * s)
    }

    // --- units

    private enum class Mode { FIXED, PLACED, UNPLACED }

    /** A single item or a group, as the settle sees it: [rel] are its member boxes around its centre ([cx], [cy]). */
    private class Piece(
        val id: String,
        val items: List<PadItem>, // slot order for a group
        val group: PadGroup?,
        val mode: Mode,
        val cx: Float,
        val cy: Float,
        val rel: List<PadBox>,
        val relMin: List<PadBox>,
        val look: Boolean,
        /** FIXED only: the default controls, in [items] order. */
        val base: List<Control>?,
    ) {
        val abs: List<PadBox> get() = rel.map { it.shift(cx, cy) }
    }

    /**
     * Overlap as the customizer judges it: by more than float noise (0.01 dp), not by [PadBox.overlaps]'s 0.5 dp, which is 1.75 px on
     * a 3.5 px/dp phone and let added, resized or dropped units lie a pixel on each other. Touching is allowed.
     */
    private fun PadBox.hits(o: PadBox) = overlaps(o, TOL)

    private fun PadBox.shift(dx: Float, dy: Float) = PadBox(l + dx, t + dy, r + dx, b + dy)
    private fun PadBox.scale(f: Float) = PadBox(l * f, t * f, r * f, b * f)
    private fun union(bs: List<PadBox>) = PadBox(bs.minOf { it.l }, bs.minOf { it.t }, bs.maxOf { it.r }, bs.maxOf { it.b })

    // [aspect]: the formation's horizontal over vertical pitch (a portrait default's differ), so vertical offsets are pitch / aspect
    private fun memberRel(g: PadGroup?, n: Int, pitch: Float, aspect: Float, mw: Float, mh: Float): List<PadBox> {
        if (g == null) return listOf(PadBox(-mw / 2, -mh / 2, mw / 2, mh / 2))
        val offs = memberOffsets(g.type, g.count, g.vertical)
        return (0 until n).map { i ->
            val (ox, oy) = offs.getOrElse(i) { 0f to 0f }
            val x = ox * pitch * mh; val y = oy * pitch / aspect * mh
            PadBox(x - mw / 2, y - mh / 2, x + mw / 2, y + mh / 2)
        }
    }

    /** The boxes shrunk about the centre to the smallest allowed member size (never larger). */
    private fun minimal(rel: List<PadBox>, mw: Float, mh: Float, minSide: Float): List<PadBox> {
        val f = min(1f, max(minSide / mw, minSide / mh))
        return if (f >= 1f) rel else rel.map { it.scale(f) }
    }

    /** The pitch (member sizes between centres) the members of [groupId] have in [laid] now: for the default groups, what the arrangement gave. */
    fun pitchOf(doc: PadDoc, laid: List<Control>, groupId: String, wDp: Int, hDp: Int): Float {
        val g = doc.groups.firstOrNull { it.id == groupId } ?: return 1f
        val byId = laid.associateBy { it.id }
        val cs = doc.items.filter { it.group == groupId }.sortedBy { it.slot }.map { byId[it.id] ?: return templatePitch(g.type) }
        fun cx(c: Control) = c.x * wDp
        fun cy(c: Control) = c.y * hDp
        val short = min(wDp, hDp).toFloat()
        val raw = when (g.type) {
            // slots 1 and 2 (left, right) are two pitches apart
            GroupType.DPAD, GroupType.DIAMOND -> if (cs.size < 3) 1f else abs(cx(cs[2]) - cx(cs[1])) / 2f / (cs[1].size * short)
            GroupType.ROW -> if (cs.size < 2) 1f else hypot(cx(cs[1]) - cx(cs[0]), cy(cs[1]) - cy(cs[0])) / (cs[0].size * short)
        }
        return raw.coerceIn(1f, 2f)
    }

    /**
     * The formation's aspect of the D-pad or face-button group [groupId] in [laid]: its horizontal pitch ([pitchOf]) over its vertical
     * one, so that the saved place lays it out again exactly. Null when the two are equal (always on the landscape arrangements; the
     * portrait arrangement's places are fractions, so its pitches differ on a frame not shaped 390 x 844) and for rows.
     */
    fun formationOf(doc: PadDoc, laid: List<Control>, groupId: String, wDp: Int, hDp: Int): Float? {
        val g = doc.groups.firstOrNull { it.id == groupId } ?: return null
        if (g.type == GroupType.ROW) return null
        val byId = laid.associateBy { it.id }
        val cs = doc.items.filter { it.group == groupId }.sortedBy { it.slot }.map { byId[it.id] ?: return null }
        return formation(pitchOf(doc, laid, groupId, wDp, hDp), cs, wDp, hDp)
    }

    // slots 0 and 3 (up, down) are two vertical pitches apart; [pitch] is the horizontal one as saved (within 1 to 2)
    private fun formation(pitch: Float, cs: List<Control>, wDp: Int, hDp: Int): Float? {
        if (cs.size < 4) return null
        val v = abs(cs[3].y - cs[0].y) * hDp / 2f / (cs[0].size * min(wDp, hDp))
        if (v <= 0f) return null
        val a = (pitch / v).coerceIn(0.5f, 2f)
        return if (abs(a - 1f) < 1e-3f) null else a
    }

    private fun measuredPitch(g: PadGroup, items: List<PadItem>, base: Map<String, Control>, wDp: Int, hDp: Int): Float? {
        val cs = items.map { base[it.origin] ?: return null }
        val short = min(wDp, hDp).toFloat()
        val raw = when (g.type) {
            GroupType.DPAD, GroupType.DIAMOND -> abs(cs[2].x * wDp - cs[1].x * wDp) / 2f / (cs[1].size * short)
            GroupType.ROW -> hypot((cs[1].x - cs[0].x) * wDp, (cs[1].y - cs[0].y) * hDp) / (cs[0].size * short)
        }
        return raw.coerceIn(1f, 2f)
    }

    // --- controls for a frame

    private fun extrasOf(doc: PadDoc, arr: String, wDp: Int, hDp: Int, tablet: Boolean) =
        if (doc.items.any { it.origin in GamePadLayout.EXTRA_IDS }) GamePadLayout.extras(arr, wDp, hDp, tablet) else emptyList()

    /**
     * The controls of [doc] on a frame of [wDp] by [hDp] dp ([tablet]: the display is a tablet). Default controls without a saved place
     * keep today's computed place; others take their saved place, size and shape, are raised to the minimum sizes, then settled in
     * document order so that none lies on the handle, the strip, the frame's edge or an earlier control. What fits nowhere is left out
     * and counted.
     */
    fun controls(doc: PadDoc, wDp: Int, hDp: Int, tablet: Boolean): Laid {
        val arr = GamePadLayout.arrangement(tablet, wDp, hDp)
        val base = (GamePadLayout.defaults(arr, wDp, hDp) + extrasOf(doc, arr, wDp, hDp, tablet)).associateBy { it.id }
        val short = min(wDp, hDp).toFloat()
        val s = GamePadLayout.scaleOf(arr, wDp, hDp)
        val w = wDp.toFloat(); val h = hDp.toFloat()
        val handle = PadMove.handleBox(wDp)
        val strip = PadMove.stripBox(wDp, tablet)
        val saved = doc.geom[arr].orEmpty()

        // units in document order
        val pieces = ArrayList<Piece>()
        val seen = HashSet<String>()
        for (it0 in doc.items) {
            val uid = it0.group ?: it0.id
            if (!seen.add(uid)) continue
            val g = doc.groups.firstOrNull { it.id == it0.group }
            if (it0.group != null && g == null) continue // a member without its group is not shown
            val members = if (g == null) listOf(it0) else doc.items.filter { it.group == uid }.sortedBy { it.slot }
            val kind = it0.kind
            val look = kind == Kind.LOOK
            val sv = saved[uid]
            val origins = members.map { m -> m.origin?.let { o -> base[o] } }
            val hasBase = origins.all { it != null }
            val minSide = if (kind == Kind.STICK) STICK_MIN else MIN
            val d = addedDim(kind, g?.type, s)

            // the default member size and, for a single, aspect: the arrangement's for a default control, else the table's
            val defH = if (hasBase) origins[0]!!.size * short else max(d.h, MIN)
            val defAsp = if (hasBase) origins[0]!!.aspect else if (look) d.w / d.h else 1f
            val defPitch = when {
                g == null -> 1f
                hasBase -> measuredPitch(g, members, base, wDp, hDp) ?: templatePitch(g.type)
                else -> templatePitch(g.type)
            }
            // a saved pitch without a formation aspect is a square formation (as Phases 1 to 3 saved it); no pitch: the default's own
            val defForm = if (g != null && hasBase && g.type != GroupType.ROW) formation(defPitch, origins.map { it!! }, wDp, hDp) else null

            if (sv == null && hasBase) {
                // fixed: today's places, exact
                val bases = origins.map { it!! }
                val abs = bases.map { PadMove.rect(it, wDp, hDp) }
                val u = union(abs)
                val cx = (u.l + u.r) / 2; val cy = (u.t + u.b) / 2
                val rel = abs.map { it.shift(-cx, -cy) }
                pieces += Piece(uid, members, g, Mode.FIXED, cx, cy, rel, minimal(rel, abs[0].r - abs[0].l, abs[0].b - abs[0].t, minSide), look, bases)
                continue
            }

            // wanted size: saved, else default; raised to the minimums and capped
            var mh = (sv?.size?.times(short)) ?: defH
            val asp = if (g != null) 1f else (sv?.aspect ?: defAsp)
            var mw = mh * asp
            mw = mw.coerceAtLeast(minSide); mh = mh.coerceAtLeast(minSide)
            if (look) { mw = min(mw, w); mh = min(mh, h) } else {
                val cap = max(minSide, CAP * short)
                mw = min(mw, cap); mh = min(mh, cap)
            }
            if (g != null) mw = mh
            val pitch = sv?.pitch ?: defPitch
            val form = if (g == null) 1f else sv?.aspect ?: (if (sv?.pitch == null) defForm else null) ?: 1f
            val rel = memberRel(g, members.size, pitch, form, mw, mh)
            val rm = minimal(rel, mw, mh, minSide)
            if (sv != null) {
                pieces += Piece(uid, members, g, Mode.PLACED, sv.x * w, sv.y * h, rel, rm, look, null)
            } else {
                // not in this arrangement: near the same fractions as in another one, else the frame's centre
                val other = doc.geom.entries.firstNotNullOfOrNull { (a, m) -> if (a != arr) m[uid] else null }
                pieces += Piece(uid, members, g, Mode.UNPLACED, (other?.x ?: 0.5f) * w, (other?.y ?: 0.5f) * h, rel, rm, look, null)
            }
        }

        val finals = arrayOfNulls<List<PadBox>>(pieces.size)
        val occupied = ArrayList<PadBox>()
        val moved = ArrayList<PadBox>()
        var notFit = 0
        var lookBox: PadBox? = null

        fun onWalls(b: PadBox) = b.hits(handle) || b.hits(strip)

        // the shift that brings boxes within 1 dp outside the frame back in; null when further out
        fun inFrame(bs: List<PadBox>): List<PadBox>? {
            val u = union(bs)
            if (u.l < -1f || u.t < -1f || u.r > w + 1f || u.b > h + 1f) return null
            val dx = max(0f, -u.l) + min(0f, w - u.r)
            val dy = max(0f, -u.t) + min(0f, h - u.b)
            return if (dx == 0f && dy == 0f) bs else bs.map { it.shift(dx, dy) }
        }

        fun search(p: Piece, near: Pair<Float, Float>, occ: List<PadBox>, look: PadBox?, strip: PadBox?, edge: Float = 0f): List<PadBox>? {
            for (rel in listOf(p.rel, p.relMin)) {
                val c = freePlace(rel, near, occ, look, wDp, hDp, strip, edge) ?: continue
                return rel.map { it.shift(c.first, c.second) }
            }
            return null
        }

        // the look area first: it takes part in no overlap rule, but the others keep clear of it where they can
        for ((i, p) in pieces.withIndex()) {
            if (!p.look) continue
            val f: List<PadBox>? = when (p.mode) {
                Mode.FIXED -> p.abs
                Mode.PLACED -> inFrame(p.abs)?.takeIf { bs -> bs.none(::onWalls) } ?: search(p, p.cx to p.cy, emptyList(), null, strip)
                Mode.UNPLACED -> {
                    val top = strip.b
                    val u = union(p.rel)
                    val mw = min(u.r - u.l, w); val mh = min(u.b - u.t, h - top)
                    if (mh < MIN) null
                    else listOf(PadBox(w / 2 - mw / 2, top + (h - top) / 2 - mh / 2, w / 2 + mw / 2, top + (h - top) / 2 + mh / 2))
                }
            }
            finals[i] = f
            if (f == null) notFit++ else lookBox = f[0]
        }

        for ((i, p) in pieces.withIndex()) {
            if (p.look) continue
            val later = pieces.withIndex().filter { (j, q) -> j > i && !q.look && q.mode == Mode.FIXED }.flatMap { it.value.abs }
            val occ = occupied + later
            var stays = false
            val f: List<PadBox>? = when (p.mode) {
                Mode.FIXED -> {
                    val a = p.abs
                    // the exceptions to "fixed stay": an earlier moved unit lies on it, or (on a frame of at least 480 x 320 dp)
                    // the arrangement's own places collide on this frame: an earlier default lies on it. It then keeps the edge margin
                    // where it can.
                    val big = wDp >= 480 && hDp >= 320
                    if (a.none { b -> (if (big) occupied else moved).any { it.hits(b) } }) { stays = true; a }
                    else if (!big) search(p, p.cx to p.cy, occ, lookBox, strip)
                    // a default is never left out for the arrangement's own crowding: where nothing is free it keeps its place
                    else search(p, p.cx to p.cy, occ, lookBox, strip, GamePadLayout.EDGE_DP) ?: search(p, p.cx to p.cy, occ, lookBox, strip)
                        ?: a.takeIf { _ -> a.none { b -> moved.any { it.hits(b) } } }.also { if (it != null) stays = true }
                }
                Mode.PLACED -> {
                    val a = inFrame(p.abs)
                    if (a != null && a.none(::onWalls) && a.none { b -> occupied.any { it.hits(b) } }) a
                    else search(p, p.cx to p.cy, occ, lookBox, strip)
                }
                Mode.UNPLACED -> search(p, p.cx to p.cy, occ, lookBox, strip)
            }
            finals[i] = f
            if (f == null) { notFit++; continue }
            occupied += f
            if (p.mode != Mode.FIXED || !stays) moved += f
        }

        // controls, in document order of the items
        val out = HashMap<String, Control>()
        for ((i, p) in pieces.withIndex()) {
            val f = finals[i] ?: continue
            val untouched = p.mode == Mode.FIXED && f.indices.all { f[it] == p.abs[it] }
            for ((k, item) in p.items.withIndex()) {
                val bx = f[k]
                if (untouched) {
                    out[item.id] = p.base!![k].copy(shape = item.shape, group = item.group)
                    continue
                }
                val bw = bx.r - bx.l; val bh = bx.b - bx.t
                val cx = (bx.l + bx.r) / 2; val cy = (bx.t + bx.b) / 2
                val b0 = item.origin?.let { base[it] }
                val anchor = b0?.anchor ?: if (cx < w / 3) PadAnchor.LEFT else if (cx > 2 * w / 3) PadAnchor.RIGHT else PadAnchor.CENTER
                out[item.id] = Control(item.id, item.kind, b0?.name ?: nameOf(item, p.group), cx / w, cy / h, bh / short, anchor, bw / bh, item.shape, item.group)
            }
        }
        return Laid(doc.items.mapNotNull { out[it.id] }, notFit)
    }

    /**
     * [c]'s box in pixels on a view of [widthPx] x [heightPx] whose frame the geometry took as [wDp] x [hDp] dp: exactly its dp box
     * ([PadMove.rect]) scaled per axis. The dp frame is rounded (1440 x 3040 px at 3.5 px/dp is 411 x 869 dp, not 411.4 x 868.6), so
     * a size taken from the pixel frame's shorter side would not scale like the places along the longer one, and boxes that touch in
     * dp would overlap by a pixel.
     */
    fun pxBox(c: Control, wDp: Int, hDp: Int, widthPx: Int, heightPx: Int): PadBox {
        val b = PadMove.rect(c, wDp, hDp)
        val sx = widthPx.toFloat() / wDp; val sy = heightPx.toFloat() / hDp
        return PadBox(b.l * sx, b.t * sy, b.r * sx, b.b * sy)
    }

    private fun nameOf(item: PadItem, g: PadGroup?): String = when {
        g == null -> when (item.kind) { Kind.STICK -> "Stick"; Kind.LOOK -> "Look area"; Kind.BUTTON -> "Button" }
        g.type == GroupType.DPAD -> DPAD_NAMES.getOrElse(item.slot) { "Button" }
        g.type == GroupType.DIAMOND -> DIAMOND_NAMES.getOrElse(item.slot) { "Button" }
        else -> "Key ${item.slot + 1}"
    }

    // --- free places

    /**
     * The centre (dp) nearest [near] where a unit whose member boxes are [boxes] (relative to its centre) lies inside the frame and
     * clear of the handle, [strip] and every box in [occupied], found in rings of 4 dp; first also clear of [look] (the look area),
     * then over it. [edge]: how far (dp) inside the frame's edges. Null when nowhere is free.
     */
    fun freePlace(
        boxes: List<PadBox>, near: Pair<Float, Float>, occupied: List<PadBox>, look: PadBox?, wDp: Int, hDp: Int, strip: PadBox?,
        edge: Float = 0f,
    ): Pair<Float, Float>? {
        val handle = PadMove.handleBox(wDp)
        val u = union(boxes)
        val w = wDp.toFloat(); val h = hDp.toFloat()
        fun free(x: Float, y: Float, avoidLook: Boolean): Boolean {
            if (x + u.l < edge || x + u.r > w - edge || y + u.t < edge || y + u.b > h - edge) return false
            for (b in boxes) {
                val a = b.shift(x, y)
                if (a.hits(handle)) return false
                if (strip != null && a.hits(strip)) return false
                if (avoidLook && look != null && a.hits(look)) return false
                for (o in occupied) if (a.hits(o)) return false
            }
            return true
        }
        // a unit wider or taller than the frame fits nowhere: no ring walk
        if (u.r - u.l > w || u.b - u.t > h) return null
        val (cx, cy) = near
        val step = 4f
        val rings = (max(w, h) / step).toInt() + 1
        var bx = 0f; var by = 0f; var bd = Float.MAX_VALUE
        fun tryPoint(x: Float, y: Float, avoid: Boolean) {
            val dd = (x - cx) * (x - cx) + (y - cy) * (y - cy)
            if (dd < bd && free(x, y, avoid)) { bx = x; by = y; bd = dd }
        }
        for (avoid in if (look != null) listOf(true, false) else listOf(false)) {
            for (n in 0..rings) {
                val r = n * step
                bd = Float.MAX_VALUE
                if (n == 0) tryPoint(cx, cy, avoid)
                else for (i in -n..n) {
                    val o = i * step
                    tryPoint(cx + o, cy + r, avoid); tryPoint(cx + o, cy - r, avoid)
                    if (i != -n && i != n) { tryPoint(cx + r, cy + o, avoid); tryPoint(cx - r, cy + o, avoid) }
                }
                // the nearest free point of the ring (the first one found wins a tie, as the stable sort did)
                if (bd != Float.MAX_VALUE) return bx to by
            }
        }
        return null
    }

    // --- moving

    private fun membersOf(laid: List<Control>, unitId: String) = laid.filter { (it.group ?: it.id) == unitId }

    private fun boxesOf(cs: List<Control>, wDp: Int, hDp: Int) = cs.map { PadMove.rect(it, wDp, hDp) }

    /**
     * True when the unit [unitId] with its centre at fractions ([x], [y]) would have a member box on another control, the handle or
     * [strip]. The look area is exempt from other controls but not from the strip and the handle, as [PadMove.blocked].
     */
    fun moveBlocked(laid: List<Control>, unitId: String, x: Float, y: Float, wDp: Int, hDp: Int, strip: PadBox?): Boolean {
        val ms = membersOf(laid, unitId)
        if (ms.isEmpty()) return false
        val bs = boxesOf(ms, wDp, hDp)
        val u = union(bs)
        val dx = x * wDp - (u.l + u.r) / 2; val dy = y * hDp - (u.t + u.b) / 2
        val moved = bs.map { it.shift(dx, dy) }
        val handle = PadMove.handleBox(wDp)
        if (moved.any { it.hits(handle) || (strip != null && it.hits(strip)) }) return true
        if (ms.any { it.kind == Kind.LOOK }) return false
        val others = laid.filter { (it.group ?: it.id) != unitId && it.kind != Kind.LOOK }.map { PadMove.rect(it, wDp, hDp) }
        return moved.any { m -> others.any { it.hits(m) } }
    }

    /** The unit a control belongs to: its group's id or its own. */
    fun unitOf(doc: PadDoc, itemId: String): String = doc.items.firstOrNull { it.id == itemId }?.group ?: itemId

    /**
     * What to save when unit [unitId] is moved or resized in arrangement [arr]: its current centre (fractions), for a group also its
     * pitch and formation aspect ([formationOf]), so that the first move of a default group is a pure translation. size and a single's
     * aspect are filled only when [forResize] or when already saved, so a plain move keeps a size that adapts to the frame; a plain move
     * keeps the saved ones as they are.
     */
    fun unitGeom(doc: PadDoc, laid: List<Control>, arr: String, unitId: String, wDp: Int, hDp: Int, forResize: Boolean): Geom? {
        val ms = membersOf(laid, unitId)
        if (ms.isEmpty()) return null
        val u = union(boxesOf(ms, wDp, hDp))
        val x = (u.l + u.r) / 2 / wDp; val y = (u.t + u.b) / 2 / hDp
        val saved = doc.geom[arr]?.get(unitId)
        val group = doc.groups.firstOrNull { it.id == unitId }
        val m = ms.first()
        val size = if (forResize) m.size else saved?.size
        val aspect = when {
            group != null -> if (!forResize && saved != null) saved.aspect else formationOf(doc, laid, unitId, wDp, hDp)
            forResize -> m.aspect
            else -> saved?.aspect
        }
        val pitch = if (group == null) null else if (forResize) pitchOf(doc, laid, unitId, wDp, hDp) else saved?.pitch ?: pitchOf(doc, laid, unitId, wDp, hDp)
        return Geom(x, y, size, aspect, pitch)
    }

    // --- resizing

    private class View(
        val ms: List<Control>,
        val boxes: List<PadBox>,
        val union: PadBox,
        val look: Boolean,
        val locked: Boolean,
        val group: Boolean,
        val mw: Float,
        val mh: Float,
        val minSide: Float,
    )

    private fun view(laid: List<Control>, unitId: String, wDp: Int, hDp: Int): View? {
        val ms = membersOf(laid, unitId)
        if (ms.isEmpty()) return null
        val bs = boxesOf(ms, wDp, hDp)
        val c = ms.first()
        val look = c.kind == Kind.LOOK
        val group = c.group != null
        val locked = group || c.kind == Kind.STICK || (c.kind == Kind.BUTTON && c.shape == Shape.CIRCLE)
        return View(ms, bs, union(bs), look, locked, group, bs[0].r - bs[0].l, bs[0].b - bs[0].t, if (c.kind == Kind.STICK) STICK_MIN else MIN)
    }

    private fun scaled(bs: List<PadBox>, px: Float, py: Float, fx: Float, fy: Float) =
        bs.map { PadBox(px + (it.l - px) * fx, py + (it.t - py) * fy, px + (it.r - px) * fx, py + (it.b - py) * fy) }

    private fun fits(laid: List<Control>, unitId: String, look: Boolean, bs: List<PadBox>, wDp: Int, hDp: Int, strip: PadBox?): Boolean {
        val handle = PadMove.handleBox(wDp)
        val e = 0.01f
        if (bs.any { it.l < -e || it.t < -e || it.r > wDp + e || it.b > hDp + e }) return false
        if (bs.any { it.hits(handle) || (strip != null && it.hits(strip)) }) return false
        if (look) return true
        val others = laid.filter { (it.group ?: it.id) != unitId && it.kind != Kind.LOOK }.map { PadMove.rect(it, wDp, hDp) }
        return bs.none { b -> others.any { it.hits(b) } }
    }

    /**
     * The scale nearest the candidate ([fx1], [fy1]) reached from the current size (1) without passing a place where the unit does not
     * fit; 0.5 dp steps. A walk, not a bisection: a group's members have gaps between them, so a neighbour can sit in a gap and the unit
     * fit again further on, past a size where it lay on that neighbour (a D-pad resized across another one).
     */
    private fun shrink(v: View, ok: (List<PadBox>) -> Boolean, px: Float, py: Float, fx1: Float, fy1: Float): Pair<Float, Float> {
        if (!ok(v.boxes)) return 1f to 1f // already in the way: leave it
        val reach = max(abs(fx1 - 1f) * (v.union.r - v.union.l), abs(fy1 - 1f) * (v.union.b - v.union.t))
        val n = (reach / 0.5f).toInt().coerceIn(1, 4000)
        fun fitsAt(t: Float) = ok(scaled(v.boxes, px, py, 1f + t * (fx1 - 1f), 1f + t * (fy1 - 1f)))
        var t0 = 0f
        for (k in 1..n) {
            val t = k.toFloat() / n
            if (!fitsAt(t)) {
                // within the last step: closer to the obstacle by bisection
                var hi = t
                repeat(12) { val mid = (t0 + hi) / 2; if (fitsAt(mid)) t0 = mid else hi = mid }
                break
            }
            t0 = t
        }
        return (1f + t0 * (fx1 - 1f)) to (1f + t0 * (fy1 - 1f))
    }

    private fun geomOf(doc: PadDoc, laid: List<Control>, unitId: String, v: View, bs: List<PadBox>, wDp: Int, hDp: Int): Geom {
        val u = union(bs)
        val short = min(wDp, hDp).toFloat()
        val m = bs[0]
        val mw = m.r - m.l; val mh = m.b - m.t
        val x = (u.l + u.r) / 2 / wDp; val y = (u.t + u.b) / 2 / hDp
        return if (v.group) Geom(x, y, mh / short, formationOf(doc, laid, unitId, wDp, hDp), pitchOf(doc, laid, unitId, wDp, hDp))
        else Geom(x, y, mh / short, mw / mh, null)
    }

    /**
     * The geometry the unit [unitId] takes when its handle (the bottom right corner) is dragged to ([dragX], [dragY]) dp: the top left
     * corner stays. Circles, sticks and groups keep their aspect; other shapes and the look area take width and height separately.
     * Limited to the minimum sizes (44 dp, stick 88 dp) and 60 % of the shorter side (the look area: the frame), then shrunk until no
     * member box touches another control, the handle, [strip] or the frame's edge. For a group the result is the group's own.
     */
    fun resize(doc: PadDoc, laid: List<Control>, unitId: String, dragX: Float, dragY: Float, wDp: Int, hDp: Int, strip: PadBox?): Geom? {
        val v = view(laid, unitId, wDp, hDp) ?: return null
        val u = v.union
        val w0 = u.r - u.l; val h0 = u.b - u.t
        val short = min(wDp, hDp).toFloat()
        val capW = if (v.look) wDp - u.l else max(v.minSide, CAP * short)
        val capH = if (v.look) hDp - u.t else max(v.minSide, CAP * short)
        var fx: Float; var fy: Float
        if (v.locked) {
            val f = max((dragX - u.l) / w0, (dragY - u.t) / h0)
            val lo = max(v.minSide / v.mw, v.minSide / v.mh)
            val hi = min(capW / v.mw, capH / v.mh)
            fx = f.coerceIn(lo, max(lo, hi)); fy = fx
        } else {
            fx = ((dragX - u.l) / w0).coerceIn(v.minSide / v.mw, max(v.minSide / v.mw, capW / v.mw))
            fy = ((dragY - u.t) / h0).coerceIn(v.minSide / v.mh, max(v.minSide / v.mh, capH / v.mh))
        }
        val (rx, ry) = shrink(v, { fits(laid, unitId, v.look, it, wDp, hDp, strip) }, u.l, u.t, fx, fy)
        return geomOf(doc, laid, unitId, v, scaled(v.boxes, u.l, u.t, rx, ry), wDp, hDp)
    }

    /** TalkBack's Make larger / Make smaller: the unit scaled by [factor] (1.1 or 1 / 1.1) about its centre, same limits as [resize]. */
    fun step(doc: PadDoc, laid: List<Control>, unitId: String, factor: Float, wDp: Int, hDp: Int, strip: PadBox?): Geom? {
        val v = view(laid, unitId, wDp, hDp) ?: return null
        val u = v.union
        val short = min(wDp, hDp).toFloat()
        val lo = max(v.minSide / v.mw, v.minSide / v.mh)
        val hi = if (v.look) min(wDp / (u.r - u.l), hDp / (u.b - u.t)) else min(max(v.minSide, CAP * short) / v.mw, max(v.minSide, CAP * short) / v.mh)
        val f = factor.coerceIn(lo, max(lo, hi))
        val px = (u.l + u.r) / 2; val py = (u.t + u.b) / 2
        val (rx, ry) = shrink(v, { fits(laid, unitId, v.look, it, wDp, hDp, strip) }, px, py, f, f)
        return geomOf(doc, laid, unitId, v, scaled(v.boxes, px, py, rx, ry), wDp, hDp)
    }

    // --- reset

    /**
     * [PadDocs.resetItem], and when the item's default box lies on another control now (earlier or later in the document), a saved
     * place nearest that default and free, so the reset control is the one that lands beside and the other never moves. Done in
     * every arrangement that has saved places: the current one on this frame, the others on a typical frame of theirs (the tablet
     * arrangement, if this frame is not one, on 1280 x 800 dp). `PcKeyboard` calls this, never `resetItem` directly.
     */
    fun resetPlaced(doc: PadDoc, itemId: String, wDp: Int, hDp: Int, tablet: Boolean, strip: PadBox?): PadDoc {
        var out = PadDocs.resetItem(doc, itemId)
        if (out == doc) return doc
        val item = doc.items.first { it.id == itemId }
        val cur = GamePadLayout.arrangement(tablet, wDp, hDp)
        out = besideDefault(doc, out, item, cur, wDp, hDp, tablet, strip)
        for ((arr, fw, fh) in TYPICAL) {
            if (arr == cur || doc.geom[arr].isNullOrEmpty()) continue
            out = besideDefault(doc, out, item, arr, fw, fh, arr == "tablet", PadMove.stripBox(fw, arr == "tablet"))
        }
        return out
    }

    private val TYPICAL = listOf(Triple("tablet", 1280, 800), Triple("phone_land", 915, 412), Triple("portrait", 390, 844))

    /** [reset] with the item's saved place in [arr] set beside its default when [doc] has another control on that default on a [wDp] x [hDp] frame. */
    private fun besideDefault(doc: PadDoc, reset: PadDoc, item: PadItem, arr: String, wDp: Int, hDp: Int, tablet: Boolean, strip: PadBox?): PadDoc {
        val def = (GamePadLayout.defaults(arr, wDp, hDp) + extrasOf(doc, arr, wDp, hDp, tablet)).firstOrNull { it.id == item.origin } ?: return reset
        val own = PadMove.rect(def, wDp, hDp)
        val now = controls(doc, wDp, hDp, tablet).controls
        val others = now.filter { it.id != item.id }
        val blocked = others.filter { it.kind != Kind.LOOK }.map { PadMove.rect(it, wDp, hDp) }
        if (def.kind == Kind.LOOK || blocked.none { it.hits(own) }) return reset
        val look = others.firstOrNull { it.kind == Kind.LOOK }?.let { PadMove.rect(it, wDp, hDp) }
        val cx = (own.l + own.r) / 2; val cy = (own.t + own.b) / 2
        val rel = listOf(own.shift(-cx, -cy))
        val c = freePlace(rel, cx to cy, blocked, look, wDp, hDp, strip) ?: return reset
        return PadDocs.setGeom(reset, arr, item.id, Geom(c.first / wDp, c.second / hDp))
    }
}
