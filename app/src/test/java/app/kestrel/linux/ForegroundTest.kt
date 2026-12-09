package app.kestrel.linux

import android.app.Activity
import org.junit.After
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** The activity in front is known to code made after it resumed. */
class ForegroundTest {
    @After fun tearDown() { Foreground.resumed.let { if (it != null) Foreground.paused(it) } }

    @Test fun anActivityThatResumedBeforeAnythingAskedIsFound() {
        val a = Activity()
        Foreground.resumed(a)
        assertSame(a, Foreground.resumed)
    }

    @Test fun pausingTheOtherActivityKeepsTheFront() {
        val a = Activity(); val b = Activity()
        Foreground.resumed(a)
        Foreground.resumed(b)
        Foreground.paused(a)
        assertSame(b, Foreground.resumed)
        Foreground.paused(b)
        assertNull(Foreground.resumed)
    }
}
