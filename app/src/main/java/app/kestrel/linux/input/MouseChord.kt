package app.kestrel.linux.input

/**
 * Left and right mouse buttons held together for [HOLD_MS] open the quick panel, as a pure recogniser that the
 * forwarder feeds with every left or right press and release of a physical mouse.
 *
 * A left press goes to Linux at once. When the right joins within [JOIN_MS] the chord is on: the left is released to
 * Linux (nothing stays pressed), the right is never sent, and every release of the two is swallowed.
 * A right press is held back [RIGHT_HOLD_MS] (so a right-first chord opens no context menu): if the left joins in that
 * time it is the chord and nothing at all reaches Linux; if the right is released first, its press and release go
 * together as a click; if the time passes, the press goes then and the release later as usual.
 * [HOLD_MS] after the join the panel opens ([poll]); letting go of either button before that only ends the chord.
 * A second button that comes too late, or while a Linux app holds the pointer, is an ordinary press.
 *
 * Timers are the caller's: it asks [deadline] after every call and calls [poll] then. Times are uptime ms.
 */
class MouseChord {
    /** What the caller does for one call, in order: [sends] are (evdev button, pressed) to Linux; [open] is where to open the panel. */
    data class Result(val sends: List<Pair<Int, Boolean>> = emptyList(), val swallow: Boolean = false, val open: Pair<Float, Float>? = null)

    private enum class S { IDLE, FIRST, RIGHT_WAIT, CHORD, OPENED, GIVEN_UP, PASSED }
    private var s = S.IDLE
    private var first = 0
    private var second = 0
    private var held = 0 // bit set: LEFT, RIGHT are physically down
    private var firstAt = 0L
    private var joinedAt = 0L
    private var at = 0f to 0f

    /** When [poll] should be called (uptime ms), or null for no timer. */
    fun deadline(): Long? = when (s) {
        S.CHORD -> joinedAt + HOLD_MS
        S.RIGHT_WAIT -> firstAt + RIGHT_HOLD_MS
        else -> null
    }

    /** Opens the panel when the hold time has passed. */
    fun poll(now: Long): Result {
        if (s == S.CHORD && now >= joinedAt + HOLD_MS) { s = S.OPENED; return Result(open = at) }
        // the right stayed down alone: it is a real press now
        if (s == S.RIGHT_WAIT && now >= firstAt + RIGHT_HOLD_MS) { s = S.PASSED; return Result(listOf(RIGHT to true)) }
        return Result()
    }

    /**
     * A left or right button ([code] 0x110 or 0x111) went down at ([x], [y]). [enabled] the setting; [locked] a Linux app
     * holds the pointer in this window; [otherDown] Android says the other of the two is down (when it is not, an earlier
     * chord whose releases never came here, because the panel took the mouse, is over). When [Result.swallow] is set the
     * press does not go to Linux.
     */
    fun press(code: Int, now: Long, x: Float, y: Float, enabled: Boolean, locked: Boolean, otherDown: Boolean): Result {
        val opened = poll(now)
        if (!otherDown && s != S.IDLE) { s = S.IDLE; held = 0 }
        held = held or bit(code)
        val r = pressed(code, now, x, y, enabled, locked)
        return r.copy(sends = opened.sends + r.sends, open = opened.open)
    }

    private fun pressed(code: Int, now: Long, x: Float, y: Float, enabled: Boolean, locked: Boolean): Result {
        when (s) {
            S.IDLE -> {
                if (!enabled || locked) { s = S.PASSED; return Result(listOf(code to true)) }
                first = code; firstAt = now
                if (code == RIGHT) { s = S.RIGHT_WAIT; return Result(swallow = true) }
                s = S.FIRST
                return Result(listOf(code to true))
            }
            S.RIGHT_WAIT -> {
                if (code == RIGHT) return Result(swallow = true)
                // the left joined: nothing of the right was sent, nothing of the left is
                s = S.CHORD; first = RIGHT; second = code; joinedAt = now; at = x to y
                return Result(swallow = true)
            }
            S.FIRST -> {
                if (code == first) return Result(listOf(code to true)) // a repeat press: not expected, passes
                if (!enabled || locked || now - firstAt > JOIN_MS) { s = S.PASSED; return Result(listOf(code to true)) }
                s = S.CHORD; second = code; joinedAt = now; at = x to y
                return Result(listOf(first to false), swallow = true)
            }
            else -> return Result(swallow = s != S.PASSED, sends = if (s == S.PASSED) listOf(code to true) else emptyList())
        }
    }

    /** A left or right button went up. */
    fun release(code: Int, now: Long): Result {
        val opened = poll(now)
        held = held and bit(code).inv()
        val r = when (s) {
            // the first button's own release, still pressed in Linux
            S.FIRST -> { s = S.IDLE; Result(listOf(code to false)) }
            // a quick right click: press and release together
            S.RIGHT_WAIT -> { s = S.IDLE; Result(listOf(RIGHT to true, RIGHT to false)) }
            S.CHORD -> { s = if (held == 0) S.IDLE else S.GIVEN_UP; Result(swallow = true) }
            S.OPENED, S.GIVEN_UP -> { if (held == 0) s = S.IDLE; Result(swallow = true) }
            S.PASSED -> { if (held == 0) s = S.IDLE; Result(listOf(code to false)) }
            S.IDLE -> Result(listOf(code to false))
        }
        return Result(opened.sends + r.sends, r.swallow, opened.open)
    }

    /** Focus lost, capture lost or the setting turned off. Returns the button still pressed in Linux, if any, to release. */
    fun cancel(): Int {
        val pressed = if (s == S.FIRST) first else 0 // a waiting right was never sent
        s = S.IDLE; held = 0
        return pressed
    }

    private fun bit(code: Int) = if (code == LEFT) 1 else 2

    companion object {
        const val LEFT = 0x110
        const val RIGHT = 0x111
        /** How long the second button may come after the first and still be a chord. */
        const val JOIN_MS = 300L
        /** How long both stay down, from the second press, before the panel opens. */
        const val HOLD_MS = 450L
        /** How long a right press waits for the left before it goes to Linux. */
        const val RIGHT_HOLD_MS = 150L
        const val PREF = "mouse_chord"
    }
}
