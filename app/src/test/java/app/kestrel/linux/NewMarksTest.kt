package app.kestrel.linux

import app.kestrel.linux.ui.settings.NewMarks
import org.junit.Assert.assertEquals
import org.junit.Test

/** Which rows carry the New mark. */
class NewMarksTest {
    @Test fun firstVisitEverMarksNothingAndRemembersEverything() {
        val r = NewMarks.update(null, listOf("firefox", "vlc"), emptySet())
        assertEquals(setOf("firefox", "vlc"), r.seen)
        assertEquals(emptySet<String>(), r.marked)
    }

    @Test fun anIdNotRememberedIsMarkedAndThenRemembered() {
        val r = NewMarks.update(setOf("firefox", "vlc"), listOf("firefox", "vlc", "kestrel-test"), emptySet())
        assertEquals(setOf("kestrel-test"), r.marked)
        assertEquals(setOf("firefox", "vlc", "kestrel-test"), r.seen)
    }

    @Test fun theSecondVisitShowsNoMark() {
        val first = NewMarks.update(setOf("firefox"), listOf("firefox", "kestrel-test"), emptySet())
        // a new page instance starts with no marks and the remembered set
        val second = NewMarks.update(first.seen, listOf("firefox", "kestrel-test"), emptySet())
        assertEquals(emptySet<String>(), second.marked)
    }

    @Test fun aRowThatAppearsDuringTheVisitIsMarkedAndTheMarkStays() {
        val a = NewMarks.update(setOf("firefox"), listOf("firefox"), emptySet())
        val b = NewMarks.update(a.seen, listOf("firefox", "x"), a.marked)
        assertEquals(setOf("x"), b.marked)
        // read again after another switch: x is remembered now but still marked for this visit
        val c = NewMarks.update(b.seen, listOf("firefox", "x", "y"), b.marked)
        assertEquals(setOf("x", "y"), c.marked)
    }

    @Test fun rowsLeftOutAreNotRememberedUntilShown() {
        // "retired" is not in the shown list, so it is not remembered; when it is shown later (installed) it would be marked
        val a = NewMarks.update(setOf("firefox"), listOf("firefox"), emptySet())
        assertEquals(setOf("firefox"), a.seen)
    }
}
