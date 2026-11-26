package app.kestrel.linux

import app.kestrel.linux.input.TouchChoices
import app.kestrel.linux.input.TouchChoices.Choice
import org.junit.Assert.assertEquals
import org.junit.Test

/** The per-app touch choices, without Android. */
class TouchChoicesTest {
    private class Mem : TouchChoices.Store {
        val m = HashMap<String, String>()
        override fun read(system: String) = m[system]
        override fun write(system: String, json: String?) { if (json == null) m.remove(system) else m[system] = json }
    }

    private val mem = Mem()
    private val book = TouchChoices.Book(mem)

    @Test fun cycleIsAutoKestrelPlainAuto() {
        assertEquals(Choice.KESTREL, TouchChoices.next(Choice.AUTO))
        assertEquals(Choice.PLAIN, TouchChoices.next(Choice.KESTREL))
        assertEquals(Choice.AUTO, TouchChoices.next(Choice.PLAIN))
    }

    @Test fun anAppWithNoChoiceIsAuto() {
        assertEquals(Choice.AUTO, book.get("a", "org.gimp.GIMP"))
    }

    @Test fun systemsAreSeparate() {
        book.set("a", "gimp", Choice.PLAIN)
        book.set("b", "gimp", Choice.KESTREL)
        assertEquals(Choice.PLAIN, book.get("a", "gimp"))
        assertEquals(Choice.KESTREL, book.get("b", "gimp"))
        book.reset("a")
        assertEquals(Choice.AUTO, book.get("a", "gimp"))
        assertEquals(Choice.KESTREL, book.get("b", "gimp"))
    }

    @Test fun settingAutoRemovesTheEntry() {
        book.set("a", "gimp", Choice.PLAIN)
        assertEquals(1, book.count("a"))
        book.set("a", "gimp", Choice.AUTO)
        assertEquals(0, book.count("a"))
        assertEquals(null, mem.m["a"])
    }

    @Test fun wireHasOneLinePerChoiceAndLeavesAutoOut() {
        book.set("a", "xterm", Choice.KESTREL)
        book.set("a", "gimp", Choice.PLAIN)
        book.set("a", "other", Choice.PLAIN)
        book.set("a", "other", Choice.AUTO)
        assertEquals("gimp\tplain\nxterm\tkestrel\n", book.wire("a"))
        assertEquals("", book.wire("b"))
    }

    @Test fun resetEmptiesTheCountAndTheWire() {
        book.set("a", "gimp", Choice.PLAIN)
        book.reset("a")
        assertEquals(0, book.count("a"))
        assertEquals("", book.wire("a"))
    }

    @Test fun aDamagedStoreReadsAsEmpty() {
        mem.m["a"] = "{not json"
        assertEquals(0, book.count("a"))
        book.set("a", "gimp", Choice.KESTREL)
        assertEquals(Choice.KESTREL, book.get("a", "gimp"))
    }

    @Test fun anEmptyAppIdIsNotStored() {
        book.set("a", "", Choice.PLAIN)
        assertEquals(0, book.count("a"))
    }
}
