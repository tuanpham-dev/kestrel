package app.kestrel.linux.desktop

import android.content.Context
import android.view.View
import app.kestrel.linux.Compositor
import app.kestrel.linux.input.ImeBridge
import app.kestrel.linux.input.PointerKeep
import app.kestrel.linux.input.TouchChoices
import app.kestrel.linux.session.AppCatalog
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.session.Systems
import java.io.File

/**
 * What the quick panel's buttons do, shared so both places do
 * the same work and read the same state. Each action has a state reader beside it for the labels.
 * [prefs] is the "desktop" preferences file (Settings writes the same keys); tests pass a map.
 */
class QuickActions(private val host: Host, private val prefs: Store = Prefs(host.ctx)) {
    /** The window an action runs from: the desktop or one per-app window ([root]). */
    interface Host {
        val ctx: Context
        val root: Int
        fun view(): View
        /** The touch mode changed (the pointer overlay and trackpad settings follow). */
        fun touchModeChanged()
        /** More: the full quick menu (on a per-app window, the desktop's). */
        fun openFullMenu()
    }

    /** The "desktop" preferences as the actions use them. */
    interface Store {
        fun bool(key: String, default: Boolean): Boolean
        fun setBool(key: String, value: Boolean)
        fun string(key: String, default: String): String
        fun setString(key: String, value: String)
    }

    private class Prefs(ctx: Context) : Store {
        private val p = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)
        override fun bool(key: String, default: Boolean) = p.getBoolean(key, default)
        override fun setBool(key: String, value: Boolean) { p.edit().putBoolean(key, value).apply() }
        override fun string(key: String, default: String) = p.getString(key, default) ?: default
        override fun setString(key: String, value: String) { p.edit().putString(key, value).apply() }
    }

    /** What changes the keyboard and the scale, so tests can run without Android's. */
    var toast: (String) -> Unit = { s -> android.widget.Toast.makeText(host.ctx, s, android.widget.Toast.LENGTH_SHORT).show() }

    // --- Keyboard ---------------------------------------------------------------------------

    /** The keyboard (or the hardware-keyboard toolbar) is up and a tap hides it. */
    fun keyboardShowing(): Boolean = ImeBridge.keyboardCloseable()

    /** Hides the keyboard when it is up, else shows it by hand (in per-app mode on the app's own window). */
    fun keyboard() {
        val ime = ImeBridge
        if (ime.keyboardCloseable()) { ime.hideKeyboard(); return }
        openByHand()
    }

    /** Shows the keyboard by hand (in per-app mode on the app's own window). */
    private fun openByHand() {
        val ime = ImeBridge
        val win = app.kestrel.linux.window.AppWindows.get(ime.lastAppWindow)
        if (Compositor.perAppWanted(host.ctx) && win != null) {
            // the panel of that very window, focused already: no focus change comes to open it (its menu handle)
            if (win === host.ctx && win.hasWindowFocus()) { ime.showByHand(host.view(), host.root); return }
            // per-app windows: the keyboard opens on the app's window once it is in front
            ime.pendingTyping = ime.lastAppWindow
            host.ctx.getSystemService(android.app.ActivityManager::class.java).moveTaskToFront(win.taskId, 0)
        } else ime.showByHand(host.view(), host.root)
    }

    // --- Keyboard: PC or Android ----------------------------------------------------------

    /** The PC keyboard is chosen (Settings → Touch and keyboard → Keyboard writes the same key). */
    fun pcKeyboardOn(): Boolean = app.kestrel.linux.input.PcPrefs.isPc(prefs.string(app.kestrel.linux.input.PcPrefs.KIND, app.kestrel.linux.input.PcPrefs.KIND_ANDROID))

    /** Swaps the saved Keyboard setting and opens the chosen keyboard, as the key row's PC button and the strip's Android button do. */
    fun keyboardKind() {
        prefs.setString(app.kestrel.linux.input.PcPrefs.KIND, if (pcKeyboardOn()) app.kestrel.linux.input.PcPrefs.KIND_ANDROID else app.kestrel.linux.input.PcPrefs.KIND_PC)
        openChosen()
    }

    /**
     * Opens the keyboard just chosen by hand, after the windows have followed the setting (their preferences listeners post
     * their part first: one that had the other keyboard up has opened the new one already). Replaced in tests.
     */
    var openChosen: () -> Unit = {
        val v = host.view()
        v.post { v.post { if (!ImeBridge.keyboardCloseable()) openByHand() } }
    }

    // --- Keyboard opens by itself -----------------------------------------------------

    fun imeAutoOn(): Boolean = prefs.bool(PREF_IME_AUTO, true)
    fun imeAuto() = prefs.setBool(PREF_IME_AUTO, !imeAutoOn())

    // --- Touch ------------------------------------------------------------------------------

    fun trackpadOn(): Boolean = prefs.string(PREF_TOUCH, "direct") == "trackpad"

    fun touchMode() {
        val on = !trackpadOn()
        prefs.setString(PREF_TOUCH, if (on) "trackpad" else "direct")
        host.touchModeChanged()
        toast(if (on) "Trackpad: drag to move, tap to click, two fingers to scroll or right-click" else "Direct touch")
    }

    // --- Touch in <app> ----------------------------------------------------------------

    /** The system whose choices these are. */
    private fun system() = SessionService.stateSystem ?: Paths(host.ctx).system

    /**
     * The app that last had focus and how it takes touch: its short name and the menu's hint text;
     * null in trackpad mode and when no Linux app has had focus.
     */
    fun touchChoiceLabel(): Pair<String, String>? {
        val focus = Compositor.focusApp
        if (trackpadOn() || focus == null || focus.appId.isEmpty()) return null
        val choice = TouchChoices.get(host.ctx, system(), focus.appId)
        val hint = when (choice) {
            TouchChoices.Choice.AUTO -> if (focus.x11) "Automatic: Kestrel's gestures" else if (focus.appId.startsWith("desktop:")) "Automatic: the desktop's own touch" else "Automatic: the app's own touch"
            TouchChoices.Choice.KESTREL -> "Kestrel's gestures"
            TouchChoices.Choice.PLAIN -> "Plain touch"
        }
        // a short name: the launcher's, else the window title, else the app id (GIMP's title is a whole sentence)
        val shortName = listOfNotNull(launcherName(focus.appId), focus.title).firstOrNull { it.isNotEmpty() && it.length <= 20 } ?: focus.appId
        return shortName to hint
    }

    /**
     * The launcher's name of app [appId] from [launcherNames]; never scans the `.desktop` files on the calling (UI)
     * thread: a first ask starts one background lookup and answers null until it is done (the panel's poll then sees the new name).
     */
    private fun launcherName(appId: String): String? {
        val key = "${system()}/$appId"
        launcherNames[key]?.let { return it.orElse(null) }
        if (lookups.add(key)) {
            val ctx = host.ctx
            Thread {
                val name = try { app.kestrel.linux.window.GuestApps(Paths(ctx)).forAppId(appId)?.name } catch (_: Throwable) { null }
                launcherNames[key] = java.util.Optional.ofNullable(name)
                lookups.remove(key)
            }.apply { isDaemon = true }.start()
        }
        return null
    }

    private val launcherNames = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<String>>()
    private val lookups = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The choice alone, for the panel's small state line. */
    fun touchChoiceState(): String? {
        val focus = Compositor.focusApp
        if (trackpadOn() || focus == null || focus.appId.isEmpty()) return null
        return when (TouchChoices.get(host.ctx, system(), focus.appId)) {
            TouchChoices.Choice.AUTO -> "Automatic"
            TouchChoices.Choice.KESTREL -> "Kestrel"
            TouchChoices.Choice.PLAIN -> "Plain"
        }
    }

    /** Moves the focused app to its next choice and tells the compositor. */
    fun touchChoice() {
        val focus = Compositor.focusApp ?: return
        if (trackpadOn() || focus.appId.isEmpty()) return
        val sys = system()
        TouchChoices.set(host.ctx, sys, focus.appId, TouchChoices.next(TouchChoices.get(host.ctx, sys, focus.appId)))
        Compositor.setTouchChoices(TouchChoices.wire(host.ctx, sys))
    }

    // --- Keep pointer in Linux ----------------------------------------------------------

    /** The capture follows through the view's preferences listener; a per-app window never keeps it. */
    fun pointerKeepOn(): Boolean = prefs.bool(PointerKeep.PREF, false)
    fun pointerKeep() = prefs.setBool(PointerKeep.PREF, !pointerKeepOn())
    /** The panel's button is shown disabled in a per-app window. */
    fun pointerKeepAvailable(): Boolean = host.root == 0

    // --- Extra keys (the row above the keyboard) ----------------------------------------------

    /** Settings → Touch and keyboard writes the same key; the row follows through its preferences listener. */
    fun keyRowOn(): Boolean = prefs.bool(PREF_KEY_ROW, true)
    fun keyRow() = prefs.setBool(PREF_KEY_ROW, !keyRowOn())

    // --- Scale ------------------------------------------------------------------------

    /** The display scale as a percentage (Android's size when "Match Android's size" is on). */
    fun scalePercent(scale: Float = scale()): Int = Math.round(scale * 100)

    /** The display scale now (one read of the system's saved file); the panel reads it once per poll and passes it on. */
    fun scale(): Float = Compositor.desktopScale(host.ctx)

    fun canStep(dir: Int, scale: Float = scale()): Boolean = nextScale(scale, dir) != null

    /** One step: the same saves as Settings → Display's slider, and live. */
    fun scaleStep(dir: Int) {
        val v = nextScale(Compositor.desktopScale(host.ctx), dir) ?: return
        val paths = Paths(host.ctx)
        val sys = paths.system
        host.ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE).edit().putFloat("scale", v).apply()
        Systems.of(host.ctx).update(sys) { it.copy(scale = v) }
        if (SessionService.sessionActive && Paths.running == sys) Compositor.setScale(v)
    }

    // --- Switch windows -------------------------------------------------------------------

    /** Why the window switcher does not work here (the panel's state line), null where it does. */
    fun switchWindowsUnavailable(): String? {
        if (host.root != 0 || Compositor.perAppNow) return switcherUnavailable(host.root, true, null)
        val desktop = Compositor.sessionDesktop ?: Compositor.desktopChoice(host.ctx, Paths(host.ctx).system)
        return switcherUnavailable(host.root, false, desktop)
    }

    /** Opens the window switcher (the panel has closed first): a tap on a window's tile goes to it. */
    fun switchWindows() {
        if (switchWindowsUnavailable() == null) Compositor.openSwitcher()
    }

    // --- Windows apps -------------------------------------------------------------------------

    /** Whether the running system has Windows apps installed, as [refreshWindowsApps] last found it. */
    @Volatile private var windowsAppsFound = false

    /** The rootfs of the system that runs now (else the chosen one); replaced in tests. */
    var runningRootfs: () -> File = { Paths(host.ctx).let { p -> p.rootfsOf(Paths.running ?: system()) } }

    /** Runs a file-system check away from the UI thread; replaced in tests (they run it at once). */
    var background: (() -> Unit) -> Unit = { work -> Thread(work, "kestrel-windows-apps").apply { isDaemon = true }.start() }

    /** Sends a launcher id to the running Linux (the launch pipe); replaced in tests. */
    var launchApp: (String) -> Boolean = { id -> app.kestrel.linux.window.GuestApps(Paths(host.ctx)).launch(id) }

    /**
     * Looks once, off the UI thread, whether the running system has Windows apps installed and keeps the answer for
     * [windowsAppsInstalled]; [then] runs afterwards (on the checking thread: the caller posts to its own). Called each time
     * the panel opens, never from its refresh, which reads the kept answer only.
     */
    fun refreshWindowsApps(then: () -> Unit = {}) {
        background {
            windowsAppsFound = try { windowsAppsIn(runningRootfs()) } catch (_: Exception) { false }
            then()
        }
    }

    /** The kept answer of [refreshWindowsApps]: no file-system access, safe on the UI thread. */
    fun windowsAppsInstalled(): Boolean = windowsAppsFound

    /** Opens the Windows apps window (an open one comes forward). */
    fun windowsApps() {
        if (!launchApp(WINDOWS_APPS_ID)) toast("Windows apps could not be opened.")
    }

    /** More: the full quick menu. */
    fun openFullMenu() = host.openFullMenu()

    // --- Shared by the menu and the panel ----------------------------------------------------

    /**
     * The eight controls the quick panel has an entry for, by name (the menu no longer holds them).
     */
    val shared: List<Pair<String, () -> Unit>> = listOf(
        KEYBOARD to { keyboard() },
        KEYBOARD_KIND to { keyboardKind() },
        KEYBOARD_POPS_UP to { imeAuto() },
        TOUCH to { touchMode() },
        TOUCH_IN_APP to { touchChoice() },
        EXTRA_KEYS to { keyRow() },
        POINTER_KEEP to { pointerKeep() },
        SCALE to { scaleStep(1) },
    )

    fun shared(name: String): () -> Unit = shared.first { it.first == name }.second

    companion object {
        const val KEYBOARD = "keyboard"
        const val KEYBOARD_POPS_UP = "keyboardPopsUp"
        const val KEYBOARD_KIND = "keyboardKind"
        const val TOUCH = "touch"
        const val TOUCH_IN_APP = "touchInApp"
        const val EXTRA_KEYS = "extraKeys"
        const val SCALE = "scale"
        const val POINTER_KEEP = "pointerKeep"

        /** The "desktop" preferences keys the panel's buttons write; Settings → Touch and keyboard uses the same constants. */
        const val PREF_IME_AUTO = "ime_auto"
        const val PREF_TOUCH = "touch"
        const val PREF_KEY_ROW = "key_row"
        const val PREF_POINTER_KEEP = PointerKeep.PREF
        /** The per-app touch choices live in this preferences file (see [TouchChoices]). */
        const val PREFS_TOUCH_CHOICES = TouchChoices.PREFS

        /** Each panel button that has a Settings control, and the preferences key it writes. */
        val SETTINGS_KEYS = mapOf(
            KEYBOARD_POPS_UP to PREF_IME_AUTO,
            KEYBOARD_KIND to app.kestrel.linux.input.PcPrefs.KIND,
            TOUCH to PREF_TOUCH,
            EXTRA_KEYS to PREF_KEY_ROW,
            POINTER_KEEP to PREF_POINTER_KEEP,
            TOUCH_IN_APP to PREFS_TOUCH_CHOICES,
        )
        /** The quick panel's buttons that come from [shared] (the scale ones through [scaleStep]). */
        val PANEL_ENTRIES = listOf(KEYBOARD_POPS_UP, KEYBOARD, POINTER_KEEP, SCALE, TOUCH, TOUCH_IN_APP, EXTRA_KEYS, KEYBOARD_KIND)

        /**
         * Why the window switcher does not work: it is Kestrel's own desktop's (XFCE or the Touch shell), so not in a
         * per-app window ([root] not 0) or with per-app windows on ([perApp]), and not with a [desktop] (as
         * [Compositor.desktopChoice] names it) whose own compositor fills the screen: "plasma", "gnome" (their
         * Touch shell variants "plasma-apps", "gnome-apps" have it). Null where it works.
         */
        fun switcherUnavailable(root: Int, perApp: Boolean, desktop: String?): String? = when {
            root != 0 || perApp -> "Desktop only"
            desktop == "plasma" -> "Not in Plasma"
            desktop == "gnome" -> "Not in GNOME"
            else -> null
        }

        /** The Windows apps window's launcher id (its application id; one instance). */
        const val WINDOWS_APPS_ID = "app.kestrel.WindowsApps"
        /** The file that marks Windows apps installed in a system, the same one the catalog entry names. */
        const val WINDOWS_APPS_MARK = "/opt/kestrel-windows/VERSION"

        /** Whether the system in [rootfs] has Windows apps installed (links resolved inside it, as Install apps does). */
        fun windowsAppsIn(rootfs: File): Boolean = AppCatalog.existsIn(rootfs, WINDOWS_APPS_MARK)

        /** The scale one 25% step from [current] (rounded to 25% first), null outside 1.0 to 3.0. */
        fun nextScale(current: Float, dir: Int): Float? {
            val v = Math.round(current * 4) / 4f + 0.25f * dir
            return if (v < 1f - 1e-4f || v > 3f + 1e-4f) null else v
        }
    }
}
