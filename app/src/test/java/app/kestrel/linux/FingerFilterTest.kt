package app.kestrel.linux

import android.view.MotionEvent.ACTION_CANCEL
import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_HOVER_MOVE
import android.view.MotionEvent.ACTION_MOVE
import android.view.MotionEvent.ACTION_POINTER_DOWN
import android.view.MotionEvent.ACTION_UP
import app.kestrel.linux.desktop.Trackpad
import app.kestrel.linux.input.FingerClock
import app.kestrel.linux.input.FingerFilter
import app.kestrel.linux.input.ThreeFinger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The host cases for the Android side: palm gate and three fingers wired together, with fake pointers and a fake clock. */
class FingerFilterTest {
    private class Ev(override val action: Int, override val time: Long, override val index: Int, private val pts: List<Triple<Int, Float, Float>>) : Trackpad.Pointers {
        override val count get() = pts.size
        override fun id(i: Int) = pts[i].first
        override fun x(i: Int) = pts[i].second
        override fun y(i: Int) = pts[i].third
    }
    private fun f(vararg p: Triple<Int, Float, Float>) = p.toList()
    private fun P(id: Int, x: Float, y: Float) = Triple(id, x, y)

    private class Clock : FingerClock {
        var t = 0L
        val posted = ArrayList<Pair<Long, Runnable>>()
        override fun now() = t
        override fun postAt(at: Long, r: Runnable) { posted += at to r }
        override fun cancel(r: Runnable) { posted.removeAll { it.second === r } }
        fun advance(to: Long) {
            while (true) {
                val next = posted.filter { it.first <= to }.minByOrNull { it.first } ?: break
                posted.remove(next); t = next.first; next.second.run()
            }
            t = to
        }
    }

    private val clock = Clock()
    private val log = ArrayList<String>()
    private val delivered = ArrayList<Trackpad.Pointers>()
    private var contextCalls = 0
    private var trackpad = false
    private var lastAt: Pair<Float, Float>? = null

    private val filter = FingerFilter(
        density = 2f,
        palmOn = { true },
        scale = { 1f },
        context = { penNear -> contextCalls++; ThreeFinger.Ctx(enabled = true, penNear = penNear, plainApp = false, trackpad = trackpad) },
        deliver = { p -> delivered += p; log += "deliver ${p.action}@${p.time}" },
        cancel = { t -> log += "cancel@$t" },
        onFired = { fired, at -> log += "fired $fired"; lastAt = at },
        clock = clock,
    )

    /** What the activity does: the filter first, the path when it says no. */
    private fun feed(e: Ev) { if (!filter.filter(e)) { delivered += e; log += "deliver ${e.action}@${e.time}" } }

    @Test fun aPalmHeldASecondThenASecondContactIsDeliveredAsOfNow() {
        filter.pen(ACTION_HOVER_MOVE, 0)
        feed(Ev(ACTION_DOWN, 100, 0, f(P(1, 100f, 500f))))
        assertTrue("the palm is dropped", delivered.isEmpty())
        feed(Ev(ACTION_POINTER_DOWN, 1100, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        assertEquals(2, delivered.size)
        // the held down arrives at the second contact's time, so the path sees no 1 s long press
        assertEquals(ACTION_DOWN, delivered[0].action)
        assertEquals(1100L, delivered[0].time)
        assertEquals(1100L, delivered[1].time)
    }

    @Test fun anEdgeHoldOf700msIsNotReplayed() {
        assertFalse(FingerFilter.edgeReplays(0, 700))
        assertTrue(FingerFilter.edgeReplays(0, 300))
        assertFalse(FingerFilter.edgeReplays(0, 301))
        assertFalse(filter.replay(Ev(ACTION_DOWN, 0, 0, f(P(1, 1900f, 500f))), 700))
        assertTrue("nothing reached the path: $log", delivered.isEmpty())
    }

    @Test fun anEdgeDownReplayedInTimeReachesThePathAsOfTheSecondFinger() {
        assertTrue(filter.replay(Ev(ACTION_DOWN, 0, 0, f(P(1, 1900f, 500f))), 200))
        assertEquals(1, delivered.size)
        assertEquals(200L, delivered[0].time)
    }

    @Test fun aForwardedTouchTakenByThreeFingersIsCancelledOnceAndNothingMoreIsSent() {
        feed(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 20, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 40, 2, f(P(1, 100f, 500f), P(2, 300f, 500f), P(3, 500f, 500f))))
        assertEquals(1, log.count { it.startsWith("cancel") })
        val before = log.size
        feed(Ev(ACTION_MOVE, 60, 0, f(P(1, 100f, 470f), P(2, 300f, 470f), P(3, 500f, 470f))))
        feed(Ev(ACTION_MOVE, 80, 0, f(P(1, 100f, 400f), P(2, 300f, 400f), P(3, 500f, 400f))))
        feed(Ev(ACTION_UP, 100, 0, f(P(1, 100f, 400f))))
        assertEquals("only the swipe's action after the cancel: ${log.drop(before)}", listOf("fired SHOW"), log.drop(before))
        assertEquals(1, log.count { it.startsWith("cancel") })
    }

    @Test fun palmThenThreeFingersCancelsTheReleasedFingerFirstThenTakes() {
        filter.pen(ACTION_HOVER_MOVE, 0)
        feed(Ev(ACTION_DOWN, 100, 0, f(P(1, 100f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 120, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        // the pen is near: the third finger is no keyboard gesture, everything passes
        feed(Ev(ACTION_POINTER_DOWN, 140, 2, f(P(1, 100f, 500f), P(2, 300f, 500f), P(3, 500f, 500f))))
        assertTrue("no cancel with the pen near: $log", log.none { it.startsWith("cancel") })
        assertEquals(listOf("deliver ${ACTION_DOWN}@120", "deliver $ACTION_POINTER_DOWN@120", "deliver $ACTION_POINTER_DOWN@140"), log)
        // after the pen left, the order: a palm-less touch, three fingers, then the cancel of what went
        log.clear(); delivered.clear()
        feed(Ev(ACTION_UP, 200, 0, f(P(1, 100f, 500f))))
        filter.pen(ACTION_CANCEL, 210)
        feed(Ev(ACTION_DOWN, 1000, 0, f(P(1, 100f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 1020, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 1040, 2, f(P(1, 100f, 500f), P(2, 300f, 500f), P(3, 500f, 500f))))
        assertEquals(listOf("deliver 0@1000", "deliver $ACTION_POINTER_DOWN@1020", "cancel@1040"), log.drop(1))
    }

    @Test fun theContextIsAskedOncePerThreeFingerGestureAndNeverForADrag() {
        feed(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        for (i in 1..20) feed(Ev(ACTION_MOVE, i * 10L, 0, f(P(1, 100f, 500f + i * 5))))
        feed(Ev(ACTION_UP, 300, 0, f(P(1, 100f, 600f))))
        assertEquals(0, contextCalls)
        feed(Ev(ACTION_DOWN, 1000, 0, f(P(1, 100f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 1020, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 1040, 2, f(P(1, 100f, 500f), P(2, 300f, 500f), P(3, 500f, 500f))))
        feed(Ev(ACTION_MOVE, 1060, 0, f(P(1, 100f, 450f), P(2, 300f, 450f), P(3, 500f, 450f))))
        feed(Ev(ACTION_UP, 1100, 0, f(P(1, 100f, 450f))))
        assertEquals(1, contextCalls)
    }

    @Test fun theHoldFiresTheMenuFromTheClock() {
        feed(Ev(ACTION_DOWN, 0, 0, f(P(1, 100f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 20, 1, f(P(1, 100f, 500f), P(2, 300f, 500f))))
        feed(Ev(ACTION_POINTER_DOWN, 40, 2, f(P(1, 100f, 500f), P(2, 300f, 500f), P(3, 500f, 500f))))
        clock.advance(700)
        assertEquals(1, log.count { it == "fired MENU" })
        assertEquals("the middle of the three fingers", 300f to 500f, lastAt)
        filter.release()
        assertTrue(clock.posted.isEmpty())
    }
}
