package app.kestrel.linux

import android.view.MotionEvent.ACTION_CANCEL
import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_MOVE
import android.view.MotionEvent.ACTION_POINTER_DOWN
import android.view.MotionEvent.ACTION_POINTER_UP
import android.view.MotionEvent.ACTION_UP
import app.kestrel.linux.desktop.Trackpad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The trackpad's two-finger scroll waits 100 ms after the second finger. */
class TrackpadHoldTest {
    @Test fun scrollAllowedNeedsBoth100msAndTheSlop() {
        assertFalse(Trackpad.scrollAllowed(1000, 1099, 50f, 16f))
        assertTrue(Trackpad.scrollAllowed(1000, 1100, 50f, 16f))
        assertFalse("moved too little", Trackpad.scrollAllowed(1000, 1500, 10f, 16f))
        assertTrue(Trackpad.scrollAllowed(1000, 1100, 16f, 16f))
    }

    private data class Sent(val kind: Int, val a: Int, val b: Int, val x: Float, val y: Float, val t: Long)

    /** A touch event of fingers at (ids, positions). */
    private class Ev(override val action: Int, override val time: Long, override val index: Int, private val pts: List<Triple<Int, Float, Float>>) : Trackpad.Pointers {
        override val count get() = pts.size
        override fun id(i: Int) = pts[i].first
        override fun x(i: Int) = pts[i].second
        override fun y(i: Int) = pts[i].third
    }

    private val sent = ArrayList<Sent>()
    private val pad = Trackpad(0, { k, a, b, x, y, t -> sent += Sent(k, a, b, x, y, t) }, 2f, { false }, { 0L }).also { it.width = 1000; it.height = 1000 }

    private fun f(vararg p: Triple<Int, Float, Float>) = p.toList()
    private fun P(id: Int, x: Float, y: Float) = Triple(id, x, y)

    private val scrolls get() = sent.filter { it.kind == 3 }
    private val buttons get() = sent.filter { it.kind == 2 }

    @Test fun nothingScrollsBeforeAThirdFingerAt60msAndTheCancelLeavesNoButton() {
        pad.touch(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        pad.touch(Ev(ACTION_POINTER_DOWN, 20, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        // two fingers moving fast (60 px = 30 dp) inside the hold-back
        pad.touch(Ev(ACTION_MOVE, 40, 0, f(P(1, 100f, 460f), P(2, 300f, 460f))))
        pad.touch(Ev(ACTION_MOVE, 70, 0, f(P(1, 100f, 440f), P(2, 300f, 440f))))
        pad.touch(Ev(ACTION_POINTER_DOWN, 80, 2, f(P(1, 100f, 440f), P(2, 300f, 440f), P(3, 500f, 440f)))) // third, 60 ms after the second
        assertTrue("no scroll before the third finger: $sent", scrolls.isEmpty())
        // ThreeFinger takes the gesture: Trackpad gets a cancel copy
        pad.touch(Ev(ACTION_CANCEL, 90, 0, f()))
        assertTrue(scrolls.isEmpty())
        assertTrue("no button pressed: $sent", buttons.isEmpty())
        // later events of the swallowed touch do nothing here
        pad.touch(Ev(ACTION_MOVE, 120, 0, f(P(1, 100f, 300f), P(2, 300f, 300f))))
        pad.touch(Ev(ACTION_UP, 130, 0, f(P(1, 100f, 300f))))
        assertTrue(scrolls.isEmpty() && buttons.isEmpty())
    }

    @Test fun theScrollStartsAfter100msWithTheTravelKeptBack() {
        pad.touch(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        pad.touch(Ev(ACTION_POINTER_DOWN, 20, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        pad.touch(Ev(ACTION_MOVE, 60, 0, f(P(1, 100f, 440f), P(2, 300f, 440f))))
        assertTrue(scrolls.isEmpty())
        pad.touch(Ev(ACTION_MOVE, 120, 0, f(P(1, 100f, 400f), P(2, 300f, 400f))))
        assertEquals(1, scrolls.size)
        // 100 px of travel in all, kept back and then sent: the content follows the fingers (up = negative here, as the sign of dy)
        assertEquals(-100f / 15f, scrolls[0].y, 0.0001f)
    }

    @Test fun aThreeFingerTapAt200msIsOneMiddleClickAndAt400msNone() {
        for ((upAt, clicks) in listOf(200L to 1, 400L to 0)) {
            sent.clear()
            pad.touch(Ev(ACTION_DOWN, 1000, 0, f(P(1, 100f, 500f))))
            pad.touch(Ev(ACTION_POINTER_DOWN, 1020, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
            pad.touch(Ev(ACTION_POINTER_DOWN, 1040, 2, f(P(1, 100f, 500f), P(2, 300f, 500f), P(3, 500f, 500f))))
            pad.touch(Ev(ACTION_POINTER_UP, 1000 + upAt, 2, f(P(1, 100f, 500f), P(2, 300f, 500f), P(3, 500f, 500f))))
            pad.touch(Ev(ACTION_POINTER_UP, 1000 + upAt, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
            pad.touch(Ev(ACTION_UP, 1000 + upAt, 0, f(P(1, 100f, 500f))))
            val middle = buttons.filter { it.a == Trackpad.BTN_MIDDLE && it.b == 1 }
            assertEquals("tap lifted at $upAt ms", clicks, middle.size)
            assertTrue(scrolls.isEmpty())
        }
    }

    @Test fun aTwoFingerFlickEndingInsideTheHoldBackStillScrolls() {
        pad.touch(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        pad.touch(Ev(ACTION_POINTER_DOWN, 20, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        pad.touch(Ev(ACTION_MOVE, 50, 0, f(P(1, 100f, 440f), P(2, 300f, 440f))))
        assertTrue(scrolls.isEmpty())
        pad.touch(Ev(ACTION_POINTER_UP, 80, 1, f(P(1, 100f, 440f), P(2, 300f, 440f))))
        assertEquals("one scroll with the held travel: $sent", 1, scrolls.size)
        assertEquals(-60f / 15f, scrolls[0].y, 0.0001f)
        pad.touch(Ev(ACTION_UP, 85, 0, f(P(1, 100f, 440f))))
        assertEquals(1, scrolls.size)
        assertTrue("a scroll is no tap: $sent", buttons.isEmpty())
    }

    @Test fun theCancelCopyFlushesNothing() {
        pad.touch(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        pad.touch(Ev(ACTION_POINTER_DOWN, 20, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        pad.touch(Ev(ACTION_MOVE, 50, 0, f(P(1, 100f, 440f), P(2, 300f, 440f))))
        pad.touch(Ev(ACTION_CANCEL, 60, 0, f()))
        assertTrue(scrolls.isEmpty() && buttons.isEmpty())
    }

    @Test fun aOneFingerMoveBeforeTheSecondFingerIsNotScrollTravel() {
        pad.touch(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        pad.touch(Ev(ACTION_MOVE, 30, 0, f(P(1, 100f, 440f)))) // the first finger moved 30 dp alone
        pad.touch(Ev(ACTION_POINTER_DOWN, 40, 1, f(P(1, 100f, 440f), P(2, 300f, 440f))))
        pad.touch(Ev(ACTION_MOVE, 60, 0, f(P(1, 100f, 438f), P(2, 300f, 438f)))) // 1 dp together
        pad.touch(Ev(ACTION_POINTER_UP, 70, 1, f(P(1, 100f, 438f), P(2, 300f, 438f))))
        pad.touch(Ev(ACTION_UP, 75, 0, f(P(1, 100f, 438f))))
        assertTrue("no early scroll: $sent", scrolls.isEmpty())
    }
}
