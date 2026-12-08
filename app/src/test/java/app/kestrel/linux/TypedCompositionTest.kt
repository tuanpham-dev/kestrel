package app.kestrel.linux

import app.kestrel.linux.input.TypedComposition
import org.junit.Assert.assertEquals
import org.junit.Test

class TypedCompositionTest {
    private val log = mutableListOf<String>()
    private val c = TypedComposition({ log += "BS$it" }, { log += "T:$it" })

    @Test fun growthTypesOnlyTheTail() {
        c.retype("h"); c.retype("he"); c.retype("hel")
        assertEquals(listOf("T:h", "T:e", "T:l"), log)
    }

    @Test fun correctionBackspacesTheDifference() {
        c.retype("teh"); c.retype("the")
        assertEquals(listOf("T:teh", "BS2", "T:he"), log)
    }

    @Test fun commitOfTheComposedWordTypesNothingMore() {
        c.retype("hello"); log.clear()
        c.retype("hello"); c.composing = ""
        assertEquals(emptyList<String>(), log)
    }

    @Test fun aWordComposedLetterByLetterThenCommittedWithTheSpaceTypesItOnce() {
        for (w in listOf("h", "he", "hel", "hell", "hello")) c.retype(w)
        // the keyboard ends the word and commits " " (or commits "hello " in one)
        c.retype("hello "); c.composing = ""
        assertEquals(listOf("T:h", "T:e", "T:l", "T:l", "T:o", "T: "), log)
    }

    @Test fun nothingIsPrependedAfterEnter() {
        c.retype("hello")
        c.composing = "" // Enter: the composition is final
        log.clear()
        c.retype("world")
        assertEquals(listOf("T:world"), log)
    }

    @Test fun surrogatePairsStayWhole() {
        c.retype("a😀"); log.clear()
        c.retype("ab")
        assertEquals(listOf("BS1", "T:b"), log)
    }

    @Test fun emojiReplacedByAnotherSharingTheHighSurrogate() {
        c.retype("😀"); log.clear()
        c.retype("😁")
        assertEquals(listOf("BS1", "T:😁"), log)
    }

    @Test fun shrinkToEmptyOnlyBackspaces() {
        c.retype("ab😀"); log.clear()
        c.retype("")
        assertEquals(listOf("BS3"), log)
    }

    @Test fun backspacesAreCappedAt100() {
        c.retype("x".repeat(150)); log.clear()
        c.retype("")
        assertEquals(listOf("BS100"), log)
    }

    @Test fun combiningMarkChange() {
        c.retype("e\u0301"); log.clear()
        c.retype("e\u0302")
        assertEquals(listOf("BS1", "T:\u0302"), log)
    }

    @Test fun backSpaceKeyTakesOneCodePointOfTheComposition() {
        assertEquals("a", TypedComposition.afterKey("a😀", android.view.KeyEvent.KEYCODE_DEL))
        assertEquals("", TypedComposition.afterKey("", android.view.KeyEvent.KEYCODE_DEL))
    }

    @Test fun enterTabArrowsAndDeleteEndTheComposition() {
        for (k in intArrayOf(android.view.KeyEvent.KEYCODE_ENTER, android.view.KeyEvent.KEYCODE_TAB,
            android.view.KeyEvent.KEYCODE_DPAD_LEFT, android.view.KeyEvent.KEYCODE_FORWARD_DEL))
            assertEquals("", TypedComposition.afterKey("abc", k))
        assertEquals("abc", TypedComposition.afterKey("abc", android.view.KeyEvent.KEYCODE_SHIFT_LEFT))
    }

    @Test fun deletingCodePointsBacksOneClusterAtATime() {
        c.composing = "ae\u0301"
        assertEquals(1, c.deleteBack(2)) // e + acute: one cluster
        assertEquals("a", c.composing)
        assertEquals(3, c.deleteBack(3)) // a, then two code points beyond the composition
        assertEquals("", c.composing)
    }
}
