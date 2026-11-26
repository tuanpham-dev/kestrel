package app.kestrel.linux

import android.view.MotionEvent
import app.kestrel.linux.input.ThreeFinger
import app.kestrel.linux.input.ThreeFinger.Fired
import app.kestrel.linux.input.ThreeFinger.Pt
import app.kestrel.linux.input.ThreeFinger.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The three-finger recogniser, every case run for direct touch and trackpad mode. */
class ThreeFingerTest {
    private val density = 2f
    private val dp = density

    /** One touch, driven the way an activity does; [trackpad] is the mode, [ctx] the rest of the context. */
    private inner class Touch(val trackpad: Boolean, var enabled: Boolean = true, var pen: Boolean = false, var plain: Boolean = false) {
        val tf = ThreeFinger(density, 1f)
        val fingers = LinkedHashMap<Int, Pt>()
        val results = ArrayList<ThreeFinger.Result>()
        val fired get() = results.mapNotNull { it.fired }
        val everTaken get() = results.any { it.verdict == Verdict.TAKEN }
        val takenCount get() = results.count { it.taken }

        private fun send(a: Int, t: Long) = tf.event(a, fingers.values.toList(), t, ThreeFinger.Ctx(enabled, pen, plain, trackpad)).also { results += it }

        fun down(id: Int, x: Float, y: Float, t: Long) {
            val first = fingers.isEmpty()
            fingers[id] = Pt(id, x, y)
            send(if (first) MotionEvent.ACTION_DOWN else MotionEvent.ACTION_POINTER_DOWN, t)
        }
        fun move(t: Long, dx: Float, dy: Float, ids: Collection<Int> = fingers.keys.toList()) {
            for (id in ids) fingers[id] = fingers[id]!!.let { Pt(id, it.x + dx, it.y + dy) }
            send(MotionEvent.ACTION_MOVE, t)
        }
        fun up(id: Int, t: Long) {
            val last = fingers.size == 1
            fingers.remove(id)
            send(if (last) MotionEvent.ACTION_UP else MotionEvent.ACTION_POINTER_UP, t)
        }
        fun poll(t: Long) { results += tf.poll(t) }
        fun liftAll(t: Long) { for (id in fingers.keys.toList()) up(id, t) }

        /** Three fingers: first at 0, second at [t2], third at [t3]. */
        fun three(t2: Long, t3: Long) {
            down(1, 100f, 500f, 0); down(2, 300f, 500f, t2); down(3, 500f, 500f, t3)
        }
    }

    private fun both(case: (Boolean) -> Unit) { case(false); case(true) }

    @Test fun threeFingersUpShowTheKeyboard() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        t.move(60, 0f, -30f); t.move(80, 0f, -40f); t.move(100, 0f, -40f)   // 110 px = 55 dp
        assertEquals(listOf(Fired.SHOW), t.fired)
        assertEquals(1, t.takenCount)
        t.move(120, 0f, -100f); t.liftAll(200)
        assertEquals("one action per gesture", listOf(Fired.SHOW), t.fired)
        assertTrue("every event of the touch is swallowed once taken", t.results.dropWhile { !it.taken }.all { it.verdict == Verdict.TAKEN })
    }

    @Test fun threeFingersDownHideIt() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        t.move(60, 0f, 60f); t.move(80, 0f, 60f)
        assertEquals(listOf(Fired.HIDE), t.fired)
    }

    @Test fun lessThan48dpDoesNothing() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        t.move(60, 0f, -40f); t.move(80, 0f, -50f)   // 90 px = 45 dp
        t.liftAll(100)
        assertTrue(t.fired.isEmpty())
    }

    @Test fun aThirdFingerAt30And60msDuringAFastSwipeGivesTheGesture() = both { tp ->
        for (third in listOf(30L, 60L)) {
            val t = Touch(tp)
            t.down(1, 100f, 500f, 0); t.down(2, 300f, 500f, 5)
            t.move(15, 0f, -20f)                      // already moving fast
            t.down(3, 500f, 480f, 5 + third)
            if (!tp) assertTrue("taken at the third landing ($third ms)", t.everTaken)
            t.move(100, 0f, -60f); t.move(120, 0f, -60f)
            assertEquals(listOf(Fired.SHOW), t.fired)
            assertTrue(t.everTaken)
        }
    }

    @Test fun aThirdFingerAfterTheScrollBeganLeavesTheScroll() = both { tp ->
        val t = Touch(tp)
        t.down(1, 100f, 500f, 0); t.down(2, 300f, 500f, 5)
        t.move(60, 0f, -10f); t.move(110, 0f, -20f)   // 30 px of midpoint travel, 105 ms after the second
        t.down(3, 500f, 400f, 125)                    // 120 ms after the second
        t.move(150, 0f, -80f); t.liftAll(300)
        assertFalse(t.everTaken)
        assertTrue(t.fired.isEmpty())
    }

    @Test fun aSlowThirdFingerAt120msWithNoScrollYetStillCounts() = both { tp ->
        val t = Touch(tp)
        t.down(1, 100f, 500f, 0); t.down(2, 300f, 500f, 5)
        t.move(60, 0f, -2f)                           // under 12 px
        t.down(3, 500f, 500f, 125)
        t.move(160, 0f, -120f)
        assertEquals(listOf(Fired.SHOW), t.fired)
    }

    @Test fun aPinchThatBeganAlsoCounts() = both { tp ->
        val t = Touch(tp)
        t.down(1, 100f, 500f, 0); t.down(2, 300f, 500f, 5)
        t.move(60, 0f, 0f, listOf(2)); t.fingers[2] = Pt(2, 330f, 500f); t.move(120, 0f, 0f)   // distance +30
        t.down(3, 500f, 500f, 200)
        t.move(260, 0f, -120f)
        assertFalse(t.everTaken)
    }

    @Test fun aThirdFingerAfter300msChangesNothing() = both { tp ->
        val t = Touch(tp)
        t.down(1, 100f, 500f, 0); t.down(2, 300f, 500f, 250); t.down(3, 500f, 500f, 310)
        t.move(360, 0f, -120f); t.liftAll(400)
        assertFalse(t.everTaken)
        assertTrue(t.fired.isEmpty())
    }

    @Test fun aThirdFingerAt300msIsStillInTime() = both { tp ->
        val t = Touch(tp)
        t.down(1, 100f, 500f, 0); t.down(2, 300f, 500f, 250); t.down(3, 500f, 500f, 300)
        t.move(360, 0f, -120f)
        assertEquals(listOf(Fired.SHOW), t.fired)
    }

    @Test fun theSwitchOffMeansNoCaseFires() = both { tp ->
        val t = Touch(tp, enabled = false); t.three(20, 40)
        t.move(60, 0f, -120f); t.poll(700); t.move(720, 0f, 120f); t.liftAll(800)
        assertFalse(t.everTaken)
        assertTrue(t.fired.isEmpty())
        val h = Touch(tp, enabled = false); h.three(20, 40); h.poll(700); h.liftAll(800)
        assertTrue(h.fired.isEmpty())
    }

    @Test fun aPenNearMeansNoKeyboardGesture() = both { tp ->
        val t = Touch(tp, pen = true); t.three(20, 40)
        t.move(60, 0f, -120f); t.poll(700); t.liftAll(800)
        assertFalse(t.everTaken)
        assertTrue(t.fired.isEmpty())
    }

    @Test fun aPlainAppGetsTheThreeFingersInDirectTouchOnly() {
        val d = Touch(false, plain = true); d.three(20, 40); d.move(60, 0f, -120f)
        assertFalse(d.everTaken); assertTrue(d.fired.isEmpty())
        val tp = Touch(true, plain = true); tp.three(20, 40); tp.move(60, 0f, -120f)
        assertEquals(listOf(Fired.SHOW), tp.fired)
    }

    @Test fun aHoldOpensTheMenuOnceAt600ms() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        t.move(100, 0f, 3f)                               // 1.5 dp
        if (tp) { assertEquals(220L, t.tf.deadline()); t.poll(220) }
        assertEquals(640L, t.tf.deadline())               // the third landing + 600
        t.poll(639); assertTrue(t.fired.isEmpty())
        t.poll(640)
        assertEquals(listOf(Fired.MENU), t.fired)
        assertEquals(-1L, t.tf.deadline())
        t.poll(700); t.liftAll(800)
        assertEquals("the hold is one action", listOf(Fired.MENU), t.fired)
    }

    @Test fun theHoldCarriesTheMiddleOfTheThreeFingers() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        t.move(100, 0f, 3f)
        if (tp) t.poll(220)
        t.poll(640)
        // fingers at x 100, 300, 500 and y 500, all moved down by 3
        assertEquals(300f to 503f, t.results.first { it.fired == Fired.MENU }.at)
        assertEquals("only a fired result has a place", null, t.results.first { it.fired == null }.at)
    }

    @Test fun movingPast8dpBreaksTheHold() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        t.move(100, 0f, 17f)                              // 8.5 dp
        t.poll(700)
        assertTrue(t.fired.isEmpty())
        t.liftAll(800)
    }

    @Test fun aFingerLiftingBreaksTheHold() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        if (tp) t.poll(220)
        t.up(3, 400); t.poll(700)
        assertTrue(t.fired.isEmpty())
    }

    @Test fun aHoldFollowedBySwipeFiresOnlyTheSwipe() = both { tp ->
        val t = Touch(tp); t.three(20, 40)
        t.poll(640)
        t.move(700, 0f, -120f)
        assertEquals(listOf(Fired.MENU), t.fired)
    }

    @Test fun theTrackpadTapPassesAndIsNeverTaken() {
        val t = Touch(true); t.three(20, 40)
        t.move(100, 1f, 1f)
        t.poll(150)
        t.liftAll(200)
        assertFalse(t.everTaken)
        assertTrue(t.fired.isEmpty())
        assertEquals(-1L, t.tf.deadline())
    }

    @Test fun aSlowerTrackpadContactIsTakenAt220AndDoesNothing() {
        val t = Touch(true); t.three(20, 40)
        t.poll(219); assertFalse(t.everTaken)
        t.liftAll(400)
        assertTrue(t.everTaken)
        assertEquals(1, t.takenCount)
        assertTrue(t.fired.isEmpty())
    }

    @Test fun aTrackpadLiftAtExactly220IsNoTap() {
        val t = Touch(true); t.three(20, 40)
        t.liftAll(220)
        assertTrue(t.everTaken)
    }

    @Test fun aTrackpadContactThatMovesPast8dpIsTakenThere() {
        val t = Touch(true); t.three(20, 40)
        t.move(100, 0f, -20f)                             // 10 dp
        assertEquals(1, t.takenCount)
        t.move(140, 0f, -80f)
        assertEquals(listOf(Fired.SHOW), t.fired)
    }

    @Test fun inDirectTouchAThreeFingerTapDoesNothingAndSendsNothingMore() {
        val t = Touch(false); t.three(20, 40)
        t.liftAll(100)
        assertEquals(1, t.takenCount)
        assertTrue(t.fired.isEmpty())
    }

    @Test fun aNewTouchStartsFresh() = both { tp ->
        val t = Touch(tp); t.three(20, 40); t.move(60, 0f, -120f); t.liftAll(100)
        assertEquals(listOf(Fired.SHOW), t.fired)
        t.three(120, 140)
        t.results.clear()
        t.move(160, 0f, 120f)
        assertEquals(listOf(Fired.HIDE), t.fired)
    }

    @Test fun twoFingersAloneAreNeverTaken() = both { tp ->
        val t = Touch(tp)
        t.down(1, 100f, 500f, 0); t.down(2, 300f, 500f, 20)
        t.move(100, 0f, -120f); t.poll(700); t.liftAll(800)
        assertFalse(t.everTaken)
        assertNull(t.results.firstOrNull { it.fired != null })
    }
}
