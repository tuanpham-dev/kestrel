package app.kestrel.linux

import android.view.Surface

/** The Wayland compositor in libkestrel_compositor.so (crate `compositor`). One per process. */
object Compositor {
    init { System.loadLibrary("kestrel_compositor") }

    /** Input event kinds for [input] (match `nativeInput` in compositor/src/android.rs). */
    const val KEY = 0            // a = evdev code, b = pressed
    const val POINTER_MOTION = 1 // x, y
    const val POINTER_BUTTON = 2 // a = evdev button, b = pressed
    const val SCROLL = 3         // x = horizontal, y = vertical notches, a = continuous
    const val TOUCH = 4          // a = 0 down 1 motion 2 up 3 cancel, b = id, x, y
    const val TOUCH_FRAME = 5
    const val POINTER_RELATIVE = 6 // x, y deltas
    const val FOCUS_LOST = 7
    const val HIDE_POINTER = 8   // a tap's click: the pointer stays hidden
    const val BACK = 9           // Android's Back: Esc or the Back key, the compositor decides

    /**
     * Starts the compositor thread, listening on `<runtimeDir>/wayland-0`. Idempotent.
     * [xkbRoot] holds the xkb keymap data (the guest's /usr/share/X11/xkb). [launcher], [rootfs] and
     * [state] let it start Xwayland inside the guest as the desktop user [user] (the name of the
     * passwd entry of uid 70000, which a rename changes); an empty launcher means no Xwayland.
     * [driver] is the session's recorded choice: it decides the linux-dmabuf device and Xwayland's launch and environment.
     * [toolsDir] is the unpacked guest tools (the Venus environment overlay Xwayland starts with), empty when there are none.
     */
    fun start(runtimeDir: String, xkbRoot: String, launcher: String, rootfs: String, state: String, driver: app.kestrel.linux.session.Driver, user: String, toolsDir: String) {
        // the ordinals are the native side's (SOFTWARE 0, TURNIP 1, VENUS 2)
        nativeStart(runtimeDir, xkbRoot, launcher, rootfs, state, driver.ordinal, user, toolsDir)
    }

    /**
     * Identifies this app process's compositor: per-app windows carry it, and one restored by
     * Android from an earlier process (whose window ids meant other toplevels) closes itself.
     */
    val session: Long = java.security.SecureRandom().nextLong().let { if (it == 0L) 1L else it }

    /** The surface to present on, or null while no Activity shows the desktop. */
    /** The desktop window's surface (null: none). */
    @Synchronized fun setSurface(surface: Surface?) {
        desktopSurface = surface
        if (overrideOn) return // output override: the device's window only remembers its surface (see outputOverride)
        nativeSetSurface(surface)
    }

    /**
     * The desktop window's surface [surface] was destroyed. Ignored when another desktop window's
     * surface already replaced it (moving to another display: the new window's surface can arrive
     * before the old one's is destroyed).
     */
    @Synchronized fun desktopSurfaceGone(surface: Surface) {
        if (desktopSurface === surface) setSurface(null)
    }

    // ---- output override: while on, the compositor draws to a second surface at a given scale and refresh, and the
    // device's windows only remember their values ----------------------------------------------------------------------

    /** The name of the virtual display that holds the override's surface (left out of the "Show on" displays). */
    const val OVERRIDE_DISPLAY = "kestrel-mirror"

    @Volatile private var overrideOn = false
    @Volatile private var overrideSurfaceRef: Surface? = null
    @Volatile private var wantedScale = 0f
    @Volatile private var wantedRefresh = 0f
    @Volatile private var wantedPerApp: Boolean? = null

    /**
     * While the override is on, the compositor draws on the override's surface at the given scale and refresh with
     * per-app windows off (they would stay on the device's display and leave the other picture empty). The device's
     * windows (DesktopActivity after an unlock, SessionService, the settings pages) keep calling [setSurface],
     * [setPerApp], [setScale] and [setRefresh]: while the override is on those only remember their value, and turning
     * it off applies what they last asked for. The gate lives in these four functions so no caller changes.
     */
    @Synchronized fun outputOverride(on: Boolean, scale: Float, hz: Float) {
        if (on) {
            val first = !overrideOn
            overrideOn = true
            if (first) applyPerApp(false)
            applyScale(scale)
            nativeSetRefresh(hz)
            if (first) overrideSurfaceRef?.let { if (it.isValid) nativeSetSurface(it) }
        } else if (overrideOn) {
            overrideOn = false
            overrideSurfaceRef = null
            applyPerApp(wantedPerApp ?: context?.let { perAppWanted(it) } ?: false)
            if (wantedScale > 0f) applyScale(wantedScale)
            if (wantedRefresh > 0f) nativeSetRefresh(wantedRefresh)
            nativeSetSurface(desktopSurface?.takeIf { it.isValid })
        }
    }

    /** The override's surface (the compositor draws on it only while the override is on). */
    @Synchronized fun overrideSurface(surface: Surface) {
        overrideSurfaceRef = surface
        if (overrideOn) nativeSetSurface(surface)
    }

    @Synchronized fun overrideSurfaceGone(surface: Surface) {
        if (overrideSurfaceRef === surface) {
            overrideSurfaceRef = null
            if (overrideOn) nativeSetSurface(null)
        }
    }

    /** Linux's clipboard text, for a tap (called in addition to the device's own handling). */
    @Volatile var clipboardTap: ((String) -> Unit)? = null

    /** Each cursor change, for a tap (on the compositor thread). */
    @Volatile var cursorTap: ((Cursor) -> Unit)? = null

    @Volatile private var desktopSurface: Surface? = null

    /**
     * A new compositor (Linux restarted, or switched to another system) presents on the desktop
     * window that stayed open: its surface is not created again, so it is handed over here.
     */
    @Synchronized fun resendSurface() {
        val s = if (overrideOn) overrideSurfaceRef else desktopSurface
        s?.let { if (it.isValid) nativeSetSurface(it) }
    }

    /** Stops the compositor thread and releases every layer. */
    fun stop() {
        nativeStop()
        app.kestrel.linux.window.AppWindows.closeAll()
    }

    /** Called from the compositor thread when it ends (stop, error or panic): its windows go. */
    @JvmStatic fun onStopped() {
        app.kestrel.linux.ext.PcShare.instance.stop(false) // the extension shows the compositor's picture: it ends with it
        focusApp = null
        // a ring that was showing has no "off" coming any more
        mainHandler.post { for (l in gestureListeners.values) l(1, 0, 0, 0, 0) }
        onPointerCapture(-1)
        keymapText = null
        capsLock = false
        numLock = false
        // the owners remove their listeners when they detach; they hear the reset once
        mainHandler.post { for (l in keymapListeners) l() }
        app.kestrel.linux.window.AppWindows.closeAll()
        app.kestrel.linux.desktop.InputForwarder.dragEnded()
    }

    /** Output scale, 1.0–3.0 in 0.25 steps. */
    @Synchronized fun setScale(scale: Float) {
        wantedScale = scale
        if (overrideOn) return
        applyScale(scale)
    }

    private fun applyScale(scale: Float) {
        nativeSetScale(scale)
        // for a nested desktop's own compositor (KWin), which takes it at its start; the
        // compositor rounds to 25 % steps, and so does this
        val ctx = context ?: return
        val r = Math.round(scale.coerceIn(1f, 4f) * 4) / 4f
        try { java.io.File(app.kestrel.linux.session.Paths(ctx).run, "scale").writeText("$r\n") } catch (_: Exception) {}
    }
    /** The S Pen over host window [root]: flags 1 near, 2 touching, 4 side button, 8 eraser. */
    fun stylus(root: Int, x: Float, y: Float, pressure: Float, tiltX: Float, tiltY: Float, flags: Int, time: Long) =
        nativeStylus(root, x, y, pressure, tiltX, tiltY, flags, time)

    /** Text typed as key presses into the focused app (apps without text-input). */
    fun typeText(text: String) = nativeTypeText(text)

    /** What the on-screen keyboard did: UTF-8 byte counts and offsets; null: none. */
    fun imeUpdate(deleteBefore: Int, deleteAfter: Int, commit: String?, preedit: String?, preeditBegin: Int, preeditEnd: Int) =
        nativeImeUpdate(deleteBefore, deleteAfter, commit, preedit, preeditBegin, preeditEnd)

    /** Called from the compositor thread: the focused Linux text field changed. */
    @JvmStatic fun onIme(kind: Int, root: Int, text: String?, a: Int, b: Int, c: Int, d: Int) {
        val ctx = context ?: return
        app.kestrel.linux.input.ImeBridge.onEvent(ctx, kind, root, text ?: "", a, b, c, d)
    }

    /** Refresh rate (Hz) of the display the desktop window is on. */
    /** The desktop display's refresh rate, kept to give a compositor started again (0: none yet). */
    @Volatile var lastRefresh = 0f
        private set
    @Synchronized fun setRefresh(hz: Float) {
        lastRefresh = hz
        wantedRefresh = hz
        if (!overrideOn) nativeSetRefresh(hz)
    }

    fun input(kind: Int, a: Int = 0, b: Int = 0, x: Float = 0f, y: Float = 0f, time: Long = 0) =
        nativeInput(kind, a, b, x, y, time)

    /** Input from per-app window [root]; same kinds as [input]. */
    fun inputFrom(root: Int, kind: Int, a: Int = 0, b: Int = 0, x: Float = 0f, y: Float = 0f, time: Long = 0) =
        nativeInputFrom(root, kind, a, b, x, y, time)

    /** Per-app windows (DeX) instead of one desktop. */
    @Synchronized fun setPerApp(on: Boolean) {
        wantedPerApp = on
        if (overrideOn) return
        applyPerApp(on)
    }

    private fun applyPerApp(on: Boolean) {
        perAppNow = on
        nativeSetPerApp(on)
        tellGuestDecorations(on)
    }

    /** Whether the compositor was last told to give Linux apps their own windows. */
    @Volatile var perAppNow = false
        private set

    @Volatile private var decorationsSent: Boolean? = null

    /** The guest's title-bar buttons follow the mode; retried while the session is still starting. */
    private fun tellGuestDecorations(perApp: Boolean) {
        val ctx = context ?: return
        if (decorationsSent == perApp) return
        decorationsSent = perApp
        kotlin.concurrent.thread(name = "kestrel-decorations") {
            val apps = app.kestrel.linux.window.GuestApps(app.kestrel.linux.session.Paths(ctx))
            for (i in 0 until 40) {
                if (decorationsSent != perApp) return@thread // changed again meanwhile
                if (apps.decorations(perApp)) {
                    // touch-friendly controls: sent at every session start, once the launch FIFO answers
                    // a failed send is retried on its own (the decorations line is not sent twice for it)
                    val touch = app.kestrel.linux.session.Systems.of(ctx).get(app.kestrel.linux.session.Paths(ctx).system)?.touchFriendly ?: false
                    for (j in 0 until 20) {
                        if (decorationsSent != perApp || apps.touchFriendly(touch)) break
                        Thread.sleep(500)
                    }
                    return@thread
                }
                Thread.sleep(500)
            }
            decorationsSent = null // not delivered: try again next time
        }
    }

    /** Linux's GTK theme follows Android's dark mode; retried while the session starts. */
    fun applyTheme(ctx: android.content.Context) {
        val dark = (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        nativeSetDark(dark)
        if (themeSent == dark) return
        themeSent = dark
        val appCtx = ctx.applicationContext
        kotlin.concurrent.thread(name = "kestrel-theme") {
            val apps = app.kestrel.linux.window.GuestApps(app.kestrel.linux.session.Paths(appCtx))
            for (i in 0 until 40) {
                if (themeSent != dark) return@thread
                if (apps.theme(dark)) return@thread
                Thread.sleep(500)
            }
            themeSent = null
        }
    }
    @Volatile private var themeSent: Boolean? = null

    /** The session (and its launcher) restarted: the guest's decoration setting must be sent again. */
    fun sessionStarted() { decorationsSent = null; themeSent = null }
    fun setAppSurface(id: Int, surface: Surface?) = nativeSetAppSurface(id, surface)
    fun appWindowSize(id: Int, w: Int, h: Int) = nativeAppWindowSize(id, w, h)
    fun appWindowClose(id: Int) = nativeAppWindowClose(id)
    fun appWindowFocus(id: Int) = nativeAppWindowFocus(id)
    fun appWindowGone(id: Int) = nativeAppWindowGone(id)

    /**
     * The icon Linux window [id] gave itself (Windows programs do; most Linux apps leave it to
     * their desktop entry), or null. Asks the compositor thread and waits for it: call off the UI thread.
     */
    fun windowIcon(id: Int): android.graphics.Bitmap? {
        val b = nativeWindowIcon(id) ?: return null
        if (b.size < 8) return null
        val head = java.nio.ByteBuffer.wrap(b)
        val w = head.int
        val h = head.int
        if (w <= 0 || h <= 0 || b.size != 8 + w * h * 4) return null
        // premultiplied RGBA rows: ARGB_8888's own memory layout
        return android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888).apply {
            copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(b, 8, w * h * 4))
        }
    }

    /**
     * The Linux desktop of system [id]: `xfce`, `plasma` or `gnome`, from the system's
     * /etc/kestrel/desktop (kestrel-init reads the same file). The file may still hold a value of
     * the previous release (`touch`, `plasma-apps`, `gnome-apps`, kept so going back works):
     * it is read as its desktop here and its Touch shell switch is [shell].
     */
    fun desktop(ctx: android.content.Context, id: String): String = desktopAndShell(ctx, id).first

    /** Whether system [id]'s Touch shell is on (its metadata is the only store) and the desktop has what it needs. */
    fun shell(ctx: android.content.Context, id: String): Boolean = desktopAndShell(ctx, id).second

    private fun desktopAndShell(ctx: android.content.Context, id: String): Pair<String, Boolean> = try {
        val root = app.kestrel.linux.session.Paths(ctx).rootfsOf(id)
        val base = app.kestrel.linux.session.Systems.chosenDesktop(root)
        // a chosen desktop that is not installed is not replaced by another one: the session has no desktop,
        // and the shell (which needs one) is off with it
        if (!desktopInstalled(ctx, id, base)) base to false
        else {
            val on = app.kestrel.linux.session.Systems.of(ctx).get(id)?.shell == true
            // the shell needs its libraries whatever the base desktop (kestrel-init starts the desktop without it
            // otherwise, and the app must then run Plasma/GNOME nested, not as an apps-only mode)
            base to (on && desktopInstalled(ctx, id, "touch"))
        }
    } catch (_: Exception) { "xfce" to false }

    /** Whether system [id]'s chosen desktop is installed: false is an unfinished system, or a desktop removed since. */
    fun hasDesktop(ctx: android.content.Context, id: String): Boolean = desktopInstalled(ctx, id, desktop(ctx, id))

    /**
     * The desktop and its shell as the screens and the compositor's modes know them since before
     * the shell was a switch: `xfce`, `touch` (XFCE with the shell), `plasma`, `plasma-apps`
     * (Plasma with the shell), `gnome` and `gnome-apps`.
     */
    fun desktopChoice(ctx: android.content.Context, id: String): String {
        val (d, shell) = desktopAndShell(ctx, id)
        // "none": no desktop starts (not installed); nothing nested, no shell, no windows of a desktop's own
        if (!hasDesktop(ctx, id)) return "none"
        return when {
            !shell -> d
            d == "xfce" -> "touch"
            else -> "$d-apps"
        }
    }

    /**
     * Whether desktop [d] of system [id] has its own start program in the Linux system. kestrel-init asks
     * the guest's `kestrel-desktopd check` the same question; the app cannot run that without a session,
     * so this makes the same file checks: for the shell, its program (the guest tools bundle's, or the
     * system's own package's) and the GTK 4 layer-shell and PyGObject libraries it loads, in any
     * distribution's paths.
     */
    fun desktopInstalled(ctx: android.content.Context, id: String, d: String): Boolean {
        val paths = app.kestrel.linux.session.Paths(ctx)
        val root = paths.rootfsOf(id)
        fun has(vararg rel: String) = rel.any { java.io.File(root, it).exists() }
        fun inLibs(vararg rel: String) = listOf("usr/lib/aarch64-linux-gnu", "usr/lib64", "usr/lib").any { l -> rel.all { java.io.File(root, "$l/$it").exists() } }
        return when (d.removeSuffix("-apps")) {
            "xfce", "plasma", "gnome" -> app.kestrel.linux.session.Systems.desktopPresent(root, d, app.kestrel.linux.session.Systems.of(ctx).get(id)?.shell == true)
            // the shell and everything it loads (a half-installed one would leave no UI at all)
            "touch" -> {
                val bundled = try {
                    val gt = app.kestrel.linux.session.GuestTools(ctx, paths)
                    java.io.File(gt.dirOf(gt.id), "libexec/kestrel-shell").exists() // mounted at /opt/kestrel/tools/libexec/kestrel-shell
                } catch (_: Exception) { false }
                (bundled || has("usr/libexec/kestrel/kestrel-shell")) &&
                    inLibs("libgtk4-layer-shell.so.0") && inLibs("girepository-1.0/Gtk4LayerShell-1.0.typelib", "girepository-1.0/Gtk-4.0.typelib") &&
                    listOf("usr/lib", "usr/lib64").flatMap { l -> java.io.File(root, l).listFiles { f -> f.name.startsWith("python3") }.orEmpty().toList() }
                        .any { py -> java.io.File(py, "dist-packages/gi").exists() || java.io.File(py, "site-packages/gi").exists() }
            }
            else -> true
        }
    }

    val DESKTOPS = listOf("xfce", "touch", "plasma", "gnome", "plasma-apps", "gnome-apps")

    /**
     * System [id]'s scale: its own setting, else Android's own density factor (280 dpi → 175%),
     * so Linux text matches Android's size. Rounded to 25% steps by the compositor.
     */
    fun desktopScale(ctx: android.content.Context, id: String): Float {
        val saved = app.kestrel.linux.session.Systems.of(ctx).get(id)?.scale ?: 0f
        return if (saved > 0f) saved else ctx.resources.displayMetrics.density.coerceIn(1f, 3f)
    }

    /** [desktopScale] of the active system (the one Linux starts next). */
    fun desktopScale(ctx: android.content.Context): Float = desktopScale(ctx, app.kestrel.linux.session.Paths(ctx).system)

    /** The desktop (as [desktopChoice] names it) the running session started with; a new choice applies at the next start. */
    @Volatile var sessionDesktop: String? = null

    /**
     * KDE Plasma and GNOME bring their own compositor, nested in the desktop window (their
     * "-apps" variants run only the apps, in Kestrel's own windows).
     */
    fun nestedDesktop(ctx: android.content.Context) = (sessionDesktop ?: desktopChoice(ctx, app.kestrel.linux.session.Paths(ctx).system)) in listOf("plasma", "gnome")

    /** Tells the compositor whether a nested desktop compositor is its client. */
    fun setNested(on: Boolean) = nativeSetNested(on)

    /**
     * Which desktop runs nested ("plasma", "gnome"; "" for none): the touch choice that applies to the whole
     * desktop is kept under `desktop:<name>`, and the quick menu's "Touch in" row names it.
     */
    fun setNestedDesktop(name: String) = nativeSetNestedDesktop(name)

    /** The touch shell: one app at a time, each opening maximized, whatever the desktop (the shell is a switch). */
    fun touchDesktop(ctx: android.content.Context) = (sessionDesktop ?: desktopChoice(ctx, app.kestrel.linux.session.Paths(ctx).system)) in listOf("touch", "plasma-apps", "gnome-apps")

    fun setTouch(on: Boolean) = nativeSetTouch(on)

    /** Output pixels of the desktop's picture out of view at its top and bottom while the on-screen keyboard is up. */
    fun setSwitcherInset(top: Int, bottom: Int) = nativeSetSwitcherInset(top, bottom)

    /** Opens the window switcher by touch: shown at once, the first window selected, a tap on a tile picks it. */
    fun openSwitcher() = nativeOpenSwitcher()

    /** The distance a finger must move to count as moved (8 dp), in output pixels. */
    fun setTouchSlop(px: Float) = nativeSetTouchSlop(px)

    /** The per-app touch choices: lines `<app id>\t<kestrel|plain>`; replaces the compositor's map. */
    fun setTouchChoices(text: String) = nativeSetTouchChoices(text)

    /**
     * Desktops that keep every app inside the desktop window (Windows does not apply): KDE Plasma and GNOME, whose
     * own compositor runs nested. The Touch shell is not one: in app windows (DeX) each of its apps gets its own.
     */
    fun oneWindowDesktop(ctx: android.content.Context) = nestedDesktop(ctx)

    /**
     * Whether Linux apps should get their own Android windows: the setting, or Samsung DeX.
     * Never with a nested desktop: its own compositor arranges the windows inside one.
     */
    fun perAppWanted(ctx: android.content.Context): Boolean {
        val paths = app.kestrel.linux.session.Paths(ctx)
        val desktop = sessionDesktop ?: desktopChoice(ctx, paths.system)
        val mode = app.kestrel.linux.session.Systems.of(ctx).get(paths.system)?.windows
        return app.kestrel.linux.session.Systems.appWindows(desktop, mode, isDex(ctx))
    }

    /** Samsung DeX (desktop mode) is on; the field exists only on Samsung builds. */
    fun isDex(ctx: android.content.Context): Boolean = try {
        val c = ctx.resources.configuration
        val cls = c.javaClass
        cls.getField("semDesktopModeEnabled").getInt(c) == cls.getField("SEM_DESKTOP_MODE_ENABLED").getInt(cls)
    } catch (_: Throwable) { false }

    /** Context for opening per-app windows (the session service sets it). */
    @Volatile var context: android.content.Context? = null

    /** Called from the compositor thread: open (0), retitle (1), close (2) or minimize (3) a per-app window. */
    @JvmStatic fun onWindowEvent(kind: Int, id: Int, title: String?, appId: String?, w: Int, h: Int, parent: Int) {
        val ctx = context ?: return
        app.kestrel.linux.window.AppWindows.onEvent(ctx, kind, id, title ?: "", appId ?: "", w, h, parent)
    }

    /** Scenes presented so far (the overlay's frame rate). */
    fun frames(): Long = nativeFrames()

    /**
     * What draws Linux's graphics, for the performance overlay: read from the session-driver state recorded at
     * session start (the one choice every consumer reads); an absent file is software rendering.
     */
    fun graphics(ctx: android.content.Context): String =
        when (app.kestrel.linux.session.SessionMode.readDriver(app.kestrel.linux.session.Paths(ctx).run)) {
            app.kestrel.linux.session.Driver.TURNIP -> "GPU · Turnip"
            app.kestrel.linux.session.Driver.VENUS -> "GPU · Android driver (experimental)"
            app.kestrel.linux.session.Driver.SOFTWARE -> "Software rendering"
        }

    /** Offers Android's clipboard text to Linux. */
    fun setClipboard(text: String) = nativeSetClipboard(text)

    /** The bubble's Paste: [text] on Linux's clipboard and primary selection, then Shift+Insert. */
    fun paste(text: String) = nativePaste(text)

    /** Linux's clipboard text goes to Android's, whichever Kestrel window is open. */
    private fun toAndroidClipboard(text: String) {
        val ctx = context ?: return
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            ctx.getSystemService(android.content.ClipboardManager::class.java)
                .setPrimaryClip(android.content.ClipData.newPlainText("Linux", text))
        }
    }

    /** Called from a compositor helper thread. */
    @JvmStatic fun onClipboard(text: String?) {
        if (text == null) return
        clipboardTap?.invoke(text)
        toAndroidClipboard(text)
    }

    /** Per host window ([root] 0: the desktop): shows the Copy / Paste bubble; called on the main thread. */
    val selectionListeners = java.util.concurrent.ConcurrentHashMap<Int, (x: Int, y: Int, text: String) -> Unit>()

    /**
     * Called from a compositor helper thread: a double tap or a held drag selected [text] (the primary
     * selection changed during it), ending at pixel ([x], [y]) of host window [root].
     */
    @JvmStatic fun onSelection(root: Int, x: Int, y: Int, text: String?) {
        if (text.isNullOrEmpty()) return
        mainHandler.post { selectionListeners[root]?.invoke(x, y, text) }
    }

    /** The pointer Android should draw: a named shape (null: hidden) or a client-drawn image. */
    sealed class Cursor {
        data class Named(val name: String?) : Cursor()
        class Image(val bitmap: android.graphics.Bitmap, val hotX: Float, val hotY: Float) : Cursor()

        fun icon(ctx: android.content.Context): android.view.PointerIcon = when (this) {
            is Named -> android.view.PointerIcon.getSystemIcon(ctx, app.kestrel.linux.desktop.InputForwarder.pointerIconType(name))
            is Image -> android.view.PointerIcon.create(bitmap, hotX, hotY)
        }
    }

    /** Android lets only the focused app read the clipboard: a window that gains focus passes it on. */
    fun syncClipboardFrom(ctx: android.content.Context) {
        val clip = ctx.getSystemService(android.content.ClipboardManager::class.java).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
        if (!text.isNullOrEmpty()) setClipboard(text)
    }

    /** The last cursor, for a window that gains focus later. */
    @Volatile var cursor: Cursor = Cursor.Named("default")
        private set

    /** Receives each cursor change (on the compositor thread). */
    @Volatile var cursorListener: ((Cursor) -> Unit)? = null

    /**
     * Called from the compositor thread: feedback for a touch gesture. [kind] 0 ring on (at [x], [y]
     * of host window [root]; [a] ms elapsed, [b] ms until full), 1 ring off, 2 tick ([a] 0 right-click,
     * 1 drag start). The ring and the ticks are drawn by the app.
     */
    @JvmStatic fun onGesture(kind: Int, root: Int, x: Int, y: Int, a: Int, b: Int) {
        mainHandler.post {
            // the ring belongs to the window the finger is in; "off" and the ticks go to every window
            // (a tick sounds only in the one that has focus)
            if (kind == 0) gestureListeners[root]?.invoke(kind, x, y, a, b)
            else for (l in gestureListeners.values) l(kind, x, y, a, b)
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Per host window ([root] 0: the desktop): draws the ring and ticks; called on the main thread. */
    val gestureListeners = java.util.concurrent.ConcurrentHashMap<Int, (kind: Int, x: Int, y: Int, a: Int, b: Int) -> Unit>()

    /** The app that last got the keyboard focus, for the quick menu's per-app touch choice. */
    class FocusApp(val appId: String, val title: String, val x11: Boolean)
    @Volatile var focusApp: FocusApp? = null
        private set

    /** Called from the compositor thread: keyboard focus moved to a window of this app (kind 0 Wayland, 1 X11). */
    @JvmStatic fun onFocusApp(appId: String?, title: String?, kind: Int) {
        focusApp = FocusApp(appId ?: "", title ?: "", kind == 1)
        mainHandler.post { app.kestrel.linux.input.PadRepo.appFocused(appId ?: "") }
    }

    /** Called from the compositor thread. */
    @JvmStatic fun onCursor(name: String?) {
        cursor = Cursor.Named(name)
        cursorListener?.invoke(cursor)
        cursorTap?.invoke(cursor)
    }

    /** Called from the compositor thread: a client-drawn cursor (straight-alpha ARGB pixels). */
    @JvmStatic fun onCursorImage(pixels: IntArray, w: Int, h: Int, hotX: Int, hotY: Int) {
        if (w <= 0 || h <= 0 || pixels.size < w * h) return
        val bmp = android.graphics.Bitmap.createBitmap(pixels, w, h, android.graphics.Bitmap.Config.ARGB_8888)
        cursor = Cursor.Image(bmp, hotX.toFloat().coerceIn(0f, w - 1f), hotY.toFloat().coerceIn(0f, h - 1f))
        cursorListener?.invoke(cursor)
        cursorTap?.invoke(cursor)
    }

    /** What the keys of the user's layout print (the compositor's `keylabels` text), or null before the first report. */
    @Volatile var keymapText: String? = null
        private set
    @Volatile var capsLock = false
        private set
    @Volatile var numLock = false
        private set
    /** Run on the main thread after the labels or the lock state changed. */
    val keymapListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Called from the compositor thread: the keys of the user's layout changed (and once at start). */
    @JvmStatic fun onKeymap(text: String) {
        keymapText = text
        android.util.Log.i("kestrel-keys", "keymap ${text.lineSequence().first().removePrefix("layout ")} keys=${text.lineSequence().count() - 1}")
        mainHandler.post { for (l in keymapListeners) l() }
    }

    /** Called from the compositor thread: Caps Lock or Num Lock changed. */
    @JvmStatic fun onKeyLocks(caps: Boolean, num: Boolean) {
        capsLock = caps
        numLock = num
        android.util.Log.i("kestrel-keys", "locks caps=${if (caps) 1 else 0} num=${if (num) 1 else 0}")
        mainHandler.post { for (l in keymapListeners) l() }
    }

    /** Debug: switches the keyboard layout to the xkb layout [name] (`us`, `de`). */
    fun setLayout(name: String) = nativeSetLayout(name)

    /** The host window whose mouse a Linux pointer lock captures, or -1. */
    @Volatile var captureRoot = -1
        private set
    val captureListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    /** Called from the compositor thread. */
    @JvmStatic fun onPointerCapture(root: Int) {
        captureRoot = root
        for (l in captureListeners) l()
    }

    /** Android ended the capture: the compositor ends the lock. */
    fun captureLost() {
        captureRoot = -1
        nativeCaptureLost()
    }

    @JvmStatic private external fun nativeCaptureLost()
    @JvmStatic private external fun nativeStart(runtimeDir: String, xkbRoot: String, launcher: String, rootfs: String, state: String, driver: Int, user: String, tools: String)
    @JvmStatic private external fun nativeSetSurface(surface: Surface?)
    @JvmStatic private external fun nativeStop()
    @JvmStatic private external fun nativeSetScale(scale: Float)
    @JvmStatic private external fun nativeSetRefresh(hz: Float)
    @JvmStatic private external fun nativeTypeText(text: String)
    @JvmStatic private external fun nativeStylus(root: Int, x: Float, y: Float, pressure: Float, tiltX: Float, tiltY: Float, flags: Int, time: Long)
    @JvmStatic private external fun nativeImeUpdate(deleteBefore: Int, deleteAfter: Int, commit: String?, preedit: String?, preeditBegin: Int, preeditEnd: Int)
    @JvmStatic private external fun nativeSetClipboard(text: String)
    @JvmStatic private external fun nativePaste(text: String)
    @JvmStatic private external fun nativeSetLayout(name: String)
    @JvmStatic private external fun nativeFrames(): Long
    @JvmStatic private external fun nativeInputFrom(root: Int, kind: Int, a: Int, b: Int, x: Float, y: Float, time: Long)
    @JvmStatic private external fun nativeSetPerApp(on: Boolean)
    @JvmStatic private external fun nativeSetDark(on: Boolean)
    @JvmStatic private external fun nativeSetNested(on: Boolean)
    @JvmStatic private external fun nativeSetNestedDesktop(name: String)
    @JvmStatic private external fun nativeSetTouch(on: Boolean)
    @JvmStatic private external fun nativeSetSwitcherInset(top: Int, bottom: Int)
    @JvmStatic private external fun nativeOpenSwitcher()
    @JvmStatic private external fun nativeSetTouchSlop(px: Float)
    @JvmStatic private external fun nativeSetTouchChoices(text: String)
    @JvmStatic private external fun nativeSetAppSurface(id: Int, surface: Surface?)
    @JvmStatic private external fun nativeAppWindowSize(id: Int, w: Int, h: Int)
    @JvmStatic private external fun nativeAppWindowClose(id: Int)
    @JvmStatic private external fun nativeAppWindowFocus(id: Int)
    @JvmStatic private external fun nativeAppWindowGone(id: Int)
    @JvmStatic private external fun nativeWindowIcon(id: Int): ByteArray?
    @JvmStatic private external fun nativeInput(kind: Int, a: Int, b: Int, x: Float, y: Float, time: Long)
}
