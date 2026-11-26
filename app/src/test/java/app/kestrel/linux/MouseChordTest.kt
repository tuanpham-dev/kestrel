package app.kestrel.linux

import app.kestrel.linux.input.MouseChord
import app.kestrel.linux.input.MouseChord.Companion.LEFT
import app.kestrel.linux.input.MouseChord.Companion.RIGHT
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Hold left and right on a mouse for Quick actions: the press orders, timing, early release and the pointer-lock suppression. */
class MouseChordTest {
    private val c = MouseChord()
    /** Everything Linux was told, in order, as (button, pressed). */
    private val linux = ArrayList<Pair<Int, Boolean>>()
    private var opened: Pair<Float, Float>? = null

    private fun apply(r: MouseChord.Result) { linux += r.sends; if (r.open != null) opened = r.open }
    private fun press(b: Int, t: Long, enabled: Boolean = true, locked: Boolean = false, other: Boolean = false): Boolean {
        val r = c.press(b, t, 10f, 20f, enabled, locked, other); apply(r); return r.swallow
    }
    private fun release(b: Int, t: Long): Boolean { val r = c.release(b, t); apply(r); return r.swallow }
    private fun poll(t: Long) = apply(c.poll(t))
    private fun stillPressed() = linux.groupBy { it.first }.filter { g -> g.value.count { it.second } != g.value.count { !it.second } }.keys

    @Test fun aFirstClickGoesToLinuxAtOnce() {
        assertFalse(press(LEFT, 0))
        assertEquals(listOf(LEFT to true), linux)
        assertNull(c.deadline())
        assertFalse(release(LEFT, 80))
        assertEquals(listOf(LEFT to true, LEFT to false), linux)
    }

    @Test fun leftThenRightOpensAfterTheHoldAtThePointer() {
        press(LEFT, 0)
        assertTrue(press(RIGHT, 100, other = true))
        assertEquals(listOf(LEFT to true, LEFT to false), linux) // the left is let go, the right never sent
        assertEquals(100 + MouseChord.HOLD_MS, c.deadline())
        poll(100 + MouseChord.HOLD_MS - 1); assertNull(opened)
        poll(100 + MouseChord.HOLD_MS); assertEquals(10f to 20f, opened)
        assertNull(c.deadline())
        assertTrue(release(LEFT, 900)); assertTrue(release(RIGHT, 950))
        assertEquals(listOf(LEFT to true, LEFT to false), linux)
        assertTrue(stillPressed().isEmpty())
    }

    @Test fun rightThenLeftOpensAndNothingAtAllReachesLinux() {
        assertTrue(press(RIGHT, 0))
        assertTrue(linux.isEmpty())
        assertEquals(MouseChord.RIGHT_HOLD_MS, c.deadline())
        assertTrue(press(LEFT, 50, other = true))
        assertEquals(50 + MouseChord.HOLD_MS, c.deadline())
        poll(50 + MouseChord.HOLD_MS)
        assertEquals(10f to 20f, opened)
        assertTrue(release(RIGHT, 700)); assertTrue(release(LEFT, 710))
        assertTrue(linux.isEmpty())
        // and the next click is a plain one again
        assertFalse(press(LEFT, 2000)); assertFalse(release(LEFT, 2050))
        assertEquals(listOf(LEFT to true, LEFT to false), linux)
    }

    @Test fun aQuickRightClickGoesAsPressAndReleaseTogether() {
        press(RIGHT, 0)
        assertTrue(linux.isEmpty())
        release(RIGHT, 90)
        assertEquals(listOf(RIGHT to true, RIGHT to false), linux)
        assertNull(c.deadline())
    }

    @Test fun aRightHeldPastTheWindowIsPressedThenAndReleasedLater() {
        press(RIGHT, 0)
        poll(MouseChord.RIGHT_HOLD_MS - 1); assertTrue(linux.isEmpty())
        poll(MouseChord.RIGHT_HOLD_MS)
        assertEquals(listOf(RIGHT to true), linux)
        assertNull(c.deadline())
        assertFalse(release(RIGHT, 900))
        assertEquals(listOf(RIGHT to true, RIGHT to false), linux)
    }

    @Test fun aLateTimerStillSendsTheRightPressBeforeItsRelease() {
        press(RIGHT, 0)
        release(RIGHT, 400) // the handler never ran: the click is still whole
        assertEquals(listOf(RIGHT to true, RIGHT to false), linux)
    }

    @Test fun aLeftAfterTheRightWindowIsAPlainPressAfterTheRight() {
        press(RIGHT, 0)
        assertFalse(press(LEFT, 200, other = true))
        assertEquals(listOf(RIGHT to true, LEFT to true), linux)
        release(LEFT, 300); release(RIGHT, 320)
        assertEquals(listOf(RIGHT to true, LEFT to true, LEFT to false, RIGHT to false), linux)
    }

    @Test fun aRightDragWorksDelayedByTheWindow() {
        press(RIGHT, 0); poll(MouseChord.RIGHT_HOLD_MS)
        assertEquals(listOf(RIGHT to true), linux)
        release(RIGHT, 1000)
        assertEquals(RIGHT to false, linux.last())
    }

    @Test fun releasingEitherBeforeTheHoldGivesUpAndSendsNothingMore() {
        for (first in listOf(LEFT, RIGHT)) for (letGoFirst in listOf(true, false)) {
            val m = MouseChord(); val out = ArrayList<Pair<Int, Boolean>>()
            val second = if (first == LEFT) RIGHT else LEFT
            out += m.press(first, 0, 0f, 0f, true, false, false).sends
            out += m.press(second, 100, 0f, 0f, true, false, true).sends
            val a = if (letGoFirst) first else second
            val b = if (letGoFirst) second else first
            val r1 = m.release(a, 200); val r2 = m.release(b, 600)
            assertTrue(r1.swallow && r2.swallow)
            assertNull(m.poll(5000).open) // the timer finds nothing to open
            assertNull(r1.open); assertNull(r2.open)
            // a left first was clicked to Linux and let go; a right first never reached it
            assertEquals(if (first == LEFT) listOf(LEFT to true, LEFT to false) else emptyList<Pair<Int, Boolean>>(), out + r1.sends + r2.sends)
        }
    }

    @Test fun aSecondButtonTooLateIsAPlainPress() {
        press(LEFT, 0)
        assertFalse(press(RIGHT, MouseChord.JOIN_MS + 1, other = true))
        assertNull(c.deadline())
        assertEquals(listOf(LEFT to true, RIGHT to true), linux)
        assertFalse(release(RIGHT, 900)); assertFalse(release(LEFT, 950))
        assertEquals(listOf(LEFT to true, RIGHT to true, RIGHT to false, LEFT to false), linux)
    }

    @Test fun aLinuxPointerLockOrTheSwitchOffMeansNoChord() {
        for ((enabled, locked) in listOf(true to true, false to false)) {
            val m = MouseChord(); val out = ArrayList<Pair<Int, Boolean>>()
            out += m.press(LEFT, 0, 0f, 0f, enabled, locked, false).sends
            val r = m.press(RIGHT, 50, 0f, 0f, enabled, locked, true)
            assertFalse(r.swallow); out += r.sends
            assertNull(m.deadline())
            out += m.release(LEFT, 100).sends; out += m.release(RIGHT, 120).sends
            assertEquals(listOf(LEFT to true, RIGHT to true, LEFT to false, RIGHT to false), out)
        }
    }

    @Test fun aRightClickUnderALockOrWithTheSwitchOffIsNotHeldBack() {
        for ((enabled, locked) in listOf(true to true, false to false)) {
            val m = MouseChord()
            assertEquals(listOf(RIGHT to true), m.press(RIGHT, 0, 0f, 0f, enabled, locked, false).sends)
            assertNull(m.deadline())
            assertEquals(listOf(RIGHT to false), m.release(RIGHT, 50).sends)
        }
    }

    @Test fun aLockThatArrivesMidwayDoesNotBreakAChordOnItsWayToo() {
        // the lock is read when the second button joins: here none, so the chord stands
        press(LEFT, 0); assertTrue(press(RIGHT, 10, locked = false, other = true))
        assertNotNull(c.deadline())
    }

    @Test fun aStaleChordWhoseReleasesNeverCameDoesNotSwallowTheNextClick() {
        press(LEFT, 0); press(RIGHT, 10, other = true); poll(10 + MouseChord.HOLD_MS)
        assertEquals(10f to 20f, opened) // the panel took the mouse: no release arrives here
        linux.clear()
        assertFalse(press(LEFT, 5000, other = false))
        assertEquals(listOf(LEFT to true), linux)
        assertFalse(release(LEFT, 5050))
    }

    @Test fun anOverdueTimerStillOpensOnTheNextEvent() {
        press(LEFT, 0); press(RIGHT, 10, other = true)
        assertTrue(release(LEFT, 10 + MouseChord.HOLD_MS + 50)) // the handler was late: the open is not lost
        assertEquals(10f to 20f, opened)
    }

    @Test fun cancelReleasesAFirstButtonStillHeldInLinuxOnly() {
        press(LEFT, 0)
        assertEquals(LEFT, c.cancel())
        press(LEFT, 10); press(RIGHT, 20, other = true)
        assertEquals(0, c.cancel()) // the chord had already let it go
        press(RIGHT, 100)
        assertEquals(0, c.cancel()) // a waiting right was never sent
        assertNull(c.deadline())
        assertFalse(press(LEFT, 3000)) // fresh
    }

    private fun assertNotNull(v: Any?) = org.junit.Assert.assertNotNull(v)
}
