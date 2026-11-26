package app.kestrel.linux

import app.kestrel.linux.ui.settings.NestedTouch
import app.kestrel.linux.ui.settings.TouchHelp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which sentence a nested desktop gets, and the gesture lists. */
class NestedTouchTest {
    @Test fun `the pairs that passed have full support`() {
        for (d in listOf("debian", "fedora", "arch", "archarm")) assertTrue(d, NestedTouch.full("plasma", d, false))
        for (d in listOf("ubuntu", "fedora", "arch")) assertTrue(d, NestedTouch.full("gnome", d, true))
        assertTrue(NestedTouch.full("gnome", "debian", false))
    }

    @Test fun `any other pair keeps the reduced set`() {
        assertFalse(NestedTouch.full("gnome", "debian", true))
        assertFalse(NestedTouch.full("gnome", "ubuntu", false))
        // KDE on Ubuntu: KWin 6.6 has no data-control, so no selection
        assertFalse(NestedTouch.full("plasma", "ubuntu", false))
        assertFalse(NestedTouch.full("plasma", "opensuse", false))
        assertFalse(NestedTouch.full("plasma", "", false))
        // KDE without the helper's tools in the system
        assertFalse(NestedTouch.full("plasma", "debian", false, tools = false))
    }

    /** The tables in kestrel-plasma and kestrel-gnome are the ones the Settings sentence goes by. */
    @Test fun `Settings follows the session scripts' tables`() {
        fun root(): java.io.File {
            var d: java.io.File? = java.io.File("").absoluteFile
            while (d != null && !java.io.File(d, "guest/session/bin/kestrel-plasma").exists()) d = d.parentFile
            return d ?: throw IllegalStateException("repo root not found")
        }
        fun table(script: String, name: String): Set<String> {
            val line = java.io.File(root(), "guest/session/bin/$script").readLines().first { it.startsWith("$name=\"") }
            return line.substringAfter('"').substringBeforeLast('"').split(' ').filter { it.endsWith(":on") }.map { it.substringBefore(':') }.toSet()
        }
        val distros = listOf("debian", "ubuntu", "fedora", "arch", "archarm", "opensuse")
        // the scripts see os-release's ID, `archarm` on Arch Linux ARM, and name it `arch`
        fun key(d: String) = if (d == "archarm") "arch" else d
        val plasma = table("kestrel-plasma", "NESTED_HELPER")
        val viewer = table("kestrel-gnome", "NESTED_HELPER_VIEWER")
        val nested = table("kestrel-gnome", "NESTED_HELPER_NESTED")
        for (d in distros) {
            assertEquals("plasma $d", key(d) in plasma, NestedTouch.full("plasma", d, false))
            assertEquals("gnome viewer $d", key(d) in viewer, NestedTouch.full("gnome", d, true))
            assertEquals("gnome nested $d", key(d) in nested, NestedTouch.full("gnome", d, false))
        }
    }

    @Test fun `the two sentences`() {
        assertEquals("Gestures work per app inside KDE Plasma.", NestedTouch.note("plasma", "fedora", false))
        assertEquals("Inside GNOME, the touch choice applies to the whole desktop, Back cannot close menus, and there is no Copy / Paste bubble.",
            NestedTouch.note("gnome", "debian", true))
    }

    @Test fun `direct touch list follows the switch and the shell`() {
        val full = TouchHelp.direct(false, true, true)
        assertTrue(full.contains("Press and hold \u2192 right-click"))
        assertTrue(full.contains("Three fingers up or down \u2192 show or hide the keyboard\nThree fingers held \u2192 quick actions"))
        assertTrue(full.contains("From the bottom edge: swipe up for Home, swipe up and hold for Apps. Android's Back goes back in Linux."))
        val off = TouchHelp.direct(false, false, false)
        assertFalse(off.contains("Three fingers"))
        assertFalse(off.contains("bottom edge"))
        assertTrue(TouchHelp.direct(true, true, false).length < TouchHelp.direct(false, true, false).length)
    }

    @Test fun `trackpad list adds the three-finger parts`() {
        assertTrue(TouchHelp.trackpad(true).contains("Three fingers held \u2192 quick actions"))
        assertFalse(TouchHelp.trackpad(false).contains("Three fingers up or down"))
        assertTrue(TouchHelp.trackpad(false).contains("Three-finger tap \u2192 middle click"))
    }
}
