package app.kestrel.linux

import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_MOVE
import android.view.MotionEvent.ACTION_POINTER_DOWN
import android.view.MotionEvent.ACTION_POINTER_UP
import android.view.MotionEvent.ACTION_UP
import app.kestrel.linux.desktop.Trackpad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Trackpad mode: only a tap and a quick touch again drags; plain moving never holds the left button (bug "moving selects"). */
class TrackpadDragTest {
    private data class Sent(val kind: Int, val a: Int, val b: Int)

    private class Ev(override val action: Int, override val time: Long, override val index: Int, private val pts: List<Triple<Int, Float, Float>>) : Trackpad.Pointers {
        override val count get() = pts.size
        override fun id(i: Int) = pts[i].first
        override fun x(i: Int) = pts[i].second
        override fun y(i: Int) = pts[i].third
    }

    private val sent = ArrayList<Sent>()
    private val pad = Trackpad(0, { k, a, b, _, _, _ -> sent += Sent(k, a, b) }, 2f, { false }, { 0L }).also { it.width = 1000; it.height = 1000 }
    private fun f(vararg p: Triple<Int, Float, Float>) = p.toList()
    private fun P(id: Int, x: Float, y: Float) = Triple(id, x, y)
    private val presses get() = sent.filter { it.kind == 2 && it.b == 1 }
    private val releases get() = sent.filter { it.kind == 2 && it.b == 0 }

    private fun down(t: Long, x: Float = 500f, y: Float = 500f) = pad.touch(Ev(ACTION_DOWN, t, 0, f(P(1, x, y))))
    private fun up(t: Long, x: Float = 500f, y: Float = 500f) = pad.touch(Ev(ACTION_UP, t, 0, f(P(1, x, y))))
    private fun mv(t: Long, x: Float, y: Float) = pad.touch(Ev(ACTION_MOVE, t, 0, f(P(1, x, y))))
    private fun tap(t: Long) { down(t); up(t + 50) }
    /** A finger swipe of [steps] moves, 20 ms apart, 20 px each, from [t]. */
    private fun swipe(t: Long, steps: Int = 10): Long {
        down(t)
        for (i in 1..steps) mv(t + 20L * i, 500f + 20 * i, 500f)
        up(t + 20L * steps + 10, 500f + 20 * steps)
        return t + 20L * steps + 10
    }

    @Test fun plainSwipesNeverPressTheButton() {
        var t = 10_000L
        repeat(5) { t = swipe(t) + 400 }
        assertTrue("$sent", presses.isEmpty() && releases.isEmpty())
    }

    @Test fun swipesBackToBackAfterALongPauseAreNotDrags() {
        val end = swipe(10_000)
        swipe(end + 150) // a quick next swipe, no tap before: a plain move
        assertTrue("$sent", presses.isEmpty())
    }

    @Test fun aTapThenAMoveWithinTheWindowDragsAndReleases() {
        tap(10_000) // up at 10050
        sent.clear()
        down(10_100)
        for (i in 1..10) mv(10_100L + 20 * i, 500f + 20 * i, 500f)
        assertEquals("$sent", 1, presses.size)
        up(10_400, 700f, 500f)
        assertEquals(1, releases.size)
    }

    @Test fun aTapThenAMoveAfterTheWindowIsNoDrag() {
        for (gap in listOf(Trackpad.TAP_DRAG_MS + 50, 300L, 600L)) {
            sent.clear()
            tap(100_000 * gap)
            val t = 100_000 * gap + 50 + gap
            down(t)
            for (i in 1..10) mv(t + 20L * i, 500f + 20 * i, 500f)
            up(t + 250, 700f, 500f)
            assertTrue("gap $gap: $sent", presses.size == 1 && releases.size == 1) // the tap's own click only
        }
    }

    @Test fun aMoveRightAfterATwoFingerScrollIsNoDrag() {
        down(10_000)
        pad.touch(Ev(ACTION_POINTER_DOWN, 10_010, 1, f(P(1, 500f, 500f), P(2, 700f, 500f))))
        for (i in 1..8) pad.touch(Ev(ACTION_MOVE, 10_010L + 30 * i, 0, f(P(1, 500f, 500f - 30 * i), P(2, 700f, 500f - 30 * i))))
        pad.touch(Ev(ACTION_POINTER_UP, 10_300, 1, f(P(1, 500f, 260f), P(2, 700f, 260f))))
        up(10_310, 500f, 260f)
        sent.clear()
        swipe(10_400)
        assertTrue("$sent", presses.isEmpty())
    }

    @Test fun losingTheFocusMidDragReleasesTheButton() {
        tap(10_000)
        sent.clear()
        down(10_100)
        for (i in 1..10) mv(10_100L + 20 * i, 500f + 20 * i, 500f)
        assertEquals(1, presses.size)
        pad.cancel(10_400)
        assertEquals("button released: $sent", 1, releases.size)
        // the UP went to another window: later events do nothing
        up(10_500, 700f, 500f)
        assertEquals(1, releases.size)
    }

    @Test fun switchingTheTouchModeReleasesOnlyTheButtonThePadHolds() {
        pad.releaseAll(10_000)
        assertTrue("idle: no release (a real mouse's drag stays): $sent", sent.isEmpty())
        sent.clear()
        tap(20_000); sent.clear()
        down(20_100)
        for (i in 1..10) mv(20_100L + 20 * i, 500f + 20 * i, 500f)
        pad.releaseAll(20_400)
        assertEquals("mid-drag: the drag's release only: $sent", 1, releases.size)
        up(20_500, 700f, 500f)
        assertEquals(1, releases.size)
    }
}
