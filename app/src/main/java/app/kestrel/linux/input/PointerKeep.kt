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

    /**
     * The gain Android gives an uncaptured mouse. Capture switches Android's pointer speed and acceleration off and
     * reports bare counts, so the drawn pointer has to apply them itself or it is several times slower than Android's.
     * Fed with every sample of a mouse's movement; [step] is Android's pointer speed (-7 to 7).
     */
    class MouseGain {
        /** One stretch of Android 16's curve: up to [max] mm/s the gain is [base] + [reciprocal] / speed. */
        private class Segment(val max: Double, val base: Double, val reciprocal: Double)

        private val times = ArrayDeque<Long>()
        private val xs = ArrayDeque<Float>()
        private val ys = ArrayDeque<Float>()

        /** A sample at [time] (ms) starts a new movement: the mouse had stopped. */
        fun starts(time: Long): Boolean = times.isEmpty() || time - times.last() > STOPPED_MS || time < times.last()

        /** The factor for the sample ([dx], [dy]) at [time] ms; [accelerate] is Android 16's mouse acceleration switch. */
        fun gain(dx: Float, dy: Float, time: Long, step: Int, sdk: Int, accelerate: Boolean = true): Float {
            if (starts(time)) { times.clear(); xs.clear(); ys.clear() }
            times.addLast(time); xs.addLast(dx); ys.addLast(dy)
            while (time - times.first() > WINDOW_MS) { times.removeFirst(); xs.removeFirst(); ys.removeFirst() }
            // the oldest sample's own delta came before the span measured
            val span = time - times.first()
            val speed = if (span < MIN_SPAN_MS) 0.0
                else Math.hypot((xs.sum() - xs.first()).toDouble(), (ys.sum() - ys.first()).toDouble()) * 1000 / span
            return forSpeed(speed, step.coerceIn(-7, 7), sdk, accelerate).toFloat()
        }

        companion object {
            /** Android's own limit after which a pointer counts as stopped. */
            private const val STOPPED_MS = 40L
            private const val WINDOW_MS = 40L
            /** Bluetooth mice deliver samples in bursts: a shorter span says nothing about the speed. */
            private const val MIN_SPAN_MS = 5L

            // AOSP libs/input/AccelerationCurve.cpp and VelocityControl.cpp (a mouse is taken as 800 counts per inch)
            private const val MM_PER_COUNT = 25.4 / 800
            private val SENSITIVITY = intArrayOf(1, 2, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 16, 18, 20)
            private val CURVE = listOf(
                Segment(32.002, 3.19, 0.0), Segment(52.83, 4.79, -51.254),
                Segment(119.124, 7.28, -182.737), Segment(Double.POSITIVE_INFINITY, 15.04, -1107.556),
            )

            /** The factor at [speed] counts per second. */
            fun forSpeed(speed: Double, step: Int, sdk: Int, accelerate: Boolean = true): Double {
                if (sdk >= 36) {
                    if (!accelerate) return 1 + (step + 7) * 2.5 / 14
                    val mm = speed * MM_PER_COUNT
                    val s = CURVE.first { mm <= it.max }
                    return 0.64 * SENSITIVITY[step + 7] / 10 * (s.base + if (s.reciprocal == 0.0) 0.0 else s.reciprocal / mm)
                }
                // up to Android 15: 1x to 500 counts/s, rising to 3x at 3000, after the speed step's scale
                val scale = Math.pow(2.0, step / 4.0)
                return scale * (1 + 2 * ((speed * scale - 500) / 2500).coerceIn(0.0, 1.0))
            }
        }
    }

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
