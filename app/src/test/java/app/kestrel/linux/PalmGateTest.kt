package app.kestrel.linux

import android.view.MotionEvent.ACTION_CANCEL
import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_MOVE
import android.view.MotionEvent.ACTION_POINTER_DOWN
import android.view.MotionEvent.ACTION_POINTER_UP
import android.view.MotionEvent.ACTION_UP
import app.kestrel.linux.input.PalmGate
import app.kestrel.linux.input.PalmGate.Verdict.CANCEL_THEN_DROP
import app.kestrel.linux.input.PalmGate.Verdict.DROP
import app.kestrel.linux.input.PalmGate.Verdict.PASS
import app.kestrel.linux.input.PalmGate.Verdict.RELEASE_HELD
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The palm gate's decisions, without Android. */
class PalmGateTest {
    private fun gate() = PalmGate()

    @Test fun aSingleFingerWhilePenIsNearIsDropped() {
        val g = gate(); g.pen(true, 0)
        assertEquals(DROP, g.finger(ACTION_DOWN, 1, 10, true))
        assertEquals(DROP, g.finger(ACTION_MOVE, 1, 20, true))
        assertEquals(DROP, g.finger(ACTION_UP, 1, 30, true))
    }

    @Test fun aFingerWorksWithNoPen() {
        val g = gate()
        assertEquals(PASS, g.finger(ACTION_DOWN, 1, 10, true))
        assertEquals(PASS, g.finger(ACTION_MOVE, 1, 20, true))
        assertEquals(PASS, g.finger(ACTION_UP, 1, 30, true))
    }

    @Test fun aFingerAlreadyDownWhenThePenArrivesIsCancelledOnce() {
        val g = gate()
        assertEquals(PASS, g.finger(ACTION_DOWN, 1, 0, true))
        g.pen(true, 50)
        assertEquals(CANCEL_THEN_DROP, g.finger(ACTION_MOVE, 1, 60, true))
        assertEquals(DROP, g.finger(ACTION_MOVE, 1, 70, true))
        assertEquals(DROP, g.finger(ACTION_UP, 1, 80, true))
    }

    @Test fun aFingerLiftingRightAfterThePenArrivedIsCancelledNotClicked() {
        val g = gate()
        g.finger(ACTION_DOWN, 1, 0, true); g.pen(true, 50)
        assertEquals(CANCEL_THEN_DROP, g.finger(ACTION_UP, 1, 60, true))
    }

    @Test fun aSecondFingerReleasesTheFirstAndBothPass() {
        val g = gate(); g.pen(true, 0)
        assertEquals(DROP, g.finger(ACTION_DOWN, 1, 10, true))
        assertEquals(RELEASE_HELD, g.finger(ACTION_POINTER_DOWN, 2, 40, true))
        assertEquals(PASS, g.finger(ACTION_MOVE, 2, 50, true))
        assertEquals(PASS, g.finger(ACTION_POINTER_UP, 2, 60, true))
        // one finger left of the two-finger gesture: still part of it
        assertEquals(PASS, g.finger(ACTION_MOVE, 1, 70, true))
        assertEquals(PASS, g.finger(ACTION_UP, 1, 80, true))
    }

    @Test fun aCancelledFingerAndASecondOneAlsoMakeATwoFingerGesture() {
        val g = gate()
        g.finger(ACTION_DOWN, 1, 0, true); g.pen(true, 50)
        assertEquals(CANCEL_THEN_DROP, g.finger(ACTION_MOVE, 1, 60, true))
        assertEquals(RELEASE_HELD, g.finger(ACTION_POINTER_DOWN, 2, 70, true))
        assertEquals(PASS, g.finger(ACTION_MOVE, 2, 80, true))
    }

    @Test fun fingersWorkAgain500msAfterThePenLeaves() {
        val g = gate(); g.pen(true, 0); g.pen(false, 1000)
        assertTrue(g.near(1500))
        assertEquals(DROP, g.finger(ACTION_DOWN, 1, 1500, true))
        g.finger(ACTION_UP, 1, 1510, true)
        assertFalse(g.near(1501))
        assertEquals(PASS, g.finger(ACTION_DOWN, 1, 1501, true))
    }

    @Test fun withTheSwitchOffFingersAlwaysWork() {
        val g = gate(); g.pen(true, 0)
        assertEquals(PASS, g.finger(ACTION_DOWN, 1, 10, false))
        assertEquals(PASS, g.finger(ACTION_MOVE, 1, 20, false))
        assertEquals(PASS, g.finger(ACTION_UP, 1, 30, false))
        // the pen's nearness is still known for the three-finger rule
        assertTrue(g.near(30))
    }

    @Test fun aCancelEndsTheSequence() {
        val g = gate(); g.pen(true, 0)
        assertEquals(DROP, g.finger(ACTION_DOWN, 1, 10, true))
        assertEquals(DROP, g.finger(ACTION_CANCEL, 1, 20, true))
        g.pen(false, 30)
        assertEquals(PASS, g.finger(ACTION_DOWN, 1, 700, true))
    }

    @Test fun penHoverUpdatesNearness() {
        val g = gate()
        assertFalse(g.near(0))
        g.pen(true, 10); assertTrue(g.near(5000))
        g.pen(false, 6000); assertTrue(g.near(6500)); assertFalse(g.near(6501))
    }

    @Test fun aPenLiftWithNoHoverAfterItCountsAsGone() {
        val g = gate(); g.pen(true, 0); g.pen(true, 100, lifted = true)
        assertTrue(g.near(150))
        assertTrue("500 ms after the lift", g.near(600))
        assertFalse("then gone, not stuck", g.near(601))
        assertFalse(g.near(60_000))
        assertEquals(PASS, g.finger(ACTION_DOWN, 1, 60_000, true))
    }

    @Test fun aHoverAfterTheLiftKeepsThePenNear() {
        val g = gate(); g.pen(true, 0); g.pen(true, 100, lifted = true); g.pen(true, 110)
        assertTrue(g.near(5000))
        g.pen(false, 5100); assertFalse(g.near(5601))
    }

    @Test fun losingTheWindowFocusClearsThePen() {
        val g = gate(); g.pen(true, 0)
        g.clearPen()
        assertFalse(g.near(10))
    }

    @Test fun onlyTheLinuxPictureIsGated() {
        for (t in app.kestrel.linux.input.PalmScope.Target.values())
            assertEquals(t.name, t == app.kestrel.linux.input.PalmScope.Target.LINUX, app.kestrel.linux.input.PalmScope.gated(t))
    }
}
