package app.kestrel.linux

import android.content.Context
import android.view.View
import app.kestrel.linux.desktop.QuickActions
import app.kestrel.linux.desktop.QuickActions.Companion.nextScale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The quick panel's and the quick menu's shared actions, without Android. */
class QuickActionsTest {
    private class MapStore(val m: MutableMap<String, Any> = HashMap()) : QuickActions.Store {
        override fun bool(key: String, default: Boolean) = m[key] as? Boolean ?: default
        override fun setBool(key: String, value: Boolean) { m[key] = value }
        override fun string(key: String, default: String) = m[key] as? String ?: default
        override fun setString(key: String, value: String) { m[key] = value }
    }

    private class FakeHost : QuickActions.Host {
        var touchChanged = 0
        var menus = 0
        override val ctx: Context get() = throw UnsupportedOperationException("no Android here")
        override val root = 0
        override fun view(): View = throw UnsupportedOperationException()
        override fun touchModeChanged() { touchChanged++ }
        override fun openFullMenu() { menus++ }
    }

    private val host = FakeHost()
    private val store = MapStore()
    private val toasts = ArrayList<String>()
    private var opened = 0
    private val q = QuickActions(host, store).also { it.toast = { s -> toasts += s }; it.openChosen = { opened++ } }

    @Test fun scaleStepsGoOneQuarterFromTheRoundedScale() {
        assertEquals(2.0f, nextScale(1.75f, 1)!!, 0f)
        assertEquals(1.5f, nextScale(1.75f, -1)!!, 0f)
        assertEquals(1.75f, nextScale(1.6f, 1)!!, 0f)   // 1.6 rounds to 1.5 first
        assertEquals(1.25f, nextScale(1.6f, -1)!!, 0f)
        assertEquals(3.0f, nextScale(2.75f, 1)!!, 0f)
        assertEquals(1.0f, nextScale(1.25f, -1)!!, 0f)
    }

    @Test fun switchWindowsWorksOnKestrelsOwnDesktopOnly() {
        val why = QuickActions.Companion::switcherUnavailable
        assertNull("XFCE", why(0, false, "xfce"))
        assertNull("the Touch shell", why(0, false, "touch"))
        assertNull("Plasma's Touch shell", why(0, false, "plasma-apps"))
        assertNull("GNOME's Touch shell", why(0, false, "gnome-apps"))
        assertEquals("Desktop only", why(0, true, "xfce"))
        assertEquals("a per-app window", "Desktop only", why(3, false, "xfce"))
        assertEquals("Not in Plasma", why(0, false, "plasma"))
        assertEquals("Not in GNOME", why(0, false, "gnome"))
    }

    @Test fun theRangeIs100To300Percent() {
        assertNull(nextScale(3.0f, 1))
        assertNull(nextScale(1.0f, -1))
        assertNull("2.9 rounds to 3.0, a step more is outside", nextScale(2.9f, 1))
        assertEquals(3.0f, nextScale(2.9f, 0)!!, 0f)
    }

    @Test fun theKeyboardPopUpFlipsItsKey() {
        assertTrue(q.imeAutoOn())
        q.imeAuto(); assertFalse(q.imeAutoOn()); assertEquals(false, store.m["ime_auto"])
        q.imeAuto(); assertTrue(q.imeAutoOn())
    }

    @Test fun touchModeFlipsAndTellsTheWindow() {
        assertFalse(q.trackpadOn())
        q.touchMode()
        assertTrue(q.trackpadOn()); assertEquals("trackpad", store.m["touch"]); assertEquals(1, host.touchChanged)
        q.touchMode()
        assertEquals("direct", store.m["touch"]); assertEquals(2, host.touchChanged)
        assertEquals(2, toasts.size)
    }

    @Test fun theExtraKeysRowFlipsSettingsOwnKey() {
        assertTrue(q.keyRowOn())
        q.keyRow(); assertFalse(q.keyRowOn()); assertEquals(false, store.m["key_row"])
        q.keyRow(); assertTrue(q.keyRowOn())
    }

    @Test fun keepPointerInFlipsItsKeyAndIsOffByDefault() {
        assertFalse(q.pointerKeepOn())
        q.shared(QuickActions.POINTER_KEEP)(); assertTrue(q.pointerKeepOn()); assertEquals(true, store.m["pointer_keep"])
        q.pointerKeep(); assertFalse(q.pointerKeepOn())
        assertTrue("the desktop window can keep it", q.pointerKeepAvailable())
    }

    @Test fun theKeyboardChoiceSwapsSettingsKeyBothWaysAndOpensTheChosenOne() {
        assertFalse(q.pcKeyboardOn())
        q.shared(QuickActions.KEYBOARD_KIND)()
        assertTrue(q.pcKeyboardOn()); assertEquals("pc", store.m["keyboard_kind"]); assertEquals(1, opened)
        q.keyboardKind()
        assertFalse(q.pcKeyboardOn()); assertEquals("android", store.m["keyboard_kind"]); assertEquals(2, opened)
    }

    @Test fun theEightPanelActionsAreThere() {
        val names = q.shared.map { it.first }
        assertEquals(8, names.size)
        assertEquals(names.toSet().size, names.size)
        assertEquals(names.toSet(), QuickActions.PANEL_ENTRIES.toSet())
        for (n in names) assertTrue(q.shared(n) === q.shared(n))
    }

    @Test fun eachButtonWithASettingsControlWritesThatControlsKey() {
        // the keys are the constants TouchKeyboardPage reads and writes, and the values Settings has always used
        assertEquals("ime_auto", QuickActions.SETTINGS_KEYS[QuickActions.KEYBOARD_POPS_UP])
        assertEquals("keyboard_kind", QuickActions.SETTINGS_KEYS[QuickActions.KEYBOARD_KIND])
        assertEquals("touch", QuickActions.SETTINGS_KEYS[QuickActions.TOUCH])
        assertEquals("key_row", QuickActions.SETTINGS_KEYS[QuickActions.EXTRA_KEYS])
        assertEquals("pointer_keep", QuickActions.SETTINGS_KEYS[QuickActions.POINTER_KEEP])
        assertEquals("touch_choices", QuickActions.SETTINGS_KEYS[QuickActions.TOUCH_IN_APP])
        for ((name, key) in QuickActions.SETTINGS_KEYS) {
            if (name == QuickActions.TOUCH_IN_APP) continue // its own preferences file, not a key of "desktop"
            store.m.clear()
            q.shared(name)()
            assertTrue("$name writes $key", store.m.containsKey(key))
        }
    }

    @Test fun everyPanelButtonHasAnActionAndTouchInAppCyclesThroughItsThreeChoices() {
        for (n in QuickActions.PANEL_ENTRIES) if (n != QuickActions.SCALE) assertTrue(n, q.shared.any { it.first == n })
        assertTrue(q.shared.any { it.first == QuickActions.TOUCH_IN_APP })
        assertEquals(QuickActions.PREFS_TOUCH_CHOICES, QuickActions.SETTINGS_KEYS[QuickActions.TOUCH_IN_APP])
        val c = app.kestrel.linux.input.TouchChoices.Choice.AUTO
        val seen = generateSequence(c) { app.kestrel.linux.input.TouchChoices.next(it) }.take(4).toList()
        assertEquals(3, seen.take(3).toSet().size)
        assertEquals(c, seen[3])
    }

    @Test fun windowsAppsIsInstalledWhenTheBundleMarkIsInTheSystem() {
        val root = java.nio.file.Files.createTempDirectory("kestrel-quick").toFile()
        try {
            assertFalse("no bundle", QuickActions.windowsAppsIn(root))
            java.io.File(root, "opt/kestrel-windows").mkdirs()
            assertFalse("a folder without VERSION", QuickActions.windowsAppsIn(root))
            java.io.File(root, "opt/kestrel-windows/VERSION").writeText("11.16-k9\n")
            assertTrue(QuickActions.windowsAppsIn(root))
            // /opt as an absolute link resolves inside the system, never on the host
            val other = java.nio.file.Files.createTempDirectory("kestrel-quick2").toFile()
            try {
                java.io.File(other, "srv/opt/kestrel-windows").mkdirs()
                java.io.File(other, "srv/opt/kestrel-windows/VERSION").writeText("x\n")
                java.nio.file.Files.createSymbolicLink(java.io.File(other, "opt").toPath(), java.nio.file.Paths.get("/srv/opt"))
                assertTrue("a link to /srv/opt inside the system", QuickActions.windowsAppsIn(other))
            } finally { other.deleteRecursively() }
        } finally { root.deleteRecursively() }
    }

    @Test fun theWindowsAppsAnswerIsKeptUntilTheNextRefreshAndTheButtonOpensTheManager() {
        val root = java.nio.file.Files.createTempDirectory("kestrel-quick").toFile()
        try {
            var done = 0
            val sent = ArrayList<String>()
            q.runningRootfs = { root }
            q.background = { it() }
            q.launchApp = { id -> sent += id; true }
            assertFalse("nothing looked up yet", q.windowsAppsInstalled())
            q.refreshWindowsApps { done++ }
            assertFalse(q.windowsAppsInstalled()); assertEquals(1, done)
            java.io.File(root, "opt/kestrel-windows").mkdirs()
            java.io.File(root, "opt/kestrel-windows/VERSION").writeText("11.16-k9\n")
            assertFalse("the kept answer, not the file system", q.windowsAppsInstalled())
            q.refreshWindowsApps { done++ }
            assertTrue(q.windowsAppsInstalled()); assertEquals(2, done)
            q.windowsApps()
            assertEquals(listOf("app.kestrel.WindowsApps"), sent)
            assertTrue(toasts.isEmpty())
            q.launchApp = { false }
            q.windowsApps()
            assertEquals(1, toasts.size)
            q.runningRootfs = { throw IllegalStateException("no system") }
            q.refreshWindowsApps()
            assertFalse("no system: no button", q.windowsAppsInstalled())
        } finally { root.deleteRecursively() }
    }
}
