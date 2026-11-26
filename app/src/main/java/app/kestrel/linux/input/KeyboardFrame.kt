package app.kestrel.linux.input

import android.content.Context
import android.view.MotionEvent
import android.widget.FrameLayout

/**
 * The window's frame (what [KeyRow.attach] builds) with per-finger routing for the PC keyboard. At its
 * down every finger is asked once: does a key (or the keyboard) claim
 * it? Claimed fingers go to the [Router] and nothing else; the others reach the content as if the
 * claimed ones were not there (rebuilt events: pointer ids, history, source and flags kept), so
 * `KestrelView`, the palm gate, the three-finger gestures and trackpad mode never see a key finger.
 * A gesture nothing claimed passes through untouched.
 *
 * Routing is per Android window: in per-app mode a finger landing in another Kestrel window arrives
 * there as its own `ACTION_DOWN`, so each window's frame sees only its own fingers.
 */
class KeyboardFrame(ctx: Context) : FrameLayout(ctx) {
    /** Whoever draws keys: told about the claimed fingers only. */
    interface Router {
        /** A finger landing at ([x], [y]) in this frame's pixels belongs to the keyboard. */
        fun claims(x: Float, y: Float): Boolean
        fun down(id: Int, x: Float, y: Float, t: Long)
        fun up(id: Int, t: Long)
        fun cancel(id: Int)
        /** A claimed finger moved to ([x], [y]) (the keyboard ignores it: a finger keeps the key it landed on). */
        fun move(id: Int, x: Float, y: Float, t: Long) {}
    }

    var router: Router? = null
    /** The controller that owns this frame's keyboard ([PcKeyboard.of]). */
    var keyboard: PcKeyboard? = null
    /** Views over the picture that take their own touches (the strip's buttons, the bubble): a finger on one is never claimed. */
    var childTakes: (Float, Float) -> Boolean = { _, _ -> false }
    /** The frame's size changed (the keyboard re-lays out, releasing what is held). */
    var sizeListener: ((Int, Int) -> Unit)? = null

    private val claimed = HashSet<Int>()
    /** A claim happened in this gesture: the content gets rebuilt events until the gesture ends. */
    private var rebuilding = false
    /** The content has seen an `ACTION_DOWN` and no `ACTION_UP` yet. */
    private var contentDown = false
    private var contentDownTime = 0L
    /** A finger is down on the picture right now (not one the keyboard claimed). */
    val contentTouching: Boolean get() = contentDown
    /** A pen or mouse stream the router took whole (nothing of it reaches the content). */
    private var toolClaimed = false

    private fun isFinger(e: MotionEvent) = e.getToolType(0) == MotionEvent.TOOL_TYPE_FINGER

    private fun claims(x: Float, y: Float): Boolean {
        val r = router ?: return false
        return !childTakes(x, y) && r.claims(x, y)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        sizeListener?.invoke(w, h)
    }

    /** Hover over the keys of a mouse or pen is consumed: nothing under the keyboard is hovered. */
    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean {
        if (router != null && !isFinger(e) && claims(e.x, e.y)) return true
        return super.dispatchGenericMotionEvent(e)
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        val r = router ?: return super.dispatchTouchEvent(e)
        val a = e.actionMasked
        if (!isFinger(e)) return tool(e, a, r)
        if (a == MotionEvent.ACTION_DOWN) { claimed.clear(); rebuilding = false; contentDown = false }
        if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_POINTER_DOWN) {
            val i = e.actionIndex
            if (claims(e.getX(i), e.getY(i))) {
                val id = e.getPointerId(i)
                claimed.add(id); rebuilding = true
                r.down(id, e.getX(i), e.getY(i), e.eventTime)
            }
        }
        if (!rebuilding) {
            // nothing claimed in this gesture: the original event, untouched
            if (a == MotionEvent.ACTION_DOWN) { contentDown = true; contentDownTime = e.downTime }
            if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) contentDown = false
            return super.dispatchTouchEvent(e)
        }
        return routed(e, a, r)
    }

    /** A pen or mouse: routed as a whole stream, by its down. */
    private fun tool(e: MotionEvent, a: Int, r: Router): Boolean {
        when (a) {
            MotionEvent.ACTION_DOWN -> {
                toolClaimed = claims(e.x, e.y)
                if (toolClaimed) { r.down(TOOL_ID, e.x, e.y, e.eventTime); return true }
            }
            MotionEvent.ACTION_UP -> if (toolClaimed) { toolClaimed = false; r.up(TOOL_ID, e.eventTime); return true }
            MotionEvent.ACTION_CANCEL -> if (toolClaimed) { toolClaimed = false; r.cancel(TOOL_ID); return true }
            MotionEvent.ACTION_MOVE -> if (toolClaimed) { r.move(TOOL_ID, e.x, e.y, e.eventTime); return true }
            else -> if (toolClaimed) return true
        }
        return super.dispatchTouchEvent(e)
    }

    private fun routed(e: MotionEvent, a: Int, r: Router): Boolean {
        val kept = ArrayList<Int>()
        for (i in 0 until e.pointerCount) if (e.getPointerId(i) !in claimed) kept.add(i)
        when (a) {
            MotionEvent.ACTION_CANCEL -> {
                for (id in claimed.toList()) r.cancel(id)
                claimed.clear(); rebuilding = false
                if (contentDown) { contentDown = false; return super.dispatchTouchEvent(e) }
                return true
            }
            // the first finger of the gesture was claimed (else nothing would be rebuilt)
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_POINTER_DOWN -> {
                val i = e.actionIndex
                if (e.getPointerId(i) in claimed) return true
                // the content's pointer set grows by this one, or starts again with it
                val act = if (!contentDown) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN
                return send(e, kept, act, kept.indexOf(i), e.eventTime)
            }
            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until e.pointerCount) { val id = e.getPointerId(i); if (id in claimed) r.move(id, e.getX(i), e.getY(i), e.eventTime) }
                if (kept.isEmpty() || !contentDown) return true
                return send(e, kept, MotionEvent.ACTION_MOVE, 0, null)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val i = e.actionIndex
                val id = e.getPointerId(i)
                if (id in claimed) { claimed.remove(id); r.up(id, e.eventTime); return true }
                val act = if (kept.size == 1) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP
                return send(e, kept, act, kept.indexOf(i), null)
            }
            MotionEvent.ACTION_UP -> {
                val id = e.getPointerId(0)
                val wasClaimed = id in claimed
                if (wasClaimed) { claimed.remove(id); r.up(id, e.eventTime) }
                // the last finger lifts: if it is an unclaimed one the content has it as its only pointer
                val ok = if (!wasClaimed && contentDown && kept.size == 1) send(e, kept, MotionEvent.ACTION_UP, 0, null) else true
                claimed.clear(); rebuilding = false; contentDown = false
                return ok
            }
        }
        return true
    }

    /** Rebuilds [e] with only the [kept] pointers (indices into [e]), [act] as its action at index [idx]. */
    private fun send(e: MotionEvent, kept: List<Int>, act: Int, idx: Int, downAt: Long?): Boolean {
        val n = kept.size
        val props = Array(n) { MotionEvent.PointerProperties().also { p -> e.getPointerProperties(kept[it], p) } }
        val coords = Array(n) { MotionEvent.PointerCoords().also { c -> e.getPointerCoords(kept[it], c) } }
        if (act == MotionEvent.ACTION_DOWN) { contentDown = true; contentDownTime = downAt ?: e.eventTime }
        val action = if (act == MotionEvent.ACTION_POINTER_DOWN || act == MotionEvent.ACTION_POINTER_UP) act or (idx shl MotionEvent.ACTION_POINTER_INDEX_SHIFT) else act
        val hist = if (act == MotionEvent.ACTION_MOVE) e.historySize else 0
        // oldest sample first: the event starts at it and the batch grows towards the current one
        val first = if (hist > 0) Array(n) { MotionEvent.PointerCoords().also { c -> e.getHistoricalPointerCoords(kept[it], 0, c) } } else coords
        val out = MotionEvent.obtain(contentDownTime, if (hist > 0) e.getHistoricalEventTime(0) else e.eventTime, action, n, props, first,
            e.metaState, e.buttonState, e.xPrecision, e.yPrecision, e.deviceId, e.edgeFlags, e.source, e.flags)
        if (hist > 0) {
            // the batched samples go on: `InputForwarder` sends each one as a touch
            for (h in 1 until hist) {
                val hc = Array(n) { MotionEvent.PointerCoords().also { c -> e.getHistoricalPointerCoords(kept[it], h, c) } }
                out.addBatch(e.getHistoricalEventTime(h), hc, e.metaState)
            }
            out.addBatch(e.eventTime, coords, e.metaState)
        }
        val ok = super.dispatchTouchEvent(out)
        out.recycle()
        if (act == MotionEvent.ACTION_UP) contentDown = false
        return ok
    }

    companion object {
        const val TAG = "kestrel-keyboard-frame"
        /** The pointer id a pen or mouse stream has for the router (no finger has it). */
        const val TOOL_ID = 1000
    }
}
