package app.kestrel.linux

import app.kestrel.linux.window.WindowPlaces
import app.kestrel.linux.window.WindowPlaces.Area
import app.kestrel.linux.window.WindowPlaces.Place
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
    @Test fun startPlaceKeepsANormalWindowWhereItOpenedBefore() {
        // near the top-left, or centred over its parent, as long as it fits
        assertEquals(Place(false, 100, 100, 800, 600), WindowPlaces.startPlace(800, 600, null, null, screen))
        assertEquals(Place(false, 1080, 624, 800, 600), WindowPlaces.startPlace(800, 600, 1480, 924, screen))
        // past an edge: moved back inside
        assertEquals(Place(false, 2160, 1248, 800, 600), WindowPlaces.startPlace(800, 600, 2900, 1800, screen))
        assertEquals(null, WindowPlaces.startPlace(0, 600, null, null, screen))
    }

    @Test fun startPlaceMaximizesWhatCannotFit() {
        // a fullscreen program asks for the whole display: maximized on the work area, nothing off the screen
        assertEquals(Place(true, 0, 0, 2960, 1848), WindowPlaces.startPlace(2960, 1848, null, null, screen))
        val area = Area(0, 60, 2960, 1800)
        assertEquals(Place(true, 0, 60, 2960, 1740), WindowPlaces.startPlace(2960, 1848, null, null, area))
        // as wide as the area only
        assertEquals(true, WindowPlaces.startPlace(2960, 900, null, null, area)?.max)
        assertEquals(false, WindowPlaces.startPlace(2959, 900, null, null, area)?.max)
    }

    @Test fun usableAreaStartsWhereOneUiPutsAWindow() {
        val area = Area(0, 42, 2960, 1848)
        assertEquals(area, WindowPlaces.usable(area, 0))
        assertEquals(Area(0, 120, 2960, 1848), WindowPlaces.usable(area, 120))
        // nonsense is ignored
        assertEquals(area, WindowPlaces.usable(area, 2000))
        // a window remembered as tall as the work area opens fully inside the screen
        val p = WindowPlaces.launchPlace(Place(false, 1, 42, 2959, 1780), 0, 70, WindowPlaces.usable(area, 120))
        assertEquals(Place(false, 1, 120, 2959, 1728), p)
        assertEquals(true, p.y + p.h <= 1848)
        // after rotation: the remembered place shrinks to the portrait screen
        val portrait = WindowPlaces.usable(Area(0, 42, 1848, 2960), 120)
        val q = WindowPlaces.launchPlace(Place(false, 1, 42, 2959, 1780), 0, 70, portrait)
        assertEquals(true, q.x >= 0 && q.x + q.w <= 1848 && q.y >= 120 && q.y + q.h <= 2960)
    }

    @Test fun theLowestTopIsLearnedWhenOneUiMovesAWindowDown() {
        assertEquals(120, WindowPlaces.learnTop(0, 42, 120))
        assertEquals(120, WindowPlaces.learnTop(120, 300, 300))
        assertEquals(0, WindowPlaces.learnTop(0, 300, 300))
    }

    @Test fun aParentlessDialogOfAProgramWithAMainWindowIsItsChild() {
        // Thunar's Preferences: no parent, fixed size; Thunar's main window is window 3
        assertEquals(WindowPlaces.Role(false, 3), WindowPlaces.roleOf(0, false, true, 3))
        assertEquals(WindowPlaces.Role(false, 3), WindowPlaces.roleOf(0, true, false, 3))
        // a window with a parent is that window's child, modal or not
        assertEquals(WindowPlaces.Role(false, 5), WindowPlaces.roleOf(5, false, false, 3))
        assertEquals(WindowPlaces.Role(false, 5), WindowPlaces.roleOf(-5, true, false, null))
        // a resizable window without a parent is a main window (a second Thunar window)
        assertEquals(WindowPlaces.Role(true, 0), WindowPlaces.roleOf(0, false, false, 3))
        assertEquals(WindowPlaces.Role(true, 0), WindowPlaces.roleOf(0, false, false, null))
        // the child goes centred over its parent, at its own size
        val over = Place(false, 156, 176, 1120, 840)
        val p = WindowPlaces.startPlace(861, 1138, over.x + over.w / 2, over.y + over.h / 2, screen)!!
        assertEquals(Place(false, 156 + 560 - 430, 176 + 420 - 569, 861, 1138).let { WindowPlaces.fit(it, screen) }, p)
    }

    @Test fun aDialogBeforeTheMainWindowDoesNotGiveItsSize() {
        // Mousepad's "restore the session?" dialog is its first window, fixed in size: a main window of its own kind,
        // whose place is kept apart from the editor's
        val role = WindowPlaces.roleOf(0, false, true, null)
        assertEquals(WindowPlaces.Role(true, 0, fixed = true), role)
        assertEquals("mousepad#fixed", WindowPlaces.placeKey("mousepad", role.fixed))
        // a dialog by its type with no main window open is no main window
        assertEquals(WindowPlaces.Role(false, 0), WindowPlaces.roleOf(0, true, false, null))
        // the program's remembered place was left alone, so its main window takes it (or its own size without one)
        val remembered = Place(false, 300, 300, 1400, 800)
        book.put("s1", "mousepad", remembered)
        assertEquals(remembered, book.get("s1", "mousepad"))
        assertNull(book.get("s1", "mousepad-new"))
        assertEquals(WindowPlaces.Role(true, 0), WindowPlaces.roleOf(0, false, false, null))
        assertEquals("mousepad", WindowPlaces.placeKey("mousepad", false))
        // the main window then opens at the remembered place, not at the dialog's
        assertEquals(remembered, WindowPlaces.launchPlace(remembered, 0, 70, screen))
        // with no remembered place the main window opens at the size it drew, 100 px in
        assertEquals(Place(false, 100, 100, 1500, 900), WindowPlaces.startPlace(1500, 900, null, null, screen))
    }

    @Test fun aFixedSizeMainWindowKeepsItsPlaceApart() {
        // a game's fixed-size window with no other window of its program: a main window, so its place is kept
        val role = WindowPlaces.roleOf(0, false, true, null)
        assertTrue(role.main)
        val key = WindowPlaces.placeKey("game", role.fixed)
        val left = Place(false, 400, 200, 800, 600)
        book.put("s1", key, left)
        assertEquals(left, book.get("s1", key))
        // the program's resizable window does not take it
        assertNull(book.get("s1", WindowPlaces.placeKey("game", false)))
        // once a resizable window showed the fixed one was a dialog, its place goes
        assertTrue(book.remove("s1", key))
        assertNull(book.get("s1", key))
        assertFalse(book.remove("s1", key))
        // with the program's main window open the same window is a dialog over it
        assertEquals(WindowPlaces.Role(false, 7), WindowPlaces.roleOf(0, false, true, 7))
        // an app with no id has no key of its own
        assertEquals("", WindowPlaces.placeKey("", true))
    }
}
