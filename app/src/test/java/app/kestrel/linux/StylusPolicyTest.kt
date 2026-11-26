package app.kestrel.linux

import app.kestrel.linux.input.StylusPolicy
import app.kestrel.linux.input.StylusPolicy.Step
import org.junit.Assert.assertEquals
import org.junit.Test

/** Host case: with hover off Linux hears the pen only while it touches. */
class StylusPolicyTest {
    /** A pen's life through the policy: (near, touching) events; returns every state sent. */
    private fun run(hoverOn: Boolean, vararg events: Pair<Boolean, Boolean>): List<Step> {
        var sent = false
        val out = ArrayList<Step>()
        for ((n, t) in events) {
            val d = StylusPolicy.send(n, t, hoverOn, sent)
            sent = d.sent
            out += d.steps
        }
        return out
    }

    @Test fun hoverOnSendsEverything() {
        val ev = arrayOf(true to false, true to false, true to true, true to true, true to false, false to false)
        assertEquals(ev.map { Step(it.first, it.second) }, run(true, *ev))
    }

    @Test fun hoverOffSendsNothingUntilThePenTouches() {
        assertEquals(emptyList<Step>(), run(false, true to false, true to false, true to false))
    }

    @Test fun hoverOffSendsProximityInThenTheContactThenProximityOutAfterTheLift() {
        val out = run(false, true to false, true to true, true to true, true to false, true to false, false to false)
        assertEquals(
            listOf(Step(true, false), Step(true, true), Step(true, true), Step(true, false), Step(false, false)),
            out,
        )
    }

    @Test fun hoverOffAfterTheLiftTheNextHoversAreSilentAgain() {
        val out = run(false, true to true, true to false, true to false, true to false)
        assertEquals(listOf(Step(true, false), Step(true, true), Step(true, false), Step(false, false)), out)
    }

    @Test fun hoverOffACancelWhileTouchingLetsGoOnce() {
        val out = run(false, true to true, false to false, false to false)
        assertEquals(listOf(Step(true, false), Step(true, true), Step(false, false)), out)
    }

    @Test fun eachTouchGetsItsOwnProximityIn() {
        val out = run(false, true to true, true to false, true to true)
        assertEquals(listOf(Step(true, false), Step(true, true), Step(true, false), Step(false, false), Step(true, false), Step(true, true)), out)
    }
}
