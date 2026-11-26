package app.kestrel.linux.input

/**
 * "Keep pointer in Linux": while the setting is on and the desktop window has focus, Kestrel asks
 * Android to capture the mouse and the hardware touchpad, so Android's own pointer and its bars stay away, and draws
 * the pointer itself. The pure parts live here: when to capture, the drawn pointer's position, the Ctrl+Alt chord that
 * turns the setting off and the mouse speed.
 */
object PointerKeep {
    /** The `desktop` preferences key, shared by all systems, off by default. */
    const val PREF = "pointer_keep"
    const val LINE = "Android's bars don't appear at the screen edges. Use touch or Ctrl+Alt to get out."
    const val KEPT_MESSAGE = "Pointer kept in Linux · touch or Ctrl+Alt to get out"
    const val RELEASED_MESSAGE = "Pointer released"

    /**
     * Pointer capture is wanted: a Linux app's own lock in this window, or the setting on a focused desktop window. [uiOver]:
     * Kestrel's own quick panel, quick menu or a failure screen is over the picture, so the mouse must reach it (a Linux
     * lock still holds: letting it go would end the app's lock).
     */
    fun wantCapture(settingOn: Boolean, isDesktopWindow: Boolean, hasFocus: Boolean, linuxLockHere: Boolean, uiOver: Boolean = false): Boolean =
        linuxLockHere || (settingOn && isDesktopWindow && hasFocus && !uiOver)

    enum class Mode {
        /** A Linux app holds the pointer: raw relative motion goes to it. */
        RELATIVE,
        /** Kestrel draws the pointer: motion moves [Pos] and goes on as absolute positions. */
        DRAWN,
    }

    fun mode(linuxLockHere: Boolean): Mode = if (linuxLockHere) Mode.RELATIVE else Mode.DRAWN

    /** Android's pointer-speed step (-7 to 7) as a factor, the same steps as the touchpad's. */
    fun mouseSpeed(androidStep: Int): Float = Math.pow(1.2, androidStep.toDouble()).toFloat()

    /** The drawn pointer's position, kept inside a [w] x [h] picture. */
    class Pos(var w: Int, var h: Int) {
        var x = Float.NaN; private set
        var y = Float.NaN; private set

        /** Where it is, or the centre when it has never been placed. */
        val placed: Boolean get() = !x.isNaN()

        /** Puts it at the last known pointer position (ignored when [px] is negative: none known). */
        fun seed(px: Float, py: Float) {
            if (px >= 0f && py >= 0f) { x = px.coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat()); y = py.coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat()) }
        }

        /** Moves it by ([dx], [dy]) times [speed], stopping at the edges; the new position. */
        fun move(dx: Float, dy: Float, speed: Float): Pair<Float, Float> {
            if (!placed) { x = (w - 1) / 2f; y = (h - 1) / 2f }
            x = (x + dx * speed).coerceIn(0f, (w - 1).coerceAtLeast(0).toFloat())
            y = (y + dy * speed).coerceIn(0f, (h - 1).coerceAtLeast(0).toFloat())
            return x to y
        }
    }

    /**
     * Ctrl and Alt (either of each) pressed together and released with no other key down at any point in between.
     * Fed with every key's evdev code and whether it went down; [key] is true exactly when the last key of such a chord
     * came up.
     */
    class CtrlAlt {
        private val down = HashSet<Int>()
        private var ctrl = false
        private var alt = false
        private var other = false

        fun key(code: Int, isDown: Boolean): Boolean {
            if (isDown) {
                // a key already held when the chord starts counts as another key too
                if (code in CTRL) ctrl = true else if (code in ALT) alt = true else other = true
                down.add(code)
                return false
            }
            if (!down.remove(code)) return false
            if (down.isNotEmpty()) return false
            val hit = ctrl && alt && !other
            ctrl = false; alt = false; other = false
            return hit
        }

        /** A pointer button or the wheel was used: a chord in progress is no longer Ctrl and Alt alone. */
        fun pointerUsed() { if (down.isNotEmpty()) other = true }

        /** Focus left: a half-seen chord is forgotten. */
        fun reset() { down.clear(); ctrl = false; alt = false; other = false }

        companion object {
            val CTRL = setOf(29, 97)
            val ALT = setOf(56, 100)
        }
    }

    /** The one chord watcher of the desktop window, fed by the activity and by the accessibility key path. */
    val ctrlAlt = CtrlAlt()
}
