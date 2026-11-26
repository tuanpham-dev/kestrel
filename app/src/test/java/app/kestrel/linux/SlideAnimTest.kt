package app.kestrel.linux

import app.kestrel.linux.input.SlideAnim
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SlideAnimTest {
    @Test fun startsAtFromAndEndsAtTo() {
        assertEquals(-300f, SlideAnim.lerp(-300f, 0f, 0f), 0f)
        assertEquals(0f, SlideAnim.lerp(-300f, 0f, 1f), 0f)
    }

    @Test fun halfWayIsTheMiddle() = assertEquals(0.8f, SlideAnim.lerp(1f, 0.6f, 0.5f), 0.0001f)

    @Test fun fractionIsClamped() {
        assertEquals(10f, SlideAnim.lerp(0f, 10f, 1.5f), 0f)
        assertEquals(0f, SlideAnim.lerp(0f, 10f, -0.2f), 0f)
    }

    @Test fun retargetMidWalkKeepsTheValueOnScreen() {
        // on screen 40 at 50% of a walk, now going to 100: lerp from the remapped start gives 40 at 50% again
        val from = SlideAnim.remap(40f, 100f, 0.5f)
        assertEquals(40f, SlideAnim.lerp(from, 100f, 0.5f), 0.0001f)
        assertEquals(100f, SlideAnim.lerp(from, 100f, 1f), 0.0001f)
    }

    @Test fun retargetAtTheStartIsTheValueItself() = assertEquals(7f, SlideAnim.remap(7f, 100f, 0f), 0f)

    @Test fun retargetAtTheEndIsTheTarget() = assertEquals(100f, SlideAnim.remap(55f, 100f, 1f), 0f)

    @Test fun retargetWalksMonotonicallyToTheNewTarget() {
        val from = SlideAnim.remap(-120f, 0f, 0.25f)
        var last = -120f
        for (i in 25..100 step 5) {
            val v = SlideAnim.lerp(from, 0f, i / 100f)
            assertTrue("step $i: $v after $last", v >= last - 1e-3f)
            last = v
        }
        assertEquals(0f, last, 1e-3f)
    }
}
