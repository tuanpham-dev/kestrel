package app.kestrel.linux.desktop

import app.kestrel.linux.session.GuestDesktop
import android.Manifest
import android.app.Activity
import android.os.Bundle
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import app.kestrel.linux.input.FingerFilter
import app.kestrel.linux.input.PalmScope
import app.kestrel.linux.Compositor
import app.kestrel.linux.ext.PcShare
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme

/**
 * Fullscreen desktop: lends its surface to the compositor running in [SessionService] and
 * forwards input to it. Positions are view pixels, which equal output pixels.
 */
class DesktopActivity : Activity(), SurfaceHolder.Callback {
    private lateinit var view: SurfaceView
    private lateinit var root: android.widget.FrameLayout
    private lateinit var overlay: PerfOverlay
    private var menu: android.view.View? = null
    private var edgeStart: Float = -1f
    /** The first finger's down while it is held in the right-edge strip: replayed if a second finger ends the menu swipe. */
    private var edgeDown: MotionEvent? = null
    /** The strip's touch was held too long to start a three-finger gesture when a second finger came: its rest is dropped. */
    private var edgeDropped = false

    /** Android's Back while the Linux picture shows is the quick menu's, the bubble's or Linux's. */
    private val back = app.kestrel.linux.input.BackRouter.Hook(
        this,
        { app.kestrel.linux.input.BackRouter.State(linuxShowing(), menu != null, bubbleOpen = ::bubble.isInitialized && bubble.showing, panelOpen = ::panel.isInitialized && panel.open, keyboardOpen = app.kestrel.linux.input.PcKeyboard.of(view)?.backTakes() == true) },
    ) { d ->
        when (d) {
            app.kestrel.linux.input.BackRouter.Decision.CLOSE_PANEL -> panel.hide()
            app.kestrel.linux.input.BackRouter.Decision.CLOSE_MENU -> hideMenu()
            app.kestrel.linux.input.BackRouter.Decision.CLOSE_BUBBLE -> bubble.hide()
            app.kestrel.linux.input.BackRouter.Decision.CLOSE_KEYBOARD -> app.kestrel.linux.input.PcKeyboard.of(view)?.trigger(app.kestrel.linux.input.PcKeyboardPolicy.T.BACK)
            app.kestrel.linux.input.BackRouter.Decision.TO_LINUX -> input.back()
            else -> {}
        }
    }

    /** A running system's picture is in front: no start, stop or failure card over it. */
    private fun linuxShowing() = SessionService.state is app.kestrel.linux.session.Supervisor.State.Running && failure == null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // while the extension shows the desktop, every way in (notification, Settings, per-app window, Creating, host request) lands on its page
        if (PcShare.instance.sharing) { redirectedToExtension = true; PcShare.instance.open(this); finish(); return }
        current = java.lang.ref.WeakReference(this)
        notificationTapped(intent)
        menuRequested(intent)
        devLocalNetSheet(intent)
        val quiet = app.kestrel.linux.install.Installer.recoverAtStart(app.kestrel.linux.session.Paths(this))
        // the active system gone (removed by hand): another installed one starts instead (not
        // while an install or restore has it renamed for a moment)
        if (quiet) app.kestrel.linux.session.Paths(this).let { p -> if (!p.isInstalled()) p.installed().firstOrNull()?.let { p.select(it) } }
        if (!app.kestrel.linux.session.Paths(this).isInstalled()) {
            // no system installed: Home offers to create one
            startActivity(android.content.Intent(this, app.kestrel.linux.home.HomeActivity::class.java))
            finish()
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        view = app.kestrel.linux.input.KestrelView(this, 0)
        view.holder.addCallback(this)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        view.setOnTouchListener { _, e -> onPointerEvent(e) }
        view.setOnGenericMotionListener { _, e -> onPointerEvent(e) }
        view.setOnDragListener { _, e -> input.dragEvent(e) }
        app.kestrel.linux.window.AppWindows.desktopView = java.lang.ref.WeakReference(view)
        root = android.widget.FrameLayout(this)
        root.addView(view)
        trackpad = Trackpad(0, { k, a, b, x, y, t -> Compositor.input(k, a, b, x, y, t) }, resources.displayMetrics.density)
        pointer = CursorOverlay(this, trackpad)
        trackpad.onMoved = { pointer.invalidate() }
        // Keep pointer in Linux: the captured mouse moves the drawn pointer, which starts where the last mouse was
        (view as app.kestrel.linux.input.KestrelView).let { kv ->
            kv.capturedInput.keptStart = { if (trackpad.x >= 0f) trackpad.x to trackpad.y else null }
            kv.capturedInput.onKeptAt = { x, y -> trackpad.mouseAt(x, y) }
            kv.keptHeld = { on -> keptHeld = on; syncPointer() }
            kv.uiOver = { ::panel.isInitialized && (panel.open || menu != null || !linuxShowing()) }
        }
        // both mouse buttons held: the quick panel, at the pointer
        input.onChordPanel = { x, y -> openPanel(x, y) }
        // Ctrl and Alt alone let the pointer go
        input.onCtrlAlt = {
            val p = getSharedPreferences("desktop", MODE_PRIVATE)
            if (p.getBoolean(app.kestrel.linux.input.PointerKeep.PREF, false)) {
                p.edit().putBoolean(app.kestrel.linux.input.PointerKeep.PREF, false).apply()
                android.widget.Toast.makeText(this, app.kestrel.linux.input.PointerKeep.RELEASED_MESSAGE, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        root.addView(pointer, android.widget.FrameLayout.LayoutParams(-1, -1))
        // the press-and-hold ring: over the picture and the pointer, under the handle and the menu
        gestures = GestureOverlay(this)
        root.addView(gestures, android.widget.FrameLayout.LayoutParams(-1, -1))
        // the Copy / Paste bubble: shown over the picture where a double tap or a held drag selected text
        bubble = SelectionBubble(this, root, view as app.kestrel.linux.input.KestrelView, 0) { uiChanged() }
        // the quick panel: opened by the three-finger hold, above the picture and the ring, under the quick menu
        panel = QuickPanel(this, root, view as app.kestrel.linux.input.KestrelView, quick) { uiChanged() }
        // only its own bounds take touches; above Linux and the pointer, below the handle and the menu
        overlay = PerfOverlay(this, root)
        root.addView(overlay, android.widget.FrameLayout.LayoutParams(-2, -2, android.view.Gravity.TOP or android.view.Gravity.START))
        addMenuHandle()
        Theme.listen(this) { retheme(it) }
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> trackpad.width = v.width; trackpad.height = v.height; scheduleOutputSize() }
        keyRow = app.kestrel.linux.input.KeyRow.attach(this, root, 0)
        app.kestrel.linux.input.PcKeyboard.of(view)?.onChange = { back.update(); uiChanged() }
        // the layout name card types hardware keys itself; none that would reach Linux do while it is up
        input.keyHook = { e -> app.kestrel.linux.input.PcKeyboard.of(view).let { if (it == null) false else it.nameKey(e) } }
        view.requestFocus()
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        window.setDecorFitsSystemWindows(false)
        // Kestrel moves and resizes the picture itself: Android must not pan the whole window when the keyboard opens
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        window.insetsController?.let {
            it.hide(WindowInsets.Type.systemBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        Compositor.cursorListener = cursorListener
        Compositor.gestureListeners[0] = gestureListener
        Compositor.selectionListeners[0] = selectionListener
        Compositor.captureListeners.add(captureListener)
        getSharedPreferences("desktop", MODE_PRIVATE).registerOnSharedPreferenceChangeListener(prefsListener)
        SessionService.observe(stateObserver)
        showFailure(SessionService.state)
        endIfStopped(SessionService.state)
    }

    /** A start that failed shows its reason in this window, never a black screen. */
    private val stateObserver: (app.kestrel.linux.session.Supervisor.State) -> Unit = { s -> runOnUiThread { if (!isDestroyed) { showFailure(s); endIfStopped(s) } } }
    private var wasActive = false

    /**
     * Linux was stopped while this window showed it (the notification's Stop): the window closes and Home shows, not
     * a black frame until Back. A start that has not begun yet is no stop; a restart (stop, then start at once) keeps
     * the window.
     */
    private fun endIfStopped(s: app.kestrel.linux.session.Supervisor.State) {
        val active = s == app.kestrel.linux.session.Supervisor.State.Starting || s == app.kestrel.linux.session.Supervisor.State.Running ||
            s == app.kestrel.linux.session.Supervisor.State.Stopping
        if (active) { wasActive = true; return }
        if (s != app.kestrel.linux.session.Supervisor.State.Stopped || !wasActive) return
        root.postDelayed({
            if (isDestroyed || isFinishing || SessionService.state != app.kestrel.linux.session.Supervisor.State.Stopped) return@postDelayed
            if (hasWindowFocus()) startActivity(android.content.Intent(this, app.kestrel.linux.home.HomeActivity::class.java))
            finish()
        }, 1500)
    }
    private var failure: android.view.View? = null
    private var failureSig = ""
    private val failurePoll = object : Runnable {
        override fun run() {
            if (isDestroyed) return
            showFailure(SessionService.state)
            root.postDelayed(this, 1500)
        }
    }

    /**
     * What the window shows instead of a desktop: the reason a start failed, or "No desktop is installed" when
     * the session runs without one (an unfinished system, or its desktop removed), or, while Finish install runs
     * in it, that it installs the desktop. Never a black screen.
     */
    private fun showFailure(s: app.kestrel.linux.session.Supervisor.State) {
        showFailureCard(s)
        uiChanged()
    }

    private fun showFailureCard(s: app.kestrel.linux.session.Supervisor.State) {
        val p = app.kestrel.linux.session.Paths(this)
        val id = SessionService.stateSystem ?: p.system
        val systems = app.kestrel.linux.session.Systems.of(this)
        val info = systems.get(id)
        val up = s is app.kestrel.linux.session.Supervisor.State.Starting || s is app.kestrel.linux.session.Supervisor.State.Running
        // what Linux itself says about the desktop (kestrel-init's session-state); no answer (an older bundle, or not
        // written yet): the files decide, as before
        val guest = if (up) GuestDesktop.read(p) else null
        val guestFailed = guest as? GuestDesktop.Failed
        val noDesktop = s !is app.kestrel.linux.session.Supervisor.State.Failed && up && guestFailed == null && when (guest) {
            GuestDesktop.None -> true
            is GuestDesktop.Started -> false
            else -> info != null && systems.unfinished(info)
        }
        if (s !is app.kestrel.linux.session.Supervisor.State.Failed && guestFailed == null && !noDesktop) {
            failure?.let { root.removeView(it) }; failure = null; failureSig = ""
            return
        }
        // rebuilt only when what it says changes (this is also called by a poll)
        val sig = listOf(s::class.simpleName, (s as? app.kestrel.linux.session.Supervisor.State.Failed)?.reason, guestFailed?.reason, noDesktop, id,
            app.kestrel.linux.create.CreateService.isRunning(id), info?.installFailure?.reason, Theme.tokens(this).dark).joinToString("|")
        if (failure != null && sig == failureSig) return
        failureSig = sig
        failure?.let { root.removeView(it) }
        hideMenu()
        val t = Theme.tokens(this)
        val k = Kit(this, t)
        fun text(v: String, size: Float, color: Int, bold: Boolean = false) = android.widget.TextView(this).apply {
            text = v; textSize = size; setTextColor(color)
            typeface = android.graphics.Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
        }
        val name = info?.name?.ifBlank { null } ?: p.label(id)
        fun home() = startActivity(android.content.Intent(this@DesktopActivity, app.kestrel.linux.home.HomeActivity::class.java))
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(k.dp(24), k.dp(24), k.dp(24), k.dp(24))
        }
        val lp = { top: Int -> android.widget.LinearLayout.LayoutParams(-2, k.dp(48)).apply { topMargin = k.dp(top) } }
        if (guestFailed != null) {
            // kestrel-init could not start the desktop (for example its user is missing): the reason, and Home
            col.addView(text("The desktop of $name did not start", 22f, t.text, true).apply { isAccessibilityHeading = true })
            col.addView(text(guestFailed.reason, 15f, t.text2), android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(8) })
            col.addView(k.primaryButton("Back to Home") { home() }, lp(20))
        } else if (s is app.kestrel.linux.session.Supervisor.State.Failed) {
            col.addView(text("$name failed to start", 22f, t.text, true).apply { isAccessibilityHeading = true })
            col.addView(text(s.reason, 15f, t.text2), android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(8) })
            if (s.detail.isNotBlank()) col.addView(text(s.detail, 12f, t.muted).apply {
                typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true)
            }, android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(12) })
            col.addView(k.primaryButton("Back to Home") { home() }, lp(20))
        } else if (app.kestrel.linux.create.CreateService.isRunning(id)) {
            // Finish install is running in this session
            col.addView(text("Installing the desktop", 22f, t.text, true).apply { isAccessibilityHeading = true })
            col.addView(text("$name has no desktop yet. Kestrel is installing the one you chose; it opens when that is done.", 15f, t.text2), android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(8) })
            col.addView(k.primaryButton("Show progress") {
                startActivity(android.content.Intent(this@DesktopActivity, app.kestrel.linux.create.CreatingActivity::class.java).putExtra("id", id))
            }, lp(20))
            col.addView(k.outlineButton("Back to Home") { home() }, lp(10))
        } else {
            col.addView(text("No desktop is installed", 22f, t.text, true).apply { isAccessibilityHeading = true })
            col.addView(text("$name has no desktop yet, so there is nothing to show. Finish install downloads the one you chose, or pick another one in Settings.", 15f, t.text2), android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(8) })
            if (info?.installFailure != null) col.addView(text(info.installFailure.reason, 13f, t.danger), android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(10) })
            col.addView(k.primaryButton("Finish install") {
                val i = systems.get(id) ?: return@primaryButton
                app.kestrel.linux.create.CreateService.askFinish(this@DesktopActivity, i) {
                    startActivity(android.content.Intent(this@DesktopActivity, app.kestrel.linux.create.CreatingActivity::class.java).putExtra("id", id))
                }
            }, lp(20))
            col.addView(k.outlineButton("Settings") {
                startActivity(android.content.Intent(this@DesktopActivity, app.kestrel.linux.ui.SettingsActivity::class.java).putExtra("system", id))
            }, lp(10))
            col.addView(k.textButton("Back to Home") { home() }, lp(6))
        }
        val panel = android.widget.FrameLayout(this).apply {
            setBackgroundColor(t.bg); isClickable = true
            contentDescription = if (guestFailed != null) "The desktop did not start" else if (s is app.kestrel.linux.session.Supervisor.State.Failed) "Linux failed to start" else "No desktop is installed"
            addView(android.widget.ScrollView(this@DesktopActivity).apply { addView(col) }, android.widget.FrameLayout.LayoutParams(dp(520).coerceAtMost(resources.displayMetrics.widthPixels), -2, android.view.Gravity.CENTER))
        }
        root.addView(panel, android.widget.FrameLayout.LayoutParams(-1, -1))
        failure = panel
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Settings beside the desktop (split screen, DeX): touch mode and speed apply at once. */
    private val prefsListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "touch" || key == "pointer_speed" || key == "scale") applyTouchMode()
        if (key == "scale") writeOutputSize()
        if (key == "overlay") startOverlay()
    }

    private val cursorListener: (Compositor.Cursor) -> Unit = { c -> view.post { view.pointerIcon = c.icon(this); pointer.invalidate() } }
    private val captureListener: () -> Unit = { pointer.postInvalidate() }
    private var keyRow: app.kestrel.linux.input.KeyRow? = null
    private lateinit var trackpad: Trackpad
    private lateinit var pointer: CursorOverlay
    private lateinit var gestures: GestureOverlay
    private lateinit var bubble: SelectionBubble
    private lateinit var panel: QuickPanel

    /** What the quick panel's buttons and the quick menu's rows share. */
    private val quick: QuickActions by lazy {
        QuickActions(object : QuickActions.Host {
            override val ctx get() = this@DesktopActivity
            override val root get() = 0
            override fun view() = view
            override fun touchModeChanged() { releaseHeld(); applyTouchMode(); if (trackpadOn()) pointer.active = true }
            override fun openFullMenu() = showMenu()
        })
    }

    /** The hold opened the panel at ([x], [y]) of the picture: an open menu and bubble give way. */
    private fun openPanel(x: Float, y: Float) {
        hideMenu()
        if (::bubble.isInitialized) bubble.hide()
        panel.show(x, y)
    }

    /** From a per-app window's "More": the quick menu opens here once this window is in front. */
    private var openMenuAsked = false

    /** Debug builds: `--ez dev_localnet_sheet true` shows the local-network sheet without asking Android (to look at it below Android 17). */
    private fun devLocalNetSheet(i: android.content.Intent?) {
        if (!app.kestrel.linux.BuildConfig.DEBUG || i?.getBooleanExtra(EXTRA_DEV_LOCALNET_SHEET, false) != true) return
        i.removeExtra(EXTRA_DEV_LOCALNET_SHEET)
        intent?.removeExtra(EXTRA_DEV_LOCALNET_SHEET) // a recreation does not show it again
        Warnings.localNetwork(this)
    }

    companion object {
        /** Intent extra: open the quick menu once this window is in front (the panel's More, from a per-app window). */
        const val EXTRA_OPEN_MENU = "open_menu"
        private const val EXTRA_DEV_LOCALNET_SHEET = "dev_localnet_sheet"

        /** The open desktop window of this process (the extension closes it while it shows the desktop itself). */
        @Volatile var current: java.lang.ref.WeakReference<DesktopActivity>? = null
    }
    private fun menuRequested(i: android.content.Intent?) {
        if (i?.getBooleanExtra(EXTRA_OPEN_MENU, false) != true) return
        i.removeExtra(EXTRA_OPEN_MENU)
        // the activity's own (launch) intent too, or a recreation would open the menu again
        intent?.removeExtra(EXTRA_OPEN_MENU)
        if (i !== intent) setIntent(i)
        openMenuAsked = true
    }
    /** Direct touch only: in trackpad mode a selection shows no bubble. */
    private val selectionListener: (Int, Int, String) -> Unit = { x, y, t -> if (::bubble.isInitialized && !trackpadOn()) bubble.show(x, y, t) }
    private val gestureListener: (Int, Int, Int, Int, Int) -> Unit = { k, x, y, a, b -> gestures.onGesture(k, x, y, a, b) }

    private var outputSizeTimer: Runnable? = null

    /** Writes the size once the keyboard's animation has settled (no resize thrash for a nested desktop). */
    private fun scheduleOutputSize() {
        outputSizeTimer?.let { view.removeCallbacks(it) }
        val t = Runnable { outputSizeTimer = null; writeOutputSize() }
        outputSizeTimer = t
        view.postDelayed(t, 300)
    }

    /**
     * The desktop's size in Linux units, for a nested GNOME (its window has a fixed size, taken
     * when it starts).
     */
    private fun writeOutputSize() {
        outputSizeTimer?.let { view.removeCallbacks(it) }
        outputSizeTimer = null
        val k = desktopScale().let { Math.round(it * 4) / 4f }
        // the lifted size: the view is shorter while Android's keyboard and the key row shrink it
        val h = view.height
        // a window too small for any desktop (DeX restoring it small, mid-resize) keeps the last size; a phone-width
        // window (390 x 600 logical) is written so a nested KWin or GNOME follows it
        if (view.width / k < 320 || h / k < 320) return
        try {
            java.io.File(app.kestrel.linux.session.Paths(this).run, "output").writeText("${Math.round(view.width / k)} ${Math.round(h / k)}\n")
        } catch (_: Exception) {}
    }

    /** Trackpad mode (Settings, or the quick panel): the touchscreen moves a pointer instead of touching. */
    private fun trackpadOn() = getSharedPreferences("desktop", MODE_PRIVATE).getString("touch", "direct") == "trackpad"

    /** The drawn pointer is shown for trackpad mode and while the kept mouse holds capture: it never drops out of either. */
    private var keptHeld = false
    private fun syncPointer() { pointer.active = trackpadOn() || keptHeld }

    /** The panel, menu or a failure screen came or went: Back's state, and the mouse is Android's while they are over the picture. */
    private fun uiChanged() {
        back.update()
        // an overlaying PC keyboard (see-through, landscape, Game) steps aside for the panel, the menu and the cards
        app.kestrel.linux.input.PcKeyboard.of(view)?.suspend(::panel.isInitialized && (panel.open || menu != null || !linuxShowing()))
        (view as? app.kestrel.linux.input.KestrelView)?.refreshCapture()
    }

    /** The touch mode flipped: no button or touch of the old mode stays held in Linux. */
    private fun releaseHeld() {
        val t = android.os.SystemClock.uptimeMillis()
        trackpad.releaseAll(t)
        input.cancelTouch(t)
        padGesture = false
    }

    private fun applyTouchMode() {
        val prefs = getSharedPreferences("desktop", MODE_PRIVATE)
        trackpad.speed = prefs.getFloat("pointer_speed", 1f)
        trackpad.scale = desktopScale().let { Math.round(it * 4) / 4f }
        syncPointer()
    }

    /** onCreate sent the user to the extension's page and finished: nothing below was set up. */
    private var redirectedToExtension = false

    override fun onDestroy() {
        if (redirectedToExtension) { super.onDestroy(); return }
        if (current?.get() === this) current = null
        app.kestrel.linux.input.KeyCaptureService.unfocus(input)
        app.kestrel.linux.input.StickyMods.releaseFor(0)
        // a desktop window on another display may already have taken it
        if (Compositor.cursorListener === cursorListener) Compositor.cursorListener = null
        Compositor.gestureListeners.remove(0, gestureListener)
        Compositor.selectionListeners.remove(0, selectionListener)
        Compositor.captureListeners.remove(captureListener)
        getSharedPreferences("desktop", MODE_PRIVATE).unregisterOnSharedPreferenceChangeListener(prefsListener)
        SessionService.unobserve(stateObserver)
        back.release()
        fingers.release()
        edgeDown?.recycle(); edgeDown = null
        super.onDestroy()
    }

    /** Opening the desktop starts the session (again, if it was stopped from the notification). */
    override fun onResume() {
        super.onResume()
        SessionService.start(this)
        app.kestrel.linux.input.TouchpadSettings.start(this)
        Compositor.setPerApp(Compositor.perAppWanted(this))
        app.kestrel.linux.window.AppWindows.retryPending(this)
        showFailure(SessionService.state) // a Finish install that ended while this window was behind
        root.removeCallbacks(failurePoll); root.postDelayed(failurePoll, 1500)
        startOverlay()
        pointer.reload()
        applyTouchMode()
        Warnings.check(this)
        watchTick()
        if (openMenuAsked) root.post { if (openMenuAsked) { openMenuAsked = false; showMenu() } }
    }

    private var tickWatch: android.os.FileObserver? = null

    /** The shell writes `tick` in the run directory when a swipe took Home or Apps; the app ticks. */
    private fun watchTick() {
        tickWatch?.stopWatching()
        val dir = app.kestrel.linux.session.Paths(this).run
        dir.mkdirs()
        val o = object : android.os.FileObserver(dir, CLOSE_WRITE or MOVED_TO) {
            override fun onEvent(event: Int, path: String?) {
                val kind = app.kestrel.linux.input.Haptics.tickFor(path) ?: return
                view.post { app.kestrel.linux.input.Haptics.tick(view, kind) }
            }
        }
        o.startWatching()
        tickWatch = o
    }

    /** Opening Kestrel again (launcher, notification) re-checks the window mode. */
    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        if (PcShare.instance.sharing) { PcShare.instance.open(this); finish(); return }
        notificationTapped(intent)
        menuRequested(intent)
        devLocalNetSheet(intent)
        Compositor.setPerApp(Compositor.perAppWanted(this))
        if (openMenuAsked && ::root.isInitialized) root.post { if (openMenuAsked) { openMenuAsked = false; showMenu() } }
    }

    /** Opened from a Linux notification: Linux hears it was tapped (its app may raise a window). */
    private fun notificationTapped(i: android.content.Intent?) {
        if (i?.action != app.kestrel.linux.integration.HostRequests.ACTION_NOTIFICATION) return
        val id = i.getIntExtra("id", -1)
        if (id < 0) return
        getSystemService(android.app.NotificationManager::class.java).cancel(app.kestrel.linux.integration.HostRequests.TAG, id)
        kotlin.concurrent.thread { app.kestrel.linux.integration.HostRequests.reply(this, id, "default") }
        i.action = null
    }

    /** DeX switching on or off, and moving to another display, arrive as configuration changes. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        Compositor.setPerApp(Compositor.perAppWanted(this))
        Compositor.applyTheme(this)
        applyDisplay()
        // a keyboard folded away or back (the book cover): the key row follows
        keyRow?.update?.invoke()
    }

    override fun onPause() {
        tickWatch?.stopWatching(); tickWatch = null
        app.kestrel.linux.input.TouchpadSettings.stop(this)
        overlay.stop()
        root.removeCallbacks(failurePoll)
        super.onPause()
    }

    /** The performance overlay shows or hides with the setting, and samples once a second while shown. */
    private fun startOverlay() {
        val on = getSharedPreferences("desktop", MODE_PRIVATE).getBoolean("overlay", false)
        overlay.visibility = if (on) android.view.View.VISIBLE else android.view.View.GONE
        if (on) overlay.start() else overlay.stop()
    }

    /**
     * A small handle on the right edge that opens the quick menu with a tap (the edge swipe is
     * hard to find); dragged up or down, it stays where it was put.
     */
    private fun addMenuHandle() {
        val d = resources.displayMetrics.density
        val prefs = getSharedPreferences("desktop", MODE_PRIVATE)
        // a 6 x 44 dp visual in the handle token, inside a 24 x 64 dp touch area at the right edge
        val bar = android.view.View(this).apply { background = handleShape(Theme.tokens(this@DesktopActivity)) }
        handleBar = bar
        val handle = android.widget.FrameLayout(this).apply {
            contentDescription = "Kestrel menu"
            addView(bar, android.widget.FrameLayout.LayoutParams((6 * d).toInt(), (44 * d).toInt(), android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL))
        }
        handleView = handle
        val lp = android.widget.FrameLayout.LayoutParams((24 * d).toInt(), (64 * d).toInt(), android.view.Gravity.END or android.view.Gravity.TOP)
        root.addView(handle, lp)
        // where it was left: a fraction of the height (the window size changes)
        var dragging = false
        fun place(frac: Float) {
            val h = root.height - lp.height
            val top = (frac.coerceIn(0f, 1f) * h).toInt()
            // only when it changes (setting the same layout again would loop layout passes)
            if (h > 0 && top != lp.topMargin) { lp.topMargin = top; handle.layoutParams = lp }
        }
        // again only when the window's height changed, and never in the middle of a drag
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (!dragging && bottom - top != oldBottom - oldTop) root.post { place(prefs.getFloat("handle_y", 0.5f)) }
        }
        root.post { place(prefs.getFloat("handle_y", 0.5f)) }
        var startTop = 0
        val finger = app.kestrel.linux.input.Haptics.Handle.Tracker(8 * d)
        handle.setOnTouchListener { _, e ->
            // a finger's handle; a mouse or a pen reaches Linux under it
            if (e.getToolType(0) != MotionEvent.TOOL_TYPE_FINGER) return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { finger.down(e.rawY); startTop = lp.topMargin; dragging = true }
                MotionEvent.ACTION_MOVE -> {
                    val tick = finger.move(e.rawY)
                    if (finger.dragging) {
                        tick?.let { app.kestrel.linux.input.Haptics.tick(handle, it) }
                        val h = (root.height - lp.height).coerceAtLeast(1)
                        lp.topMargin = (startTop + finger.offset(e.rawY)).toInt().coerceIn(0, h); handle.layoutParams = lp
                    }
                }
                MotionEvent.ACTION_CANCEL -> dragging = false
                MotionEvent.ACTION_UP -> {
                    dragging = false
                    val tick = finger.up()
                    if (finger.dragging) {
                        prefs.edit().putFloat("handle_y", lp.topMargin.toFloat() / (root.height - lp.height).coerceAtLeast(1)).apply()
                    } else {
                        tick?.let { app.kestrel.linux.input.Haptics.tick(handle, it) }
                        if (menu != null) hideMenu() else showMenu()
                    }
                }
            }
            true
        }
    }

    private var handleBar: android.view.View? = null
    private var handleView: android.view.View? = null
    private var menuScrim: android.view.View? = null

    /** The handle's visual: rounded on the screen side, in the `handle` token. */
    private fun handleShape(t: Theme.Tokens) = android.graphics.drawable.GradientDrawable().apply {
        val r = 3 * resources.displayMetrics.density
        cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        setColor(t.handle)
        setStroke((1 * resources.displayMetrics.density).toInt(), t.line2)
    }

    /** The theme changed: the handle and an open quick menu are drawn again. */
    private fun retheme(t: Theme.Tokens) {
        handleBar?.background = handleShape(t)
        gestures.retheme()
        overlay.retheme(t)
        if (failure != null) { failureSig = ""; showFailure(SessionService.state) }
        if (::panel.isInitialized) panel.hide()
        if (menu != null) { hideMenu(); showMenu() }
    }

    private class MenuItem(val label: String, val hint: String, val icon: String, val keepOpen: Boolean = false, val stacked: Boolean = false, val action: () -> Unit)

    private class CappedScroll(ctx: android.content.Context, private val cap: (Int) -> Int) : android.widget.ScrollView(ctx) {
        override fun onMeasure(w: Int, h: Int) {
            super.onMeasure(w, android.view.View.MeasureSpec.makeMeasureSpec(minOf(cap(android.view.View.MeasureSpec.getSize(h)), android.view.View.MeasureSpec.getSize(h)), android.view.View.MeasureSpec.AT_MOST))
        }
    }

    /** What the Windows item says (the setting of the active system, as Settings → Windows names it). */
    private fun windowsHint(phone: Boolean): String {
        if (Compositor.oneWindowDesktop(this)) return "One desktop"
        return when (app.kestrel.linux.session.Systems.of(this).get(app.kestrel.linux.session.Paths(this).system)?.windows) {
            "apps" -> "App windows"
            "one" -> "One desktop"
            else -> if (phone) "Automatic · own windows in DeX" else "Automatic"
        }
    }

    private fun stateText(): Pair<String, Boolean> = when (SessionService.state) {
        is app.kestrel.linux.session.Supervisor.State.Running -> "Running" to true
        is app.kestrel.linux.session.Supervisor.State.Starting -> "Starting" to false
        is app.kestrel.linux.session.Supervisor.State.Stopping -> "Stopping" to false
        is app.kestrel.linux.session.Supervisor.State.Failed -> "Failed" to false
        else -> "Stopped" to false
    }

    /**
     * The quick menu: a header with the system's name and
     * state (tap: Home), then Linux systems, Quick actions, Keyboard type, Linux apps, Windows, Settings, Performance overlay
     * and Stop Linux. A right panel from 600 dp, a bottom sheet with an app row on a phone.
     */
    private fun showMenu() {
        if (menu != null) return
        if (::panel.isInitialized) panel.hide() // the menu and the panel are never open together
        val t = Theme.tokens(this)
        val k = Kit(this, t)
        val d = resources.displayMetrics.density
        val phone = resources.configuration.screenWidthDp < 600
        val medium = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        fun dp(v: Int) = (v * d).toInt()
        fun label(s: String, size: Float, color: Int) = android.widget.TextView(this).apply {
            text = s; textSize = size; setTextColor(color); typeface = medium; includeFontPadding = false
        }
        fun icon(path: String, color: Int, size: Int) = android.widget.ImageView(this).apply {
            setImageDrawable(SvgIcon(path, color, dp(size))); importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        fun ripple(fill: android.graphics.drawable.Drawable, r: Int): android.graphics.drawable.Drawable =
            android.graphics.drawable.RippleDrawable(android.content.res.ColorStateList.valueOf((t.text and 0xFFFFFF) or 0x22000000), fill,
                android.graphics.drawable.GradientDrawable().apply { setColor(-1); cornerRadius = r * d })
        fun button(desc: String, close: Boolean = true, go: () -> Unit): (android.view.View) -> Unit = { v ->
            v.isClickable = true; v.isFocusable = true
            v.contentDescription = desc
            v.accessibilityDelegate = object : android.view.View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: android.view.View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info); info.className = android.widget.Button::class.java.name
                }
            }
            v.setOnClickListener { if (close) hideMenu(); go() }
        }

        val prefs = getSharedPreferences("desktop", MODE_PRIVATE)
        val items = mutableListOf<MenuItem>()
        // the first item opens Home (the systems list)
        items += MenuItem("Linux systems", if (phone) "All your systems" else "", "M5 4h14v4H5zM5 10h14v4H5zM5 16h14v4H5z") {
            startActivity(android.content.Intent(this, app.kestrel.linux.home.HomeActivity::class.java))
        }
        // one row for the panel that holds Keyboard, pointer, scale and touch
        // the longer line only where it fits on one line: at a large font the short one (Q.F3)
        items += MenuItem("Quick actions", if (phone || resources.configuration.fontScale > 1.15f) "Keyboard, pointer, scale" else "Keyboard, pointer, scale and touch",
            "M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z", stacked = true) {
            hideMenu(); panel.showCentred()
        }
        // which keyboard, PC or Android's; a tap swaps to the other and opens it (as the quick panel's Keyboard type)
        val pcKbd = quick.pcKeyboardOn()
        items += MenuItem("Keyboard type", if (pcKbd) "PC" else "Android", QuickPanel.KIND_ICON, action = quick.shared(QuickActions.KEYBOARD_KIND))
        items += MenuItem("Linux apps", if (phone) "All installed apps" else "", "M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h6v6h-6z") {
            startActivity(android.content.Intent(this, app.kestrel.linux.window.AppsActivity::class.java))
        }
        // its own task: in DeX it opens as its own window in front, not behind the desktop's
        items += MenuItem("Windows", windowsHint(phone), "M3 5h18v14H3zM3 9h18") {
            startActivity(android.content.Intent(this, app.kestrel.linux.ui.SettingsActivity::class.java).putExtra("section", "windows").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        items += MenuItem("Settings", if (phone) "Kestrel and Linux" else "", "M10.14 5.05 L10.66 2.49 L13.34 2.49 L13.86 5.05 L15.6 5.76 L17.78 4.33 L19.67 6.22 L18.24 8.4 L18.95 10.14 L21.51 10.66 L21.51 13.34 L18.95 13.86 L18.24 15.6 L19.67 17.78 L17.78 19.67 L15.6 18.24 L13.86 18.95 L13.34 21.51 L10.66 21.51 L10.14 18.95 L8.4 18.24 L6.22 19.67 L4.33 17.78 L5.76 15.6 L5.05 13.86 L2.49 13.34 L2.49 10.66 L5.05 10.14 L5.76 8.4 L4.33 6.22 L6.22 4.33 L8.4 5.76Z M12 15a3 3 0 1 0 0-6 3 3 0 0 0 0 6z") {
            startActivity(android.content.Intent(this, app.kestrel.linux.ui.SettingsActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val ext = PcShare.instance
        val extLabel = ext.startLabel
        if (extLabel != null && !ext.sharing) items += MenuItem(extLabel, ext.startDetail ?: "", "M3 4h18v11H3zM8 20h8M12 15v5M9.5 11.5l5-5M10.5 6.5h4v4") { ext.start(this) }
        if (!ext.sharing) for (other in otherDisplays()) items += MenuItem("Show on ${other.name}", "", "M3 5h18v12H3zM8 21h8M12 17v4") { showOn(other) }
        items += MenuItem("Performance overlay", if (prefs.getBoolean("overlay", false)) "On" else "Off", "M3 12h4l3-8 4 16 3-8h4") {
            prefs.edit().putBoolean("overlay", !prefs.getBoolean("overlay", false)).apply()
            startOverlay()
        }

        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            // (Stop Linux sits below the scrolling part, with the bottom padding)
            if (phone) setPadding(dp(16), dp(10), dp(16), 0) else setPadding(dp(12), dp(12), dp(12), 0)
        }
        if (phone) col.addView(android.view.View(this).apply { background = k.shape(t.knoboff, 3) },
            android.widget.LinearLayout.LayoutParams(dp(40), dp(5)).apply { gravity = android.view.Gravity.CENTER_HORIZONTAL; bottomMargin = dp(10) })

        // header: the system's name and state; tapping it opens Home
        // the system that runs (also while the chosen one differs), else the chosen one
        val name = app.kestrel.linux.session.Paths(this).let { p ->
            val id = SessionService.stateSystem ?: p.system
            app.kestrel.linux.session.Systems.of(this).get(id)?.name?.ifBlank { null } ?: p.label(id)
        }
        val (state, ok) = stateText()
        val header = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            if (phone) setPadding(dp(4), 0, 0, dp(6)) else setPadding(dp(8), dp(6), dp(8), dp(10))
            addView(label(name, if (phone) 18f else 16f, t.text).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END },
                android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            addView(android.view.View(this@DesktopActivity).apply {
                background = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(if (ok) t.ok else t.muted) }
            }, android.widget.LinearLayout.LayoutParams(dp(7), dp(7)).apply { leftMargin = dp(8); rightMargin = dp(6) })
            addView(label(state, 12f, if (ok) t.ok else t.muted).apply { typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL) })
        }
        button("$name, $state. Open Home") {
            startActivity(android.content.Intent(this, app.kestrel.linux.home.HomeActivity::class.java))
        }(header)
        val headRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(header, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            if (phone) addView(android.widget.FrameLayout(this@DesktopActivity).apply {
                background = ripple(k.shape(t.surface2, 22), 22)
                addView(icon("M6 6l12 12M18 6L6 18", t.text, 18), android.widget.FrameLayout.LayoutParams(dp(18), dp(18), android.view.Gravity.CENTER))
                button("Close the quick menu") {}(this)
            }, android.widget.LinearLayout.LayoutParams(dp(44), dp(44)).apply { leftMargin = dp(8) })
        }
        col.addView(headRow, android.widget.LinearLayout.LayoutParams(-1, -2))

        // phone: the first eight apps by recent use
        if (phone) {
            val apps = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.HORIZONTAL }
            val appRow = android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false; visibility = android.view.View.GONE; addView(apps)
            }
            col.addView(appRow, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4); bottomMargin = dp(8) })
            val paths = app.kestrel.linux.session.Paths(this)
            kotlin.concurrent.thread(name = "kestrel-menu-apps") {
                val g = app.kestrel.linux.window.GuestApps(paths)
                val all = try { g.list() } catch (_: Throwable) { emptyList() }
                val recent = g.recent()
                val first = (recent.mapNotNull { id -> all.firstOrNull { it.id == id } } + all.filter { it.id !in recent }).take(8)
                val icons = first.map { g.iconFor(it) }
                runOnUiThread {
                    if (menu == null || first.isEmpty() || appRow.parent == null) return@runOnUiThread
                    first.forEachIndexed { n, app ->
                        apps.addView(android.widget.LinearLayout(this).apply {
                            orientation = android.widget.LinearLayout.VERTICAL
                            gravity = android.view.Gravity.CENTER_HORIZONTAL
                            setPadding(dp(4), dp(4), dp(4), dp(4))
                            background = ripple(k.shape(0, 12), 12)
                            addView(android.widget.ImageView(this@DesktopActivity).apply {
                                if (icons[n] != null) setImageBitmap(icons[n]) else background = k.shape(t.surface2, 12)
                            }, android.widget.LinearLayout.LayoutParams(dp(48), dp(48)))
                            addView(label(app.name, 11f, t.text2).apply {
                                typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
                                maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = android.view.Gravity.CENTER
                            }, android.widget.LinearLayout.LayoutParams(dp(64), -2).apply { topMargin = dp(4) })
                            button("${app.name}") { kotlin.concurrent.thread(name = "kestrel-menu-launch") { g.launch(app.id) } }(this)
                        }, android.widget.LinearLayout.LayoutParams(dp(72), -2))
                    }
                    appRow.visibility = android.view.View.VISIBLE
                }
            }
        }

        fun itemView(it: MenuItem): android.view.View = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            if (phone) {
                minimumHeight = dp(64); setPadding(dp(12), dp(10), dp(12), dp(10))
                background = ripple(k.shape(t.surface2, 16), 16)
                addView(icon(it.icon, t.text, 22), android.widget.LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(10) })
                addView(android.widget.LinearLayout(this@DesktopActivity).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    addView(label(it.label, 14f, t.text))
                    if (it.hint.isNotEmpty()) addView(label(it.hint, 12f, t.muted).apply { typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL) },
                        android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(1) })
                }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
            } else {
                minimumHeight = dp(48); setPadding(dp(14), if (it.stacked) dp(8) else 0, dp(14), if (it.stacked) dp(8) else 0)
                background = ripple(k.shape(t.surface2, 14), 14)
                addView(icon(it.icon, t.text, 20), android.widget.LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(12) })
                if (it.stacked) {
                    // the subtitle under the title, wrapping under it at a large font (Q.F3)
                    addView(android.widget.LinearLayout(this@DesktopActivity).apply {
                        orientation = android.widget.LinearLayout.VERTICAL
                        addView(label(it.label, 14f, t.text))
                        if (it.hint.isNotEmpty()) addView(label(it.hint, 12f, t.muted).apply { typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL) },
                            android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(1) })
                    }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
                } else {
                addView(label(it.label, 14f, t.text).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }, android.widget.LinearLayout.LayoutParams(0, -2, 1f))
                // a long hint wraps instead of squeezing the label to a few letters ("Touch in <app>" rows)
                if (it.hint.isNotEmpty()) addView(label(it.hint, 12f, t.muted).apply { typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL); maxWidth = dp(150) })
                }
            }
            button(listOf(it.label, it.hint).filter { s -> s.isNotEmpty() }.joinToString(". "), !it.keepOpen, it.action)(this)
        }
        if (phone) {
            // two columns
            for (pair in items.chunked(2)) col.addView(android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                pair.forEachIndexed { n, it -> addView(itemView(it), android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply { if (n == 1) leftMargin = dp(8) }) }
                if (pair.size == 1) addView(android.view.View(this@DesktopActivity), android.widget.LinearLayout.LayoutParams(0, 0, 1f).apply { leftMargin = dp(8) })
            }, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(if (col.childCount == 0) 0 else 8) })
        } else for (it in items) col.addView(itemView(it), android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        // Stop Linux: an install of a desktop in Linux is asked about first, and cancelled or waited for
        val stop = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = if (phone) android.view.Gravity.CENTER else android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(if (phone) 52 else 48)
            setPadding(dp(14), 0, dp(14), 0)
            background = ripple(k.shape(0, if (phone) 16 else 14, t.dangerline), if (phone) 16 else 14)
            addView(icon("M12 3v9M6.3 6.3a8 8 0 1 0 11.4 0", t.danger, 20), android.widget.LinearLayout.LayoutParams(dp(20), dp(20)).apply { rightMargin = dp(if (phone) 10 else 12) })
            addView(label("Stop Linux", if (phone) 15f else 14f, t.danger))
        }
        button("Stop Linux") {
            app.kestrel.linux.ui.DesktopInstall.guardStop(this) {
                startService(android.content.Intent(this, SessionService::class.java).setAction(SessionService.ACTION_STOP))
                // Home opens first: this window is alone in its task (Home left it), so closing it alone shows Android's home screen
                startActivity(android.content.Intent(this, app.kestrel.linux.home.HomeActivity::class.java))
                finish()
            }
        }(stop)
        // pinned below the scroll area: always whole
        val stopBar = android.widget.FrameLayout(this).apply {
            if (phone) setPadding(dp(16), dp(12), dp(16), dp(28)) else setPadding(dp(12), dp(10), dp(12), dp(12))
            addView(stop, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        val stopBarHeight = dp(if (phone) 52 + 12 + 28 else 48 + 10 + 12)
        // the scroll area takes what the panel's room (the height its parent offers while measuring, so a window
        // resized meanwhile counts; the sheet at most 90%) leaves besides Stop Linux, at least 120 dp, and scrolls when the items do not fit
        val scroll = CappedScroll(this) { avail -> maxOf(dp(120), (if (phone) (avail * 0.9f).toInt() else avail) - stopBarHeight) }.apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            scrollBarStyle = android.view.View.SCROLLBARS_INSIDE_OVERLAY
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(16))
            addView(col)
        }
        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(scroll, android.widget.LinearLayout.LayoutParams(-1, -2))
            addView(stopBar, android.widget.LinearLayout.LayoutParams(-1, -2))
            val a = if (t.dark) 0xF5 else 0xF7
            val r = (if (phone) 26 else 22) * d
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor((t.surface and 0xFFFFFF) or (a shl 24))
                if (phone) cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f) else cornerRadius = r
                setStroke(dp(1), t.line)
            }
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            clipToOutline = true
            contentDescription = "Quick menu"
        }
        // the menu lives in the window's frame, beside the picture, not in it: the picture's lift and zoom (keyboard
        // open) do not move or scale it, and its bottom stays above what covers the bottom (placeMenu)
        val host = menuHost()
        if (phone) {
            // a scrim behind the sheet; a tap on it closes the menu
            val scrim = android.view.View(this).apply { setBackgroundColor(0x8C05080B.toInt()); setOnClickListener { hideMenu() } }
            host.addView(scrim, android.widget.FrameLayout.LayoutParams(-1, -1))
            menuScrim = scrim
            host.addView(panel, android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.BOTTOM))
        } else {
            host.addView(panel, android.widget.FrameLayout.LayoutParams(dp(284), -2, android.view.Gravity.END or android.view.Gravity.TOP).apply { rightMargin = dp(16); topMargin = dp(52); bottomMargin = dp(16) })
            // the handle moves to the panel's left edge while the menu is open
            handleView?.translationX = -dp(300).toFloat()
        }
        menu = panel
        menuBase = if (phone) 0 else dp(16)
        placeMenu()
        host.viewTreeObserver.addOnGlobalLayoutListener(menuPlacer)
        uiChanged()
    }

    /** The frame the quick menu is put in: the window's frame around the picture ([root]), else [root]. */
    private fun menuHost(): android.widget.FrameLayout = root.parent as? android.widget.FrameLayout ?: root

    /** The open menu's bottom margin without the keyboard (16 dp for the right panel, 0 for the phone sheet). */
    private var menuBase = 0
    private val menuPlacer = android.view.ViewTreeObserver.OnGlobalLayoutListener { placeMenu() }

    /**
     * The open menu (and the sheet's scrim) ends above what covers the window's bottom: Android's keyboard, the key
     * row or the solid PC keyboard (the picture's visible bottom); its scroll area then takes what is left.
     */
    private fun placeMenu() {
        val m = menu ?: return
        val host = m.parent as? android.view.View ?: return
        val loc = IntArray(2).also { host.getLocationOnScreen(it) }
        val visible = (view as? app.kestrel.linux.input.KestrelView)?.visibleBottomOnScreen() ?: (loc[1] + host.height).toFloat()
        val covered = (loc[1] + host.height - visible.toInt()).coerceIn(0, host.height)
        fun fit(v: android.view.View, bottom: Int) {
            val lp = v.layoutParams as android.widget.FrameLayout.LayoutParams
            if (lp.bottomMargin != bottom) { lp.bottomMargin = bottom; v.layoutParams = lp }
        }
        fit(m, menuBase + covered)
        menuScrim?.let { fit(it, covered) }
    }

    private fun hideMenu() {
        menu?.let { m ->
            (m.parent as? android.view.ViewGroup)?.let { it.viewTreeObserver.removeOnGlobalLayoutListener(menuPlacer); it.removeView(m) }
        }
        menu = null
        menuScrim?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }; menuScrim = null
        handleView?.translationX = 0f
        uiChanged()
    }

    /** A touch that starts at the right edge and moves inwards opens the quick menu instead of reaching Linux. */
    private fun edgeSwipe(e: MotionEvent): Boolean {
        // narrower on a trackpad: there the whole screen is the pad
        val edge = (if (trackpadOn()) 8 else 16) * resources.displayMetrics.density
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                edgeStart = if (e.x > view.width - edge) e.x else -1f
                edgeDown?.recycle(); edgeDown = if (edgeStart >= 0) MotionEvent.obtain(e) else null
                return edgeStart >= 0
            }
            MotionEvent.ACTION_MOVE -> if (edgeStart >= 0) {
                if (edgeStart - e.x > 48 * resources.displayMetrics.density) { edgeStart = -1f; edgeDown?.recycle(); edgeDown = null; showMenu() }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (edgeStart >= 0) { edgeStart = -1f; edgeDown?.recycle(); edgeDown = null; return true }
        }
        return false
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) { app.kestrel.linux.input.SystemKeys.apply(this); app.kestrel.linux.input.KeyCaptureService.focus(input) }
        else app.kestrel.linux.input.KeyCaptureService.unfocus(input)
        if (!hasFocus) {
            if (::bubble.isInitialized) bubble.hide()
            if (::panel.isInitialized) panel.hide()
            input.focusLost()
            trackpad.cancel()
            app.kestrel.linux.input.PointerKeep.ctrlAlt.reset()
            fingers.focusLost()
            app.kestrel.linux.input.StickyMods.releaseAll()
            return
        }
        app.kestrel.linux.input.PcKeyboard.of(view)?.windowFocused()
        Compositor.syncClipboardFrom(this)
        // the compositor learns which Kestrel window has the keyboard: in per-app mode, keys
        // typed here are not for the app window focused before
        Compositor.appWindowFocus(0)
        app.kestrel.linux.input.ImeBridge.windowFocused(0, view)
        // a trackpad finger outside the app windows touched this window: the windows must not end up behind it
        if (trackpadOn() && Compositor.perAppWanted(this)) root.post { app.kestrel.linux.window.AppWindows.raiseOpen(this) }
        // per-app windows took the pointer while they had focus
        view.pointerIcon = Compositor.cursor.icon(this)
        Compositor.cursorListener = cursorListener
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        Compositor.setSurface(holder.surface)
        applyDisplay()
    }

    /**
     * The output follows the display this window is on: its refresh rate, and its density
     * as the default scale. Called again when the window moves to another display (a monitor in
     * DeX, or "Show on external display").
     */
    private fun applyDisplay() {
        Compositor.setScale(desktopScale())
        trackpad.scale = desktopScale().let { Math.round(it * 4) / 4f }
        // the panel's highest rate at this resolution, not the current one: Android idles the
        // panel down (30 Hz here) and the output's rate is also the frame rate Kestrel asks
        // SurfaceFlinger for, so reporting the idle rate kept the panel there (apps then paced
        // themselves to it: mpv dropped two frames in three of 60 fps video)
        display?.let { d ->
            val m = d.mode
            val best = d.supportedModes.filter { it.physicalWidth == m.physicalWidth && it.physicalHeight == m.physicalHeight }
                .maxOfOrNull { it.refreshRate } ?: m.refreshRate
            Compositor.setRefresh(best)
        }
    }

    /** Displays other than this window's, for "Show on …". */
    private fun otherDisplays(): List<android.view.Display> {
        val dm = getSystemService(android.hardware.display.DisplayManager::class.java)
        val mine = display?.displayId
        return dm.displays.filter { it.displayId != mine && it.state != android.view.Display.STATE_OFF && it.name != Compositor.OVERRIDE_DISPLAY }
    }

    /** Moves the Linux desktop to display [d]: this window closes and opens there (Linux keeps running). */
    private fun showOn(d: android.view.Display) {
        val opts = android.app.ActivityOptions.makeBasic().setLaunchDisplayId(d.displayId)
        val i = android.content.Intent(this, DesktopActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        finish()
        startActivity(i, opts.toBundle())
    }

    /**
     * The desktop's scale: the user's setting, else Android's own density factor (280 dpi → 175%),
     * so Linux text matches Android's size. Rounded to 25% steps by the compositor.
     */
    private fun desktopScale(): Float = Compositor.desktopScale(this)
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Compositor.setSurface(holder.surface)
    override fun surfaceDestroyed(holder: SurfaceHolder) = Compositor.desktopSurfaceGone(holder.surface)

    private val input = InputForwarder(0)
    private var padGesture = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        back.onKey(event)?.let { return it }
        // a key press closes the bubble (the key still goes on)
        if (::bubble.isInitialized) bubble.hide()
        return input.key(event) ?: super.dispatchKeyEvent(event)
    }

    private fun onPointerEvent(e: MotionEvent): Boolean {
        // a touch outside the bubble closes it and goes on to Linux (the bubble's own buttons are other views)
        if (e.actionMasked == MotionEvent.ACTION_DOWN && ::bubble.isInitialized) bubble.hide()
        if (e.isFromSource(InputDevice.SOURCE_TOUCHSCREEN)) {
            if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && edgeStart >= 0) {
                // a second finger ends the quick-menu swipe; the first finger's down goes the normal way, so three fingers can start in the strip
                // a second finger later than that is no start of a gesture: the touch is dropped to its end
                edgeStart = -1f
                edgeDown?.let { d -> if (!fingers.replay(Trackpad.MotionPointers(d), e.eventTime)) edgeDropped = true }
                edgeDown?.recycle(); edgeDown = null
            }
            if (edgeDropped) {
                if (e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) edgeDropped = false
                return true
            }
            if (e.actionMasked != MotionEvent.ACTION_POINTER_DOWN && edgeSwipe(e)) return true
        }
        if (menu != null && e.actionMasked == MotionEvent.ACTION_DOWN) { hideMenu(); return true }
        val finger = FingerFilter.isFinger(e)
        if (FingerFilter.isPen(e)) fingers.pen(e)
        // palm rejection and the three-finger gestures apply to the Linux picture only
        if (finger && PalmScope.gated(PalmScope.Target.LINUX) && fingers.filter(e)) return true
        if (finger) return deliverFinger(e)
        if (e.isFromSource(InputDevice.SOURCE_MOUSE)) {
            // the real mouse has the pointer now (Android draws it)
            pointer.active = keptHeld
            trackpad.mouseAt(e.x, e.y)
        } else if (e.getToolType(0).let { it == MotionEvent.TOOL_TYPE_STYLUS || it == MotionEvent.TOOL_TYPE_ERASER }) {
            // the pen moves Linux's pointer too
            trackpad.mouseAt(e.x, e.y)
        }
        return input.pointer(e)
    }

    /** A finger event past the filters: the trackpad's, or raw touch for the compositor. */
    private fun deliverFinger(e: MotionEvent): Boolean {
        // the whole gesture goes one way, decided when it starts
        if (e.actionMasked == MotionEvent.ACTION_DOWN) padGesture = trackpadOn() && InputForwarder.drag == null
        if (padGesture) {
            pointer.active = true
            return trackpad.touch(e)
        }
        return input.pointer(e)
    }

    /** Palm gate and three-finger recogniser of the Linux picture. */
    private val fingers by lazy {
        FingerFilter(
            resources.displayMetrics.density,
            { getSharedPreferences("desktop", MODE_PRIVATE).getBoolean("pen_palm", true) },
            { desktopScale().let { Math.round(it * 4) / 4f } },
            { penNear ->
                app.kestrel.linux.input.ThreeFinger.Ctx(
                    enabled = getSharedPreferences("desktop", MODE_PRIVATE).getBoolean("kbd_gestures", true),
                    penNear = penNear, plainApp = plainApp(), trackpad = trackpadOn(),
                )
            },
            { p -> FingerFilter.withEvent(p) { e -> deliverFinger(e) } },
            { time ->
                // direct touch: one touch cancel; trackpad: a cancel copy, which releases every button
                if (padGesture) {
                    val c = MotionEvent.obtain(time, time, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    trackpad.touch(c); c.recycle()
                } else input.endTouchForTakeover(time, 8 * resources.displayMetrics.density)
            },
            { f, at ->
                val ime = app.kestrel.linux.input.ImeBridge
                when (f) {
                    app.kestrel.linux.input.ThreeFinger.Fired.SHOW -> if (ime.pcChosen() || !ime.fullKeyboardShowing()) ime.showByHand(view, 0)
                    app.kestrel.linux.input.ThreeFinger.Fired.HIDE -> ime.hideKeyboard()
                    app.kestrel.linux.input.ThreeFinger.Fired.MENU -> for (e in app.kestrel.linux.input.ThreeFinger.effects(f, at)) when (e) {
                        is app.kestrel.linux.input.ThreeFinger.Effect.Tick -> app.kestrel.linux.input.Haptics.tick(view, e.kind)
                        is app.kestrel.linux.input.ThreeFinger.Effect.OpenPanel -> openPanel(e.x, e.y)
                        else -> {}
                    }
                }
            },
        )
    }

    /** The app that last had focus is on Plain touch (its three fingers reach it as touch). */
    private fun plainApp(): Boolean {
        val id = Compositor.focusApp?.appId?.takeIf { it.isNotEmpty() } ?: return false
        val sys = SessionService.stateSystem ?: app.kestrel.linux.session.Paths(this).system
        return app.kestrel.linux.input.TouchChoices.get(this, sys, id) == app.kestrel.linux.input.TouchChoices.Choice.PLAIN
    }

}

/**
 * A line icon from an SVG path (24 x 24 view box, 1.8 stroke, round caps):
 * M, L, H, V, A and Z, absolute or relative. Only unrotated arcs, which is all the icons use.
 */
internal class SvgIcon(d: String, color: Int, private val px: Int, private val stroke: Float = 1.8f) : android.graphics.drawable.Drawable() {
    private val path = android.graphics.Path()
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; strokeCap = android.graphics.Paint.Cap.ROUND; strokeJoin = android.graphics.Paint.Join.ROUND; this.color = color
    }

    init {
        val tok = Regex("[MmLlHhVvAaZz]|-?(?:\\d+\\.?\\d*|\\.\\d+)").findAll(d).map { it.value }.toList()
        var i = 0; var cmd = ' '
        var x = 0f; var y = 0f; var sx = 0f; var sy = 0f
        fun n() = tok[i++].toFloat()
        while (i < tok.size) {
            if (tok[i][0].isLetter()) cmd = tok[i++][0] else if (cmd == 'Z' || cmd == 'z') break
            when (cmd) {
                'M' -> { x = n(); y = n(); path.moveTo(x, y); sx = x; sy = y; cmd = 'L' }
                'm' -> { x += n(); y += n(); path.moveTo(x, y); sx = x; sy = y; cmd = 'l' }
                'L' -> { x = n(); y = n(); path.lineTo(x, y) }
                'l' -> { x += n(); y += n(); path.lineTo(x, y) }
                'H' -> { x = n(); path.lineTo(x, y) }
                'h' -> { x += n(); path.lineTo(x, y) }
                'V' -> { y = n(); path.lineTo(x, y) }
                'v' -> { y += n(); path.lineTo(x, y) }
                'A', 'a' -> {
                    val rx = n(); val ry = n(); n(); val large = n() != 0f; val sweep = n() != 0f
                    var ex = n(); var ey = n()
                    if (cmd == 'a') { ex += x; ey += y }
                    arc(x, y, rx, ry, large, sweep, ex, ey); x = ex; y = ey
                }
                'Z', 'z' -> { path.close(); x = sx; y = sy }
            }
        }
    }

    /** SVG's endpoint arc (F.6.5) as an oval arc. */
    private fun arc(x1: Float, y1: Float, rx0: Float, ry0: Float, large: Boolean, sweep: Boolean, x2: Float, y2: Float) {
        if (x1 == x2 && y1 == y2) return
        var rx = Math.abs(rx0).toDouble(); var ry = Math.abs(ry0).toDouble()
        if (rx == 0.0 || ry == 0.0) { path.lineTo(x2, y2); return }
        val dx = (x1 - x2) / 2.0; val dy = (y1 - y2) / 2.0
        val lam = dx * dx / (rx * rx) + dy * dy / (ry * ry)
        if (lam > 1) { val s = Math.sqrt(lam); rx *= s; ry *= s }
        val num = rx * rx * ry * ry - rx * rx * dy * dy - ry * ry * dx * dx
        val den = rx * rx * dy * dy + ry * ry * dx * dx
        var co = Math.sqrt(Math.max(0.0, num / den)); if (large == sweep) co = -co
        val cxp = co * rx * dy / ry; val cyp = -co * ry * dx / rx
        val cx = cxp + (x1 + x2) / 2.0; val cy = cyp + (y1 + y2) / 2.0
        val t1 = Math.atan2((dy - cyp) / ry, (dx - cxp) / rx)
        val t2 = Math.atan2((-dy - cyp) / ry, (-dx - cxp) / rx)
        var dt = t2 - t1
        if (sweep && dt < 0) dt += 2 * Math.PI else if (!sweep && dt > 0) dt -= 2 * Math.PI
        path.arcTo(android.graphics.RectF((cx - rx).toFloat(), (cy - ry).toFloat(), (cx + rx).toFloat(), (cy + ry).toFloat()), Math.toDegrees(t1).toFloat(), Math.toDegrees(dt).toFloat())
    }

    override fun getIntrinsicWidth() = px
    override fun getIntrinsicHeight() = px
    override fun draw(c: android.graphics.Canvas) {
        val u = bounds.width() / 24f
        c.save(); c.scale(u, u); paint.strokeWidth = stroke; c.drawPath(path, paint); c.restore()
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
