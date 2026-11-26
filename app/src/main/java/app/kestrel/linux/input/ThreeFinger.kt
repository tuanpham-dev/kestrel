package app.kestrel.linux.input

import android.view.MotionEvent
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Three-finger keyboard gestures on the Linux picture, as a pure recogniser
 * that the activities feed with every finger event. Swipe up [SWIPE_DP] shows the keyboard,
 * swipe down hides it, a hold of [HOLD_MS] within [HOLD_SLOP_DP] opens the quick panel.
 *
 * The caller sends the events to Linux as usual while [event] says [Verdict.PASS]. At the first
 * [Result.taken] it sends one touch cancel (or, in trackpad mode, a cancel copy to the trackpad)
 * if it had forwarded anything, and swallows every event until all fingers lift. Timers are the
 * caller's: it asks [deadline] after every call and calls [poll] then (a `Handler`).
 *
 * [density] is Android's (dp to px); [scale] multiplies the shared two-finger start distance
 * (12 px, the compositor's `TWO_START`) into the caller's pixels.
 */
class ThreeFinger(private val density: Float, var scale: Float = 1f) {
    /** A finger (all positions in the caller's pixels). */
    data class Pt(val id: Int, val x: Float, val y: Float)

    /**
     * [enabled] the "Three-finger keyboard gestures" switch; [penNear] the S Pen is near or left
     * within 500 ms; [plainApp] the app that last had focus is on Plain touch; [trackpad] trackpad mode.
     */
    data class Ctx(val enabled: Boolean, val penNear: Boolean, val plainApp: Boolean, val trackpad: Boolean)

    enum class Verdict { PASS, TAKEN }
    enum class Fired { SHOW, HIDE, MENU }

    /**
     * [taken] is true for the one result that switched PASS to TAKEN. [at] is the middle of the three
     * fingers (the caller's pixels) when [fired] is set: the quick panel opens there.
     */
    data class Result(val verdict: Verdict, val fired: Fired? = null, val taken: Boolean = false, val at: Pair<Float, Float>? = null)

    private enum class S { IDLE, WATCH, OBSERVE, TAKEN, PASSED }
    private var s = S.IDLE

    private var t0 = 0L
    private var t2 = 0L
    private var base2x = 0f; private var base2y = 0f; private var base2d = 0f
    private var last2x = 0f; private var last2y = 0f; private var last2d = 0f
    private val landing = HashMap<Int, Pt>()

    private var t3 = 0L
    private var tracked = emptySet<Int>()
    private var lastCx = 0f; private var lastCy = 0f
    private var dispY = 0f
    private var fired: Fired? = null
    private var holdBroken = false

    private fun reset() {
        s = S.IDLE; landing.clear(); tracked = emptySet(); fired = null; holdBroken = false; dispY = 0f
    }

    /** Whether the events of the current touch belong to the recogniser (swallow them). */
    val swallowing: Boolean get() = s == S.TAKEN

    /**
     * One finger event: [action] is the masked action, [pointers] the fingers that are down after
     * it (the one lifting is not in the list), [time] the event time in ms.
     */
    fun event(action: Int, pointers: List<Pt>, time: Long, ctx: Ctx): Result = event(action, pointers, time) { ctx }

    /** As above, with the context asked for only when the third finger lands (it may be costly to build). */
    fun event(action: Int, pointers: List<Pt>, time: Long, ctx: () -> Ctx): Result {
        val a = action
        var newly = tick(time)
        if (a == MotionEvent.ACTION_DOWN) {
            reset(); s = S.WATCH; t0 = time
            for (p in pointers) landing[p.id] = p
        } else when (s) {
            S.IDLE -> {}
            S.PASSED -> if (ended(a)) reset()
            S.WATCH -> if (watch(a, pointers, time, ctx)) newly = true
            S.OBSERVE, S.TAKEN -> when (a) {
                MotionEvent.ACTION_POINTER_DOWN -> {
                    // a fourth finger is not ours to judge in trackpad mode (Trackpad counts it)
                    if (s == S.OBSERVE && pointers.size > 3) s = S.PASSED
                    else { follow(pointers); if (s == S.OBSERVE && breached(pointers)) { s = S.TAKEN; newly = true } }
                }
                MotionEvent.ACTION_MOVE -> {
                    follow(pointers)
                    if (s == S.OBSERVE && breached(pointers)) { s = S.TAKEN; newly = true }
                }
                MotionEvent.ACTION_POINTER_UP -> { holdBroken = true; follow(pointers) }
            }
        }
        val out = if (s == S.TAKEN) {
            val f = if (ended(a)) null else fire(pointers, time)
            Result(Verdict.TAKEN, f, newly, if (f != null) lastCx to lastCy else null)
        } else Result(Verdict.PASS)
        if (ended(a)) reset()
        return out
    }

    private fun ended(a: Int) = a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL

    /** Third-finger decision and the two-finger bookkeeping before it. True when this event takes the gesture. */
    private fun watch(a: Int, pointers: List<Pt>, time: Long, context: () -> Ctx): Boolean {
        when (a) {
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { reset(); return false }
            MotionEvent.ACTION_POINTER_UP -> { s = S.PASSED; return false }
            MotionEvent.ACTION_MOVE -> { if (pointers.size == 2) snapshot2(pointers, false); return false }
            MotionEvent.ACTION_POINTER_DOWN -> {
                val n = pointers.size
                for (p in pointers) if (p.id !in landing) landing[p.id] = p
                if (n == 2) { t2 = time; snapshot2(pointers, true); return false }
                if (n != 3) { s = S.PASSED; return false }
                val ctx = context()
                val ok = ctx.enabled && !ctx.penNear && (!ctx.plainApp || ctx.trackpad) &&
                    time - t0 <= CANDIDATE_MS && !twoFingerBegun(time)
                if (!ok) { s = S.PASSED; return false }
                t3 = time
                tracked = pointers.map { it.id }.toSet()
                centroid(pointers).let { lastCx = it.first; lastCy = it.second }
                dispY = 0f; fired = null; holdBroken = false; lastN = 3
                // trackpad mode: the contact might still be the three-finger tap, which Trackpad clicks
                if (ctx.trackpad && time - t0 < TAP_MS) { s = S.OBSERVE; return false }
                s = S.TAKEN
                return true
            }
        }
        return false
    }

    private fun snapshot2(p: List<Pt>, base: Boolean) {
        val mx = (p[0].x + p[1].x) / 2; val my = (p[0].y + p[1].y) / 2
        val d = hypot(p[0].x - p[1].x, p[0].y - p[1].y)
        if (base) { base2x = mx; base2y = my; base2d = d }
        last2x = mx; last2y = my; last2d = d
    }

    /** The shared rule: the first two fingers have begun a two-finger gesture. */
    private fun twoFingerBegun(time: Long): Boolean {
        if (time - t2 < TWO_HOLD_MS) return false
        val start = TWO_START * scale
        return hypot(last2x - base2x, last2y - base2y) >= start || abs(last2d - base2d) >= start
    }

    private fun centroid(p: List<Pt>) = Pair(p.sumOf { it.x.toDouble() }.toFloat() / p.size, p.sumOf { it.y.toDouble() }.toFloat() / p.size)

    /** Accumulates the centroid's travel of the fingers of the gesture still down (a change of set rebases it). */
    private fun follow(pointers: List<Pt>) {
        val mine = pointers.filter { it.id in tracked }
        if (mine.isEmpty()) return
        val (cx, cy) = centroid(mine)
        if (mine.size == lastN) dispY += cy - lastCy
        lastN = mine.size
        lastCx = cx; lastCy = cy
        val slop = HOLD_SLOP_DP * density
        for (p in mine) landing[p.id]?.let { if (hypot(p.x - it.x, p.y - it.y) >= slop) holdBroken = true }
        if (mine.size < 3) holdBroken = true
    }
    private var lastN = 3

    private fun breached(pointers: List<Pt>): Boolean {
        val slop = HOLD_SLOP_DP * density
        return pointers.any { p -> landing[p.id]?.let { hypot(p.x - it.x, p.y - it.y) >= slop } == true }
    }

    private fun fire(pointers: List<Pt>, time: Long): Fired? {
        if (fired != null) return null
        val need = SWIPE_DP * density
        val f = when {
            pointers.count { it.id in tracked } < 3 -> null
            dispY <= -need -> Fired.SHOW
            dispY >= need -> Fired.HIDE
            !holdBroken && time - t3 >= HOLD_MS -> Fired.MENU
            else -> null
        }
        fired = f
        return f
    }

    /** Timers: the trackpad takeover at 220 ms and the hold at 600 ms. */
    private fun tick(time: Long): Boolean {
        var newly = false
        if (s == S.OBSERVE && time - t0 >= TAP_MS) { s = S.TAKEN; newly = true }
        return newly
    }

    /** When the caller should call [poll] next (uptime ms), or -1. */
    fun deadline(): Long = when {
        s == S.OBSERVE -> t0 + TAP_MS
        s == S.TAKEN && fired == null && !holdBroken -> t3 + HOLD_MS
        else -> -1L
    }

    /** The timers at [time]: the trackpad takeover and the hold. */
    fun poll(time: Long): Result {
        val newly = tick(time)
        if (s != S.TAKEN) return Result(Verdict.PASS)
        var f: Fired? = null
        if (fired == null && !holdBroken && time - t3 >= HOLD_MS) { f = Fired.MENU; fired = f }
        return Result(Verdict.TAKEN, f, newly, if (f != null) lastCx to lastCy else null)
    }

    /** What a fired gesture asks the activity to do: the activities carry these out. */
    sealed class Effect {
        object ShowKeyboard : Effect()
        object HideKeyboard : Effect()
        data class OpenPanel(val x: Float, val y: Float) : Effect()
        data class Tick(val kind: Haptics.Kind) : Effect()
    }

    companion object {
        /** The hold ticks and opens the quick panel at the fingers; the swipes show and hide the keyboard. */
        fun effects(f: Fired, at: Pair<Float, Float>): List<Effect> = when (f) {
            Fired.SHOW -> listOf(Effect.ShowKeyboard)
            Fired.HIDE -> listOf(Effect.HideKeyboard)
            Fired.MENU -> listOfNotNull(Haptics.forThreeFinger(f)?.let { Effect.Tick(it) }, Effect.OpenPanel(at.first, at.second))
        }

        const val CANDIDATE_MS = 300L
        const val TWO_HOLD_MS = 100L
        const val TWO_START = 12f
        const val TAP_MS = 220L
        const val HOLD_MS = 600L
        const val SWIPE_DP = 48f
        const val HOLD_SLOP_DP = 8f
    }
}
