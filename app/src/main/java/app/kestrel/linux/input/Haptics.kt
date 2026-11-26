package app.kestrel.linux.input

import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Haptic ticks for the touch gestures and the controls beside them. One place decides
 * which feedback each moment gets; Android's own touch-feedback setting is honoured because the
 * ticks go through `performHapticFeedback` without flags.
 */
object Haptics {
    enum class Kind { RIGHT_CLICK, DRAG_START, NAV, HANDLE_TAP, HANDLE_DRAG, KEY, KEY_LOCK }

    /** Tests: receives every tick instead of the view. */
    var sink: ((Kind) -> Unit)? = null

    fun constant(kind: Kind): Int = when (kind) {
        Kind.RIGHT_CLICK, Kind.KEY_LOCK -> HapticFeedbackConstants.LONG_PRESS
        Kind.KEY -> HapticFeedbackConstants.KEYBOARD_TAP
        Kind.DRAG_START, Kind.NAV, Kind.HANDLE_TAP, Kind.HANDLE_DRAG -> HapticFeedbackConstants.CONTEXT_CLICK
    }

    fun tick(view: View?, kind: Kind) {
        val s = sink
        if (s != null) { s(kind); return }
        view?.performHapticFeedback(constant(kind))
    }

    /** The shell's tick file (a swipe took Home or Apps): the file name written in the run directory. */
    fun tickFor(fileName: String?): Kind? = if (fileName == "tick") Kind.NAV else null

    /** The three-finger gesture that fired: only the hold (the quick menu opening) ticks. */
    fun forThreeFinger(f: ThreeFinger.Fired): Kind? = if (f == ThreeFinger.Fired.MENU) Kind.NAV else null

    /** The compositor's tick (`Compositor.onGesture` kind 2): [a] 0 right-click, 1 drag start. */
    fun fromCompositor(a: Int): Kind = if (a == 1) Kind.DRAG_START else Kind.RIGHT_CLICK

    /**
     * The quick-menu handle: a finger that moves past [slop] starts a drag (one tick, when it
     * starts); one that lifts without having dragged is a tap (one tick).
     */
    object Handle {
        /** A move of [travel] px; [dragging] is whether the drag already started. Null: no tick. */
        fun onMove(dragging: Boolean, travel: Float, slop: Float): Kind? =
            if (!dragging && travel > slop) Kind.HANDLE_DRAG else null

        fun onUp(dragged: Boolean): Kind? = if (dragged) null else Kind.HANDLE_TAP

        /**
         * One finger on the handle, as the activity's touch listener drives it: [down], every
         * [move] (rawY), then [up]; the listener ticks whatever they return.
         */
        class Tracker(private val slop: Float) {
            private var downY = 0f
            var dragging = false
                private set

            fun down(rawY: Float) { downY = rawY; dragging = false }

            /** The tick for this move (once, when it passes the slop); [dragging] is true from then on. */
            fun move(rawY: Float): Kind? {
                val travel = Math.abs(rawY - downY)
                if (!dragging && travel <= slop) return null
                val k = onMove(dragging, travel, slop)
                dragging = true
                return k
            }

            /** How far the handle follows the finger. */
            fun offset(rawY: Float) = rawY - downY

            /** The lift: a tap ticks, the end of a drag does not. */
            fun up(): Kind? = onUp(dragging)
        }
    }
}
