package app.kestrel.linux.input

import android.view.MotionEvent

/**
 * What of the S Pen reaches Linux ("Hover with the S Pen"). With hover off Linux hears
 * the pen only while it touches: a proximity-in just before the first contact, the contact, and a
 * proximity-out right after the lift. With hover on every state goes through.
 */
object StylusPolicy {
    /** One pen state to send: [near] in range, [touching] on the screen. */
    data class Step(val near: Boolean, val touching: Boolean)

    /** The states to send for one pen event, in order (none: send nothing), and whether Linux now has the pen in proximity. */
    data class Decision(val steps: List<Step>, val sent: Boolean)

    /**
     * [near] / [touching] are the pen event's state, [hoverOn] the switch, [wasSent] whether
     * Linux has the pen in proximity from an earlier call.
     */
    fun send(near: Boolean, touching: Boolean, hoverOn: Boolean, wasSent: Boolean): Decision {
        if (hoverOn) return Decision(listOf(Step(near, touching)), near)
        return when {
            touching && !wasSent -> Decision(listOf(Step(true, false), Step(true, true)), true)
            touching -> Decision(listOf(Step(true, true)), true)
            // the pen is still near on the glass but not touching, or gone: Linux hears the lift, then the pen leaving
            wasSent -> Decision(if (near) listOf(Step(true, false), Step(false, false)) else listOf(Step(false, false)), false)
            else -> Decision(emptyList(), false)
        }
    }

    /** The pen event's (near, touching), or null for an action that says nothing. */
    fun state(action: Int): Pair<Boolean, Boolean>? = when (action) {
        MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> true to false
        MotionEvent.ACTION_HOVER_EXIT -> false to false
        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE, MotionEvent.ACTION_POINTER_DOWN -> true to true
        MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> true to false
        MotionEvent.ACTION_CANCEL -> false to false
        else -> null
    }
}
