package app.kestrel.linux.input

import kotlin.math.hypot

/**
 * The hardware touchpad while a Linux app holds the pointer: Android hands
 * a captured touchpad's fingers over as absolute positions, one pointer per finger, and this turns them
 * into pointer motion, taps, tap dragging and scrolling. Pure: no Android classes, so the recorded
 * fixtures (tests/fixtures/touchpad/held-*.txt) replay in unit tests.
 *
 * Fingers are tracked by pointer id, never by index: ids are reused and the action index is not the id.
 * A lift is held back [DROPOUT_MS] before it counts, because a contact can drop and land again.
 *
 * [resX] and [resY] are the pad's units per millimetre on its x and y axes. [rotated]: the pad is turned
 * a quarter against Android's axes (the Book Cover's: event y runs along its 110 mm side), so a finger
 * moving right changes y. [padMm]: how many millimetres the pad is wide as the user holds it. A stroke
 * over the whole pad moves the pointer [width] pixels at speed 1.
 */
class TouchpadTaps(
    private val resX: Float,
    private val resY: Float,
    private val width: Float,
    private val settings: () -> Pad,
    private val rotated: Boolean = false,
    private val padMm: Float = 100f,
    /** Raw x below which a landing is a palm or thumb on the pad's near edge and is ignored (0: no such rule). */
    private val edgeX: Float = 0f,
) {
    data class Pad(val tap: Boolean, val drag: Boolean, val natural: Boolean, val speed: Float)

    sealed class Out {
        data class Move(val dx: Float, val dy: Float) : Out()
        data class Button(val code: Int, val pressed: Boolean) : Out()
        /** Wheel notches as Android counts them (positive vertical = up), sent continuous. */
        data class Scroll(val h: Float, val v: Float) : Out()
    }

    /** A pad's size in mm: [long] is the side an event's y covers when [rotated]. */
    data class PadMm(val long: Float, val short: Float, val rotated: Boolean)
    data class PadKey(val vendor: Int, val product: Int)

    private class Finger(var id: Int, val landT: Long, x: Float, y: Float) {
        /** Where it landed (or landed again after a dropout): travel is measured from here. */
        var x0 = x; var y0 = y
        var x = x; var y = y
        /** The last position that was used for motion or scroll. */
        var ax = x; var ay = y
        /** Where a scroll is measured from: set when the finger lands and again whenever one joins its cluster. */
        var sx = x; var sy = y
        var maxTravel = 0f
        /** Where it last settled and since when: a finger that moves more than [REST_MM] from here settles anew. */
        var rx = x; var ry = y; var restT = landT
        var upT = -1L
        var resting = false
        /** A rested finger that moved again with a new one down: scrolls with the cluster, is no part of a tap. */
        var rejoined = false
        var fresh = true
        var cluster: Cluster? = null
        /** Holds the drag's button. */
        var dragging = false
        val engaged get() = maxTravel > TAP_MM
    }

    /** Fingers that landed together: one gesture. */
    private class Cluster(val startT: Long) {
        val fingers = ArrayList<Finger>()
        var scroll = false
        var drag = false
        /** Taps already clicked or held before this drag touch: 1 = one held tap (its press is this touch's), 2 = a double-click came before (the press is the third click). */
        var after = 0
    }

    private val down = LinkedHashMap<Int, Finger>()
    private val pending = ArrayList<Finger>()
    /**
     * Pointer ids that landed on the edge strip (the thumb along the pad's edge, whose contact flickers), with where
     * (mm): one is ignored until it leaves the strip or travels more than [TAP_MM].
     */
    private val ignored = HashMap<Int, Pair<Float, Float>>()
    private var cluster: Cluster? = null
    /** Where and when the last one-finger tap lifted (for tap dragging). */
    private var tapT = -1L
    private var tapX = 0f
    private var tapY = 0f
    /** 1 after a held one-finger tap, 2 after a double-click: how many taps of the streak [tapT] ends. */
    private var tapStreak = 0
    /**
     * A one-finger tap's click held back while tap dragging is on, until it is clear no drag follows: a touch soon after
     * and near it makes it the drag's press (one press, no click before it, so Linux sees no double-click); anything else
     * settles it as a click.
     */
    private var held = false

    /** A lift waits for [DROPOUT_MS], a tap's click for [TAP_DRAG_MS]: call [tick] after that, or the next event settles it. */
    val hasPending get() = pending.isNotEmpty() || held

    fun tick(time: Long): List<Out> {
        val out = ArrayList<Out>()
        expire(time, out)
        return out
    }

    /**
     * One captured event: every finger that is down after it (the lifting one left out), by pointer id and
     * raw position; [action] is a MotionEvent action (only ACTION_CANCEL, 3, is looked at).
     */
    fun event(action: Int, pointers: List<Triple<Int, Float, Float>>, time: Long): List<Out> {
        val out = ArrayList<Out>()
        expire(time, out)
        if (action == CANCEL) { cancel(out); return out }
        val ids = HashSet<Int>()
        for (p in pointers) ids += p.first
        // lifts first, so a landing in this same event can be matched with them
        for ((id, f) in down.entries.toList()) if (id !in ids) { down.remove(id); f.upT = time; pending += f }
        val now = HashMap<Int, Pair<Float, Float>>()
        for ((id, rx, ry) in pointers) {
            val p = mm(rx, ry)
            val at = ignored[id]
            if (at != null) {
                if (rx >= edgeX || hypot(p.first - at.first, p.second - at.second) > TAP_MM) ignored.remove(id) else continue
            } else if (edgeX > 0f && id !in down && rx < edgeX && dropoutMatch(p.first, p.second, time) == null) {
                // a landing in the edge strip is a thumb or palm (unless it is a finger's dropout coming back): ignored while it stays
                ignored[id] = p; continue
            }
            now[id] = p
        }
        ignored.keys.retainAll(ids)
        for ((id, p) in now) {
            val f = down[id]
            if (f == null) { land(id, p.first, p.second, time, out); continue }
            f.x = p.first; f.y = p.second
            f.maxTravel = maxOf(f.maxTravel, hypot(f.x - f.x0, f.y - f.y0))
            if (hypot(f.x - f.rx, f.y - f.ry) > REST_MM) { f.rx = f.x; f.ry = f.y; f.restT = time; if (f.resting) rejoin(f) }
        }
        val moved = ArrayList<Out>()
        motion(moved)
        // a held tap clicks where the pointer was, before anything moves it
        if (moved.isNotEmpty()) flushHeld(out)
        out += moved
        for (f in down.values) f.fresh = false
        maybeEnd(out)
        return out
    }

    private fun mm(rx: Float, ry: Float): Pair<Float, Float> {
        val a = rx / resX; val b = ry / resY
        return if (rotated) b to -a else a to b
    }

    private fun cancel(out: MutableList<Out>) {
        for (f in down.values + pending) if (f.dragging) out += Out.Button(LEFT, false)
        down.clear(); pending.clear(); ignored.clear(); cluster = null; tapT = -1; tapStreak = 0; held = false
    }

    /** The pending lift (inside the dropout window) that a landing at ([x], [y]) is the same finger as, if any. */
    private fun dropoutMatch(x: Float, y: Float, time: Long): Finger? =
        pending.filter { time - it.upT <= DROPOUT_MS && hypot(it.x - x, it.y - y) <= DROPOUT_MM }
            .minByOrNull { hypot(it.x - x, it.y - y) }

    /** Every member of the cluster measures a scroll from where it is now (a finger joined). */
    private fun resetOrigins(cl: Cluster) { for (m in cl.fingers) { m.sx = m.x; m.sy = m.y } }

    /** A rested finger moves again while another is down: it scrolls with them but stays out of tap counting. */
    private fun rejoin(f: Finger) {
        val cl = cluster ?: return
        if (cl.fingers.none { it !== f && it in down.values }) return
        f.resting = false; f.rejoined = true; f.cluster = cl
        cl.fingers += f
        resetOrigins(cl)
    }

    /** Lifts older than the dropout window are real. */
    private fun expire(time: Long, out: MutableList<Out>) {
        for (f in pending.filter { time - it.upT > DROPOUT_MS }) confirm(f, out)
        maybeEnd(out)
        if (held && time - tapT > TAP_DRAG_MS) flushHeld(out)
    }

    /** The held-back tap is a click after all. */
    private fun flushHeld(out: MutableList<Out>) {
        if (!held) return
        held = false; tapT = -1; tapStreak = 0
        out += Out.Button(LEFT, true); out += Out.Button(LEFT, false)
    }

    private fun confirm(f: Finger, out: MutableList<Out>) {
        pending.remove(f)
        if (f.dragging) { f.dragging = false; out += Out.Button(LEFT, false) }
    }

    private fun land(id: Int, x: Float, y: Float, time: Long, out: MutableList<Out>) {
        // the same finger again: lifted a moment ago, not far away
        val back = dropoutMatch(x, y, time)
        if (back != null) {
            pending.remove(back)
            back.id = id; back.upT = -1; back.x = x; back.y = y
            back.x0 = x; back.y0 = y; back.ax = x; back.ay = y; back.fresh = true; back.sx = x; back.sy = y
            back.rx = x; back.ry = y; back.restT = time
            down[id] = back
            return
        }
        // any other lift is over, and the gesture it belonged to with it
        for (f in pending.toList()) confirm(f, out)
        maybeEnd(out)
        var cl = cluster
        // fingers down for long when this one lands are resting (a thumb): not part of a tap
        if (cl != null && !cl.scroll && !cl.drag && time - cl.startT > REST_MS) {
            // (one that has moved in the last REST_MS is not resting: a slide that a second finger joins is a scroll; a thumb
            // that was placed and nudged for a moment is resting once it has stayed within REST_MM for REST_MS)
            for (f in cl.fingers.toList()) if (time - f.restT >= REST_MS) { f.resting = true; f.cluster = null; cl.fingers.remove(f) }
            if (cl.fingers.none { it in down.values }) cl = null
        }
        val s = settings()
        if (cl == null) {
            cl = Cluster(time)
            // tap dragging: a touch soon after, and near, a one-finger tap holds the button
            val near = tapT >= 0 && time - tapT <= TAP_DRAG_MS && hypot(x - tapX, y - tapY) <= DRAG_NEAR_MM
            if (s.tap && s.drag && near) {
                // the held-back tap is this drag's press
                cl.drag = true; cl.after = tapStreak; held = false; out += Out.Button(LEFT, true)
            } else flushHeld(out)
            tapT = -1; tapStreak = 0
            cluster = cl
        } else {
            flushHeld(out)
            // a second finger joins a tap-drag touch that has not moved: a normal cluster again. The press it gave is the
            // held tap's click (released now); the two fingers can still be a right click
            if (cl.drag && !cl.scroll && cl.fingers.none { it.engaged }) {
                cl.drag = false
                for (g in cl.fingers) if (g.dragging) { g.dragging = false; out += Out.Button(LEFT, false) }
            }
        }
        val f = Finger(id, time, x, y)
        f.cluster = cl
        if (cl.drag && cl.fingers.isEmpty()) f.dragging = true
        cl.fingers += f
        down[id] = f
        resetOrigins(cl)
    }

    /** All of the gesture's fingers have lifted for good: was it a tap? */
    private fun maybeEnd(out: MutableList<Out>) {
        val cl = cluster ?: return
        if (cl.fingers.any { !it.rejoined && (it in pending || it in down.values) }) return
        cluster = null
        // a rested finger that rejoined and is still down goes back to resting
        for (f in cl.fingers) if (f.rejoined && f in down.values) { f.rejoined = false; f.resting = true; f.cluster = null; f.rx = f.x; f.ry = f.y }
        val s = settings()
        if (!s.tap || cl.scroll) return
        if (cl.drag) {
            // the touch that dragged was itself a tap: the held-back press has been released, so this is a double-click
            // (after a double-click its press at landing was already the third click, and the streak goes on)
            val one = cl.fingers.singleOrNull()
            if (one != null && !one.rejoined && one.upT - one.landT in MIN_CONTACT_MS..TAP_MS && one.maxTravel <= TAP_MM) {
                if (cl.after < 2) { out += Out.Button(LEFT, true); out += Out.Button(LEFT, false) }
                tapT = one.upT; tapX = one.x; tapY = one.y; tapStreak = 2
            }
            return
        }
        // a contact of a few ms is a flicker, not a finger
        val real = cl.fingers.filter { !it.rejoined && it.upT - it.landT >= MIN_CONTACT_MS }
        if (real.isEmpty() || real.size > 3) return
        val first = real.minOf { it.landT }; val last = real.maxOf { it.upT }
        if (last - first > TAP_MS || real.any { it.maxTravel > TAP_MM }) return
        val code = when (real.size) { 1 -> LEFT; 2 -> RIGHT; else -> MIDDLE }
        if (real.size == 1 && s.drag) {
            // held back until no drag can follow (see [held])
            held = true; tapT = last; tapX = real[0].x; tapY = real[0].y; tapStreak = 1
            return
        }
        out += Out.Button(code, true); out += Out.Button(code, false)
        if (real.size == 1) { tapT = last; tapX = real[0].x; tapY = real[0].y }
    }

    /** Pointer motion or scroll for the fingers that are down. */
    private fun motion(out: MutableList<Out>) {
        val cl = cluster
        val own = down.values.filter { !it.resting && it.cluster === cl && cl != null }
        val use = own.ifEmpty { down.values.filter { it.resting } }
        val s = settings()
        val gain = width / padMm * s.speed
        if (use.size == 1) {
            val f = use[0]
            if (cl?.scroll != true && f.engaged) out += Out.Move((f.x - f.ax) * gain, (f.y - f.ay) * gain)
            if (f.engaged || cl?.scroll == true) { f.ax = f.x; f.ay = f.y }
        } else if (use.size >= 2 && cl != null) {
            scroll(cl, use, s, out)
        }
        // fingers that move nothing now follow along, so they do not jump when they start to
        for (f in down.values) if (f !in use) { f.ax = f.x; f.ay = f.y }
    }

    private fun scroll(cl: Cluster, use: List<Finger>, s: Pad, out: MutableList<Out>) {
        scrollStep(cl, use, s, out)
        // moved or not, the fingers' positions are now the last used (a lift to one finger must not jump)
        for (f in use) { f.ax = f.x; f.ay = f.y }
    }

    private fun scrollStep(cl: Cluster, use: List<Finger>, s: Pad, out: MutableList<Out>) {
        var dx = 0f; var dy = 0f
        if (!cl.scroll) {
            // two fingers travelling together over SCROLL_MM start it
            val d = use.map { (it.x - it.sx) to (it.y - it.sy) }
            val mx = d.sumOf { it.first.toDouble() }.toFloat() / d.size
            val my = d.sumOf { it.second.toDouble() }.toFloat() / d.size
            if (hypot(mx, my) < SCROLL_MM || d.any { it.first * mx + it.second * my <= 0f }) return
            cl.scroll = true
            dx = mx; dy = my
        } else {
            val moving = use.filter { !it.fresh }
            if (moving.isEmpty()) return
            dx = moving.sumOf { (it.x - it.ax).toDouble() }.toFloat() / moving.size
            dy = moving.sumOf { (it.y - it.ay).toDouble() }.toFloat() / moving.size
        }
        if (dx == 0f && dy == 0f) return
        // natural: the content follows the fingers (down = scroll up = positive)
        val k = if (s.natural) 1f else -1f
        out += Out.Scroll(-k * dx / NOTCH_MM, k * dy / NOTCH_MM)
    }

    companion object {
        const val CANCEL = 3
        const val LEFT = 0x110
        const val RIGHT = 0x111
        const val MIDDLE = 0x112

        /**
         * Most a finger may travel and still be a tap: the largest recorded tap travel (1.94 mm: the finger
         * beside a resting thumb in held-thumb-rest-tap-1) plus 25 %. The smallest recorded intended move is
         * 22.7 mm, nine times it. Replaces an earlier "under 1 mm".
         */
        const val TAP_MM = 2.43f
        /** A contact that lifts and lands again within this is one finger. */
        const val DROPOUT_MS = 20L
        /**
         * How far from where it lifted that landing may be: the one recorded dropout under 20 ms landed 7.7 mm
         * away (a finger in a fast stroke), so the limit is that plus 25 %, not the tap travel.
         */
        const val DROPOUT_MM = 9.6f
        /** Fingers lifted within this of the first landing make a tap. */
        const val TAP_MS = 200L
        /** How long a one-finger tap's click is held back, with tap dragging on, for a touch to make it a drag (libinput waits 180 ms). */
        const val TAP_DRAG_MS = 250L
        /** A finger down this long before another lands is resting. */
        const val REST_MS = 300L
        /**
         * An old finger rests once it has stayed within this of one spot for [REST_MS]: a real thumb is placed and nudged
         * (4.7 to 13 mm in its first half second) and then lies still; the recorded thumbs that rest had moved 1.6 and
         * 2.7 mm at most when the tapping finger landed; a slide a second finger joins keeps moving and is not resting.
         */
        const val REST_MM = 3.5f
        /**
         * How near a tap the dragging touch lands: the recorded tap-drags land 2.7 and 4.6 mm from the tap,
         * a flick that lands 0 ms after a tap beside a resting thumb is 40 mm away; twice the largest drag.
         */
        const val DRAG_NEAR_MM = 10f
        /** Under this a contact is a flicker (the recorded flicker is 8 ms, the shortest real finger 15 ms). */
        const val MIN_CONTACT_MS = 10L
        /** Two fingers travelling together this far scroll. */
        const val SCROLL_MM = 2f
        /** 15 mm of travel are 4 notches. */
        const val NOTCH_MM = 3.75f
        /**
         * The strip along the pad's near edge (event x near 0 on the Book Cover) where a landing is a resting thumb's
         * edge, not a finger: the real thumb's contacts flicker there, up to 3 mm in; every recorded
         * tap lands at least 5 mm in.
         */
        const val THUMB_EDGE_MM = 4f

        /** Pads that report resolution 0, by the device's vendor and product id (none known yet) or name. */
        val PAD_MM = HashMap<PadKey, PadMm>()
        /** The Book Cover's pad (Samsung EF-DX900): 110 x 70 mm, event y along the long side. */
        val PAD_MM_BY_NAME = mapOf("sec_touchpad_pogo" to PadMm(110f, 70f, true))

        /**
         * A recogniser for a device's captured touchpad, from its motion ranges ([rangeX] and [rangeY], the
         * span of x and y in units) and resolutions (units per mm; 0 when the kernel gives none). A pad with
         * no resolution and not in the table counts as 100 mm wide.
         */
        fun forPad(
            rangeX: Float, resX: Float, rangeY: Float, resY: Float,
            vendor: Int, product: Int, name: String, width: Float, settings: () -> Pad,
        ): TouchpadTaps {
            if (resX > 0f && resY > 0f) return TouchpadTaps(resX, resY, width, settings, false, rangeX / resX)
            val known = PAD_MM[PadKey(vendor, product)] ?: PAD_MM_BY_NAME[name]
            if (known != null) {
                // the long side is the event y when rotated
                val ux = rangeX / known.short; val uy = rangeY / known.long
                return TouchpadTaps(ux, uy, width, settings, known.rotated, if (known.rotated) known.long else known.short,
                    if (known.rotated) THUMB_EDGE_MM * ux else 0f)
            }
            val u = rangeX / 100f
            return TouchpadTaps(u, u, width, settings, false, 100f)
        }
    }
}
