package app.kestrel.linux.desktop

import android.view.MotionEvent
import app.kestrel.linux.Compositor
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Trackpad mode: the touchscreen drives a mouse pointer, like a laptop's touchpad.
 * - one finger moves the pointer (faster for fast swipes);
 * - tap: left click; two-finger tap: right click; three-finger tap: middle click;
 * - tap, then touch again within 200 ms and move (or hold): drag with the left button held; a quick second
 *   tap is a double click;
 * - two fingers moving: scroll (natural direction, content follows the fingers).
 * While a Linux game holds a pointer lock here, finger movement is sent as raw movement.
 *
 * Positions are view pixels; [scale] is the desktop scale (view pixels per Linux unit).
 */
class Trackpad(
    private val root: Int,
    private val send: (kind: Int, a: Int, b: Int, x: Float, y: Float, time: Long) -> Unit,
    private val density: Float,
    /** Whether a game's pointer lock holds this window's pointer (tests: no Compositor). */
    private val locked: () -> Boolean = { Compositor.captureRoot == root },
    private val clock: () -> Long = { android.os.SystemClock.uptimeMillis() },
) {
    /** The pointer, in view pixels. Follows a real mouse too, so both agree. */
    var x = -1f; private set
    var y = -1f; private set
    var width = 0; var height = 0
    var scale = 1f
    /** Pointer speed (1 = finger distance). */
    var speed = 1f
    /** The pointer moved (or appeared): redraw it. */
    var onMoved: (() -> Unit)? = null

    private val last = HashMap<Int, Pair<Float, Float>>()
    /** Where each finger touched down, and the farthest any finger got from it (taps, pinches). */
    private val start = HashMap<Int, Pair<Float, Float>>()
    private var spread = 0f
    private var downTime = 0L
    private var maxFingers = 0
    private var scrolled = false
    /** The finger moved past the dead zone: its movement now moves the pointer. */
    private var moving = false
    private var dragging = false
    /** A drag begun by a tap and a touch: its press waits until the pointer is clear of the tap (see [startDrag]). */
    private var pressWaits = false
    private var dragX = 0f
    private var dragY = 0f
    /** Touched again right after a tap: a drag if it moves (or is held), else a double click. */
    private var dragPending = false
    private var lastTapUp = 0L
    private var lastMove = 0L
    /** When the second finger landed (the hold-back's clock), and the scroll travel kept back since. */
    private var secondDownAt = 0L
    private var heldDx = 0f
    private var heldDy = 0f
    /** A gesture began with a DOWN this trackpad saw. */
    private var inGesture = false

    /** The pointer goes where the mouse or the pen put it in Linux. */
    fun mouseAt(mx: Float, my: Float) { x = mx; y = my; onMoved?.invoke() }

    private fun ensurePlaced() {
        if (x < 0 || y < 0) { x = width / 2f; y = height / 2f; moveTo(x, y, clock()) }
    }

    private fun moveTo(nx: Float, ny: Float, t: Long) {
        x = nx.coerceIn(0f, (width - 1).coerceAtLeast(0).toFloat())
        y = ny.coerceIn(0f, (height - 1).coerceAtLeast(0).toFloat())
        send(Compositor.POINTER_MOTION, 0, 0, x, y, t)
        onMoved?.invoke()
    }

    private fun button(btn: Int, pressed: Boolean, t: Long) = send(Compositor.POINTER_BUTTON, btn, if (pressed) 1 else 0, 0f, 0f, t)

    /** What this class reads of a touch event: a [MotionEvent]'s ([MotionPointers]) or a test's. */
    interface Pointers {
        val action: Int
        val time: Long
        val count: Int
        val index: Int
        fun id(i: Int): Int
        fun x(i: Int): Float
        fun y(i: Int): Float
    }

    class MotionPointers(val event: MotionEvent) : Pointers {
        override val action get() = event.actionMasked
        override val time get() = event.eventTime
        override val count get() = event.pointerCount
        override val index get() = event.actionIndex
        override fun id(i: Int) = event.getPointerId(i)
        override fun x(i: Int) = event.getX(i)
        override fun y(i: Int) = event.getY(i)
    }

    private fun track(e: Pointers, i: Int) {
        val id = e.id(i)
        last[id] = e.x(i) to e.y(i)
        start[id] = e.x(i) to e.y(i)
    }

    private fun endDrag(t: Long) {
        if (dragging) {
            // a drag that never moved clear of its tap still presses, and releases where it is
            if (pressWaits) button(BTN_LEFT, true, t)
            button(BTN_LEFT, false, t)
        }
        dragging = false; dragPending = false; pressWaits = false
    }

    fun touch(e: MotionEvent): Boolean = touch(MotionPointers(e))

    /** The window lost the focus mid-gesture (its UP will go elsewhere): a held drag button is let go, the gesture is over. */
    fun cancel(t: Long = clock()) {
        inGesture = false
        last.clear(); start.clear()
        endDrag(t)
        lastTapUp = 0
    }

    fun touch(e: Pointers): Boolean {
        val t = e.time
        if (e.action != MotionEvent.ACTION_DOWN && !inGesture) return true
        when (e.action) {
            MotionEvent.ACTION_DOWN -> {
                ensurePlaced()
                // the compositor has one pointer for every window: back to this pad's, so a tap
                // here clicks here (not where another window's pad last left it)
                moveTo(x, y, t)
                endDrag(t) // never left over from an earlier gesture
                inGesture = true
                last.clear(); start.clear(); track(e, 0)
                downTime = t; maxFingers = 1; spread = 0f; scrolled = false; moving = false; lastMove = t
                secondDownAt = 0L; heldDx = 0f; heldDy = 0f
                dragPending = t - lastTapUp < TAP_DRAG_MS
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                track(e, e.index)
                maxFingers = maxOf(maxFingers, e.count)
                if (e.count == 2) {
                    secondDownAt = t
                    // the second finger starts the two-finger gesture: travel before it counts for nothing
                    spread = 0f; heldDx = 0f; heldDy = 0f
                    for ((id, p) in last) start[id] = p
                }
                // a second finger: a scroll or a two-finger tap, not the drag a tap began
                if (dragPending) dragPending = false
            }
            MotionEvent.ACTION_MOVE -> move(e, t)
            MotionEvent.ACTION_POINTER_UP -> {
                flushHeld(t)
                val id = e.id(e.index)
                last.remove(id); start.remove(id)
            }
            MotionEvent.ACTION_UP -> {
                flushHeld(t)
                inGesture = false
                last.clear(); start.clear()
                val tap = !scrolled && spread < SLOP_DP * density && t - downTime < TAP_MS
                when {
                    dragging -> { endDrag(t); lastTapUp = 0 }
                    tap -> {
                        val btn = when (maxFingers) { 1 -> BTN_LEFT; 2 -> BTN_RIGHT; else -> BTN_MIDDLE }
                        button(btn, true, t); button(btn, false, t)
                        // the click after a tap is a double click; a third tap starts over
                        lastTapUp = if (maxFingers == 1 && !dragPending) t else 0
                        dragPending = false
                    }
                    else -> { dragPending = false; lastTapUp = 0 }
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                inGesture = false
                last.clear(); start.clear()
                endDrag(t)
                lastTapUp = 0
            }
        }
        return true
    }

    /**
     * The touch mode changed (direct touch <-> trackpad): nothing of the old mode stays held. A drag's button is let
     * go, and only a button this pad pressed: a release with no press of ours outstanding would end a real mouse's drag.
     */
    fun releaseAll(t: Long = clock()) {
        cancel(t)
    }

    /** A flick that ended inside the hold-back: its travel goes out as one scroll now (never for a cancel). */
    private fun flushHeld(t: Long) {
        if (scrolled || maxFingers != 2 || (heldDx == 0f && heldDy == 0f)) return
        if (spread < SLOP_DP * density) return
        scrolled = true
        send(Compositor.SCROLL, 1, 0, -heldDx / (SCROLL_UNIT * scale), heldDy / (SCROLL_UNIT * scale), t)
        heldDx = 0f; heldDy = 0f
    }

    private fun move(e: Pointers, t: Long) {
        // the movement of each finger since the last event, and how far each is from its start
        var sx = 0f; var sy = 0f; var n = 0
        for (i in 0 until e.count) {
            val id = e.id(i)
            val p = last[id] ?: continue
            val nx = e.x(i); val ny = e.y(i)
            sx += nx - p.first; sy += ny - p.second; n++
            last[id] = nx to ny
            start[id]?.let { (x0, y0) -> spread = maxOf(spread, hypot(nx - x0, ny - y0)) }
        }
        if (n == 0) return
        val dx = sx / n; val dy = sy / n
        val dt = (t - lastMove).coerceAtLeast(1)
        lastMove = t
        if (e.count >= 2 && !dragging) {
            // two fingers: scroll, the content following them; nothing in the first 100 ms after
            // the second landed, so that a slightly late third finger is a keyboard gesture
            if (!scrolled && !scrollAllowed(secondDownAt, t, spread, SLOP_DP * density)) { heldDx += dx; heldDy += dy; return }
            scrolled = true
            if (e.count == 2) {
                val sdx = dx + heldDx; val sdy = dy + heldDy
                send(Compositor.SCROLL, 1, 0, -sdx / (SCROLL_UNIT * scale), sdy / (SCROLL_UNIT * scale), t)
            }
            heldDx = 0f; heldDy = 0f
            return
        }
        // after a two-finger gesture, the finger left behind does not move the pointer
        if (maxFingers >= 2 && !dragging) return
        // a dead zone, so a tap clicks where the pointer was (or a hold, then moves, drags)
        if (!moving) {
            if (spread < DEAD_DP * density && t - downTime < TAP_MS) return
            moving = true
            if (dragPending) { dragPending = false; dragging = true; pressWaits = true; dragX = x; dragY = y }
            return // the withheld travel is not replayed
        }
        // faster swipes go further: up to 2.5× past ~1.2 dp/ms
        val v = hypot(dx, dy) / density / dt
        val gain = speed * (1f + ((v - 0.3f) / 0.9f).coerceIn(0f, 1.5f))
        if (locked()) {
            // a game's pointer lock: raw movement (the compositor scales it), the pointer stays put
            send(Compositor.POINTER_RELATIVE, 0, 0, dx * gain, dy * gain, t)
            return
        }
        if (abs(dx) + abs(dy) > 0f) moveTo(x + dx * gain, y + dy * gain, t)
        // The tap that began the drag was a click, so a press at the same place a moment later is a double click:
        // on a title bar that maximizes the window instead of moving it. The press waits until the pointer has
        // moved out of toolkits' double-click distance (5 px) from the tap.
        if (pressWaits && hypot(x - dragX, y - dragY) >= PRESS_CLEAR_PX * maxOf(scale, 1f)) {
            pressWaits = false
            button(BTN_LEFT, true, t)
        }
    }

    companion object {
        const val BTN_LEFT = 0x110
        const val BTN_RIGHT = 0x111
        const val BTN_MIDDLE = 0x112
        private const val TAP_MS = 220L
        /** A two-finger scroll sends nothing until this long after the second finger landed. */
        const val HOLD_BACK_MS = 100L

        /** Whether the two-finger scroll may send now: 100 ms after the second landed, and the fingers moved [slop] px. */
        fun scrollAllowed(secondDownAt: Long, now: Long, spread: Float, slop: Float): Boolean =
            now - secondDownAt >= HOLD_BACK_MS && spread >= slop
        /**
         * A touch this soon after a tap is the tap-drag's (or a double click's); later it is a plain move. Short, like a
         * laptop touchpad's (libinput 180 ms), so a click followed by moving away is not a drag that selects.
         */
        const val TAP_DRAG_MS = 200L
        private const val SLOP_DP = 8f
        private const val DEAD_DP = 2.5f
        /** Past GTK's and Clutter's double-click distance (5 px), in Linux units. */
        private const val PRESS_CLEAR_PX = 7f
        /** The compositor's scroll unit, in Linux units (it multiplies by 15). */
        private const val SCROLL_UNIT = 15f
    }
}
