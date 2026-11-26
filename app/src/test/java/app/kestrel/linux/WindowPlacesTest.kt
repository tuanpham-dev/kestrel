package app.kestrel.linux

import app.kestrel.linux.window.WindowPlaces
import app.kestrel.linux.window.WindowPlaces.Area
import app.kestrel.linux.window.WindowPlaces.Place
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Where app windows reopen, without Android. */
class WindowPlacesTest {
    private class Mem : WindowPlaces.Store {
        val m = HashMap<String, String>()
        override fun read(system: String) = m[system]
        override fun write(system: String, json: String?) { if (json == null) m.remove(system) else m[system] = json }
    }

    private val mem = Mem()
    private val book = WindowPlaces.Book(mem)
    private val screen = Area(0, 0, 2960, 1848)

    @Test fun roundTrip() {
        val p = Place(false, 900, 500, 1200, 800)
        book.put("s1", "mousepad", p)
        assertEquals(p, book.get("s1", "mousepad"))
        // read back by a new book over the same store (Kestrel restarted)
        assertEquals(p, WindowPlaces.Book(mem).get("s1", "mousepad"))
        val m = Place(true, 900, 500, 1200, 800)
        book.put("s1", "mousepad", m)
        assertEquals(m, book.get("s1", "mousepad"))
    }

    @Test fun systemsAndAppsAreSeparate() {
        book.put("s1", "mousepad", Place(true, 1, 2, 3, 4))
        book.put("s2", "mousepad", Place(false, 5, 6, 7, 8))
        book.put("s1", "xfce4-terminal", Place(false, 9, 10, 11, 12))
        assertEquals(Place(true, 1, 2, 3, 4), book.get("s1", "mousepad"))
        assertEquals(Place(false, 5, 6, 7, 8), book.get("s2", "mousepad"))
        assertEquals(Place(false, 9, 10, 11, 12), book.get("s1", "xfce4-terminal"))
        assertNull(book.get("s2", "xfce4-terminal"))
    }

    @Test fun neverSeenIsNull() {
        assertNull(book.get("s1", "gimp"))
    }

    @Test fun emptyAppIdIsNeitherStoredNorFound() {
        book.put("s1", "", Place(false, 1, 2, 3, 4))
        assertNull(mem.m["s1"])
        assertNull(book.get("s1", ""))
    }

    @Test fun brokenJsonIsEmptyAndIsReplacedOnTheNextSave() {
        mem.m["s1"] = "{not json"
        assertNull(book.get("s1", "mousepad"))
        book.put("s1", "mousepad", Place(false, 1, 2, 3, 4))
        assertEquals(Place(false, 1, 2, 3, 4), book.get("s1", "mousepad"))
    }

    @Test fun brokenEntriesAreSkipped() {
        mem.m["s1"] = """{"a":{"max":true,"x":1,"y":2,"w":3},"b":"x","c":{"max":false,"x":1,"y":2,"w":0,"h":5},"d":{"max":false,"x":-10,"y":20,"w":30,"h":40}}"""
        assertNull(book.get("s1", "a"))
        assertNull(book.get("s1", "b"))
        assertNull(book.get("s1", "c"))
        assertEquals(Place(false, -10, 20, 30, 40), book.get("s1", "d"))
    }

    @Test fun fitKeepsAPlaceThatFits() {
        val p = Place(false, 100, 72, 1644, 970)
        assertEquals(p, WindowPlaces.fit(p, screen))
    }

    @Test fun fitMovesAPlaceInside() {
        assertEquals(Place(false, 1960, 848, 1000, 1000), WindowPlaces.fit(Place(false, 2500, 1500, 1000, 1000), screen))
        assertEquals(Place(false, 0, 0, 1000, 1000), WindowPlaces.fit(Place(false, -300, -50, 1000, 1000), screen))
    }

    @Test fun fitShrinksAPlaceFromALargerScreen() {
        // stored on a 3840 x 2160 display
        assertEquals(Place(true, 0, 0, 2960, 1848), WindowPlaces.fit(Place(true, 200, 100, 3600, 2000), screen))
        // a screen not at the origin (a work area)
        assertEquals(Place(false, 10, 40, 500, 300), WindowPlaces.fit(Place(false, 0, 0, 900, 900), Area(10, 40, 510, 340)))
    }

    @Test fun cascadeStepsPerOpenWindow() {
        val p = Place(false, 100, 100, 800, 600)
        assertEquals(p, WindowPlaces.cascade(p, 0, 70))
        assertEquals(Place(false, 170, 170, 800, 600), WindowPlaces.cascade(p, 1, 70))
        assertEquals(Place(false, 240, 240, 800, 600), WindowPlaces.cascade(p, 2, 70))
        assertEquals(Place(true, 170, 170, 800, 600), WindowPlaces.cascade(p.copy(max = true), 1, 70))
    }

    @Test fun launchPlaceStaysOnTheScreen() {
        assertEquals(Place(false, 170, 170, 800, 600), WindowPlaces.launchPlace(Place(false, 100, 100, 800, 600), 1, 70, screen))
        assertEquals(Place(false, 2160, 1248, 800, 600), WindowPlaces.launchPlace(Place(false, 2160, 1248, 800, 600), 1, 70, screen))
    }
}
