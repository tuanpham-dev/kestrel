package app.kestrel.linux.input

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import app.kestrel.linux.desktop.Trackpad

/**
 * Palm rejection: while the S Pen hovers over or touches the screen, and for
 * [AFTER_MS] after it leaves, a single finger on the Linux picture is ignored. Pure; the
 * activities feed it the pen's hover and touch events ([pen]) and every finger event
 * ([finger]), and act on the verdict. Only the Linux picture's view asks it: the handle, the
 * quick menu, the key row and the bubble never do.
 */
class PalmGate {
    enum class Verdict {
        /** Deliver as usual. */
        PASS,
        /** Ignore this event. */
        DROP,
        /** A finger already forwarded when the pen arrived: send Linux a cancel, then ignore the rest of it. */
        CANCEL_THEN_DROP,
        /**
         * A second finger arrived while the first was ignored (or cancelled): deliver the first
         * finger's down at its place and time, then pass both as a normal two-finger gesture.
         */
        RELEASE_HELD,
    }

    private var penIn = false
    private var penLeft = Long.MIN_VALUE / 2
    /** The pen lifted from the glass at this time and no hover has followed yet ([NONE]: it did not). */
    private var liftedAt = NONE

    /**
     * The pen is near (hovering or touching) at [time], or left it just now (false). [lifted]: the
     * pen's touch ended ([MotionEvent.ACTION_UP]); it counts as gone [AFTER_MS] later unless a
     * hover event follows (a pen that leaves range right at the lift sends no hover exit).
     */
    fun pen(near: Boolean, time: Long, lifted: Boolean = false) {
        if (lifted) { penIn = true; liftedAt = time; return }
        liftedAt = NONE
        if (penIn && !near) penLeft = time
        penIn = near
    }

    /** The pen is near, or left within [AFTER_MS]. */
    fun near(time: Long): Boolean {
        if (penIn) return liftedAt == NONE || time - liftedAt <= AFTER_MS
        return time - penLeft <= AFTER_MS
    }

    /** The window lost the focus: the pen's state says nothing any more. */
    fun clearPen() { penIn = false; liftedAt = NONE; penLeft = Long.MIN_VALUE / 2 }

    private var dropping = false
    private var forwarded = false
    /** The sequence has had two fingers: it passes to the end. */
    private var multi = false

    /**
     * A finger event: [action] masked, [pointerCount] the pointers in the event (the one lifting
     * included), [on] the "Ignore fingers while the S Pen is near" switch.
     */
    fun finger(action: Int, pointerCount: Int, time: Long, on: Boolean): Verdict {
        if (!on) { clear(); return Verdict.PASS }
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                clear()
                if (near(time)) { dropping = true; return Verdict.DROP }
                forwarded = true
                return Verdict.PASS
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (multi) return Verdict.PASS
                multi = true
                if (dropping) { dropping = false; return Verdict.RELEASE_HELD }
                return Verdict.PASS
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                // the pen came while this finger was down and it lifts now: no click
                val v = when {
                    dropping -> Verdict.DROP
                    !multi && forwarded && near(time) -> Verdict.CANCEL_THEN_DROP
                    else -> Verdict.PASS
                }
                clear()
                return v
            }
            else -> {
                if (multi) return Verdict.PASS
                if (dropping) return Verdict.DROP
                // the pen came while this finger was already down
                if (pointerCount == 1 && forwarded && near(time)) { dropping = true; return Verdict.CANCEL_THEN_DROP }
                return Verdict.PASS
            }
        }
    }

    private fun clear() { dropping = false; forwarded = false; multi = false }

    companion object {
        const val AFTER_MS = 500L
        private const val NONE = Long.MIN_VALUE
    }
}

/** The views a finger can land on: only the Linux picture goes through [PalmGate]. */
object PalmScope {
    enum class Target { LINUX, HANDLE, MENU, KEY_ROW, BUBBLE }

    /** The handle, the quick menu, the key row and the bubble are separate views with their own listeners and never ask the gate. */
    fun gated(target: Target): Boolean = target == Target.LINUX
}

/** Timers for [FingerFilter]: the main looper's in the app, a fake clock in tests. */
interface FingerClock {
    /** Uptime in ms. */
    fun now(): Long
    fun postAt(at: Long, r: Runnable)
    fun cancel(r: Runnable)
}

/** The main looper's [FingerClock]. */
object MainClock : FingerClock {
    private val handler = Handler(Looper.getMainLooper())
    override fun now() = SystemClock.uptimeMillis()
    override fun postAt(at: Long, r: Runnable) { handler.postAtTime(r, at) }
    override fun cancel(r: Runnable) = handler.removeCallbacks(r)
}

/**
 * The Android side of [PalmGate] and [ThreeFinger] for the Linux picture of one window: the
 * activity asks [filter] for every finger event of the picture, and delivers the event itself
 * only when it answers false. Timers run on [clock] (the main looper).
 *
 * [deliver] is the rest of the activity's finger path (trackpad or raw touch); [cancel] cancels
 * what that path got of the touch so far (a touch cancel, or a cancel copy to the trackpad).
 * [context] builds [ThreeFinger]'s context from "the pen is near"; it runs only when a third
 * finger lands (it may read files).
 */
class FingerFilter(
    density: Float,
    private val palmOn: () -> Boolean,
    private val scale: () -> Float,
    private val context: (penNear: Boolean) -> ThreeFinger.Ctx,
    private val deliver: (Trackpad.Pointers) -> Unit,
    private val cancel: (time: Long) -> Unit,
    private val onFired: (ThreeFinger.Fired, at: Pair<Float, Float>) -> Unit,
    private val clock: FingerClock = MainClock,
) {
    val palm = PalmGate()
    private val three = ThreeFinger(density)
    /** The first finger's down, kept while it may be released late (a palm, the edge strip). */
    private var firstDown: Down? = null
    /** Something of this touch went to the delivery path (so a cancel is due when we take it over). */
    private var forwarded = false

    private class Down(override val time: Long, val pid: Int, val px: Float, val py: Float) : Trackpad.Pointers {
        override val action get() = MotionEvent.ACTION_DOWN
        override val count get() = 1
        override val index get() = 0
        override fun id(i: Int) = pid
        override fun x(i: Int) = px
        override fun y(i: Int) = py
        fun at(t: Long) = Down(t, pid, px, py)
    }

    private val timer = Runnable { val n = clock.now(); result(three.poll(n), n); schedule() }

    private fun schedule() {
        clock.cancel(timer)
        val d = three.deadline()
        if (d >= 0) clock.postAt(d, timer)
    }

    /** The pen's hover and touch events (any pen event of the window's view). */
    fun pen(e: MotionEvent) = pen(e.actionMasked, e.eventTime)

    fun pen(action: Int, time: Long) {
        StylusPolicy.state(action)?.let { palm.pen(it.first, time, lifted = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP) }
    }

    /** The window lost the focus: the pen's last state is stale. */
    fun focusLost() = palm.clearPen()

    fun filter(e: MotionEvent): Boolean = filter(Trackpad.MotionPointers(e))

    /** True: the event is ours (dropped or swallowed); false: the caller delivers it. */
    fun filter(e: Trackpad.Pointers): Boolean {
        val a = e.action
        val t = e.time
        if (a == MotionEvent.ACTION_DOWN) {
            firstDown = Down(t, e.id(0), e.x(0), e.y(0)); forwarded = false
            three.scale = scale()
        }
        val v = palm.finger(a, e.count, t, palmOn())
        if (!three.swallowing) when (v) {
            PalmGate.Verdict.DROP -> return true
            PalmGate.Verdict.CANCEL_THEN_DROP -> {
                if (forwarded) cancel(t)
                forwarded = false
                return true
            }
            // the held down reaches ThreeFinger with its own time, but the path gets it as of now: a
            // palm held a second would otherwise arrive as a long press
            PalmGate.Verdict.RELEASE_HELD -> firstDown?.let { held -> if (!through(held)) deliver(held.at(t)) }
            PalmGate.Verdict.PASS -> {}
        }
        return through(e)
    }

    /**
     * A second finger landed at [now] while the first, at [down], was held in the right-edge strip:
     * replays the first finger's down through the filters (and to the path, as of [now]) when the
     * second came soon enough to make a three-finger gesture ([edgeReplays]); false when it
     * did not (the caller swallows the rest of the touch).
     */
    fun replay(down: Trackpad.Pointers, now: Long): Boolean {
        if (!edgeReplays(down.time, now)) return false
        if (!filter(down)) deliver((firstDown ?: return true).at(now))
        return true
    }

    /** One finger event through [ThreeFinger]; true when it is swallowed. */
    private fun through(e: Trackpad.Pointers): Boolean {
        val a = e.action
        val lifting = if (a == MotionEvent.ACTION_POINTER_UP) e.index else -1
        val pts = (0 until e.count).filter { it != lifting }.map { ThreeFinger.Pt(e.id(it), e.x(it), e.y(it)) }
        val r = three.event(a, if (a == MotionEvent.ACTION_UP) emptyList() else pts, e.time) { context(palm.near(e.time)) }
        result(r, e.time)
        schedule()
        if (r.verdict == ThreeFinger.Verdict.TAKEN) return true
        forwarded = a != MotionEvent.ACTION_UP && a != MotionEvent.ACTION_CANCEL
        return false
    }

    private fun result(r: ThreeFinger.Result, time: Long) {
        if (r.taken) { if (forwarded) cancel(time); forwarded = false }
        r.fired?.let { onFired(it, r.at ?: (0f to 0f)) }
    }

    /** The finger path ended (window gone): forget timers and the stored down. */
    fun release() { clock.cancel(timer); firstDown = null }

    companion object {
        /** A finger on the touchscreen (not the pen, not a mouse). */
        fun isFinger(e: MotionEvent) = e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) && e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER
        fun isPen(e: MotionEvent) = e.getToolType(0).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }

        /**
         * The edge strip's held first finger is replayed when the second lands within
         * [ThreeFinger.CANDIDATE_MS] of it (a three-finger gesture can still start); later it is not a gesture's start.
         */
        fun edgeReplays(firstDownAt: Long, secondDownAt: Long): Boolean = secondDownAt - firstDownAt <= ThreeFinger.CANDIDATE_MS

        /** [p] as a [MotionEvent] for [f]: the wrapped one, or a one-finger touch built from a stored down. */
        fun <R> withEvent(p: Trackpad.Pointers, f: (MotionEvent) -> R): R {
            if (p is Trackpad.MotionPointers) return f(p.event)
            val props = arrayOf(MotionEvent.PointerProperties().apply { id = p.id(0); toolType = MotionEvent.TOOL_TYPE_FINGER })
            val coords = arrayOf(MotionEvent.PointerCoords().apply { x = p.x(0); y = p.y(0); pressure = 1f; size = 1f })
            val e = MotionEvent.obtain(p.time, p.time, p.action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try { return f(e) } finally { e.recycle() }
        }
    }
}
