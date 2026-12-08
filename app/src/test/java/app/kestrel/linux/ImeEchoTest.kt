package app.kestrel.linux

import app.kestrel.linux.input.ImeEcho
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImeEchoTest {
    private var now = 0L
    private val e = ImeEcho { now }
    private var cur = "" to 0

    // as the bridge does: sending sets Linux's text, an applied report replaces it
    private fun send(text: String, cursor: Int) { e.sent(text, cursor); cur = text to cursor }
    private fun rx(text: String, cursor: Int): Boolean {
        val apply = e.received(text, cursor, cur.first, cur.second)
        if (apply) cur = text to cursor
        return apply
    }

    @Test fun theEchoOfTheOnlyUpdateIsApplied() {
        send("h", 1)
        assertTrue(rx("h", 1))
        assertEquals(0, e.pending)
    }

    @Test fun anOlderUpdatesEchoIsSkippedAndTheLatestsApplied() {
        send("h", 1); send("he", 2)
        assertFalse(rx("h", 1))
        assertEquals(1, e.pending)
        assertTrue(rx("he", 2))
    }

    @Test fun aLateEchoAfterTheNextUpdateWasSent() {
        send("h", 1)
        send("he", 2) // sent before the first echo arrived
        assertFalse(rx("h", 1))
        send("hel", 3)
        assertFalse(rx("he", 2))
        assertTrue(rx("hel", 3))
    }

    @Test fun aSecondEchoOfTheSameUpdateIsHarmless() {
        send("h", 1)
        assertTrue(rx("h", 1))
        assertTrue(rx("h", 1)) // not an update of ours: Linux's text, the same as ours
        assertEquals(0, e.pending)
    }

    @Test fun updatesThatAreNeverEchoedDoNotSwallowALaterReport() {
        // Chromium's address bar reports nothing for six updates, then its own change
        for (i in 1..6) send("hello".take(i.coerceAtMost(5)), i.coerceAtMost(5))
        assertTrue("Linux's own text is applied", rx("hello.org", 9))
        assertEquals(0, e.pending)
        assertTrue(rx("hello.org", 9))
    }

    @Test fun anEchoOfTheLatestClearsTheEarlierOnesThatNeverCame() {
        send("a", 1); send("ab", 2); send("abc", 3)
        assertTrue(rx("abc", 3))
        assertEquals(0, e.pending)
        assertTrue(rx("abcd", 4))
    }

    @Test fun updatesWithTheSameTextAreEchoedOneByOne() {
        // preedit-only updates leave the committed text as it was
        send("", 0); send("", 0); send("", 0)
        assertFalse(rx("", 0))
        assertFalse(rx("", 0))
        assertTrue(rx("", 0))
        assertEquals(0, e.pending)
    }

    @Test fun differentTextAfterAnUpdateIsLinuxsOwnChange() {
        send("hello", 5)
        assertTrue(rx("hello world", 11))
        assertEquals(0, e.pending)
    }

    @Test fun resetForgetsWhatWasSent() {
        send("x", 1); e.reset()
        assertEquals(0, e.pending)
        assertTrue(rx("x", 1))
    }

    @Test fun theBacklogIsBounded() {
        for (i in 1..100) send("t$i", i)
        assertEquals(16, e.pending)
    }

    @Test fun fiveIdenticalPreeditsEchoedAroundACommitNeverApplyAnOldEcho() {
        for (i in 1..3) send("a", 1)
        assertFalse(rx("a", 1))
        send("a", 1); send("a", 1)
        send("ab", 2) // the commit
        val applied = (1..4).map { rx("a", 1) }
        assertEquals(listOf(false, false, false, false), applied)
        assertEquals(1, e.pending)
        assertTrue(rx("ab", 2))
        assertEquals(0, e.pending)
    }

    @Test fun aReportEqualToTheCurrentTextIsNotLinuxsOwnChange() {
        send("a", 1)
        cur = "ab" to 2 // Linux's text moved on without an update in the queue (a key press)
        assertTrue(e.received("ab", 2, cur.first, cur.second))
        assertEquals("the waiting update stays", 1, e.pending)
        assertTrue("a different text is Linux's own change", e.received("x", 1, cur.first, cur.second))
        assertEquals(0, e.pending)
    }

    @Test fun aToBToAEchoesAreMatchedInOrder() {
        send("a", 1); send("b", 1); send("a", 1)
        assertFalse(rx("a", 1))
        assertEquals(2, e.pending)
        assertFalse(rx("b", 1))
        assertEquals(1, e.pending)
        assertTrue(rx("a", 1))
        assertEquals(0, e.pending)
    }

    @Test fun aClearAfterACoalescedEchoIsNotSwallowedByAnOlderUpdate() {
        send("a", 1); send("", 0); send("a", 1)
        assertFalse(rx("a", 1)) // one report for the three updates
        now += 1500 // the app clears the field later on
        assertTrue("the clear is Linux's own change", rx("", 0))
        assertEquals(0, e.pending)
    }

    @Test fun anUpdateWithoutAnEchoIsForgottenAfterAWhile() {
        send("x", 1)
        now += 1500
        assertEquals(1, e.pending)
        assertTrue(rx("x", 1))
        assertEquals(0, e.pending)
    }
}
