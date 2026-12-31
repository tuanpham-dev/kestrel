package app.kestrel.linux.window

import android.app.Activity
import android.app.ActivityManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.PointerIcon
import android.view.SurfaceHolder
import android.view.SurfaceView
import app.kestrel.linux.Compositor
import app.kestrel.linux.desktop.InputForwarder
import app.kestrel.linux.input.FingerFilter
import app.kestrel.linux.input.PalmScope
import java.lang.ref.WeakReference

/**
 * One Linux toplevel as an Android window: its own task (taskbar entry, title),
 * resized by Android, closed by its close button. The compositor draws the toplevel into this
 * window's surface and gets this window's input.
 */
class WindowActivity : Activity(), SurfaceHolder.Callback {
    private var id = 0
    private lateinit var view: SurfaceView
    val surfaceView: SurfaceView get() = view
    private lateinit var input: InputForwarder
    /** Trackpad mode in a per-app window too, not only on the desktop: this window's own pad and pointer. */
    private lateinit var trackpad: app.kestrel.linux.desktop.Trackpad
    private lateinit var pointer: app.kestrel.linux.desktop.CursorOverlay
    private lateinit var gestures: app.kestrel.linux.desktop.GestureOverlay
    private val gestureListener: (Int, Int, Int, Int, Int) -> Unit = { k, x, y, a, b -> if (::gestures.isInitialized) gestures.onGesture(k, x, y, a, b) }
    private var padGesture = false
    private lateinit var bubble: app.kestrel.linux.desktop.SelectionBubble
    private lateinit var panel: app.kestrel.linux.desktop.QuickPanel

    /** What the quick panel's buttons do; More brings the desktop window to the front with its quick menu open. */
    private val quick: app.kestrel.linux.desktop.QuickActions by lazy {
        app.kestrel.linux.desktop.QuickActions(object : app.kestrel.linux.desktop.QuickActions.Host {
            override val ctx get() = this@WindowActivity
            override val root get() = id
            override fun view() = view
            override fun touchModeChanged() {
                val t = android.os.SystemClock.uptimeMillis()
                trackpad.releaseAll(t); input.cancelTouch(t); padGesture = false
                trackpad.speed = getSharedPreferences("desktop", MODE_PRIVATE).getFloat("pointer_speed", 1f)
                trackpad.scale = Compositor.desktopScale(this@WindowActivity).let { Math.round(it * 4) / 4f }
                if (trackpadOn()) pointer.active = true else pointer.active = false
            }
            override fun openFullMenu() {
                startActivity(android.content.Intent(this@WindowActivity, app.kestrel.linux.desktop.DesktopActivity::class.java)
                    .putExtra(app.kestrel.linux.desktop.DesktopActivity.EXTRA_OPEN_MENU, true)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            }
        })
    }
    /** Direct touch only: in trackpad mode a selection shows no bubble. */
    private val selectionListener: (Int, Int, String) -> Unit = { x, y, t -> if (::bubble.isInitialized && !trackpadOn()) bubble.show(x, y, t) }
    private fun trackpadOn() = getSharedPreferences("desktop", MODE_PRIVATE).getString("touch", "direct") == "trackpad"
    /** The compositor closed it (the client went away), so finishing is not a close request. */
    private var closedByLinux = false
    /** The app's icon from its .desktop file, for the taskbar and recents (null: Kestrel's). */
    private var icon: android.graphics.Bitmap? = null
    /** The icon is the desktop entry's, which the window's own never replaces. */
    @Volatile private var entryIcon = false
    private val cursorListener: (Compositor.Cursor) -> Unit = { c -> view.post { view.pointerIcon = c.icon(this); if (::pointer.isInitialized) pointer.invalidate() } }
    private val captureListener: () -> Unit = { if (::pointer.isInitialized) pointer.postInvalidate() }

    /** Whether this is the window the compositor's toplevel [id] currently has (not a stale one). */
    private val current get() = id != 0 && AppWindows.get(id) === this

    /** The Linux app id, and whether this is an app's main window (no parent): only those are remembered. */
    private var appId = ""
    private var mainWindow = false
    /** The key this main window's place is kept under (see [WindowPlaces.placeKey]). */
    private var placeKey = ""
    /** Places are recorded only where this window can float (DeX, a pop-up window seen, or opened from a stored place). */
    private var canFloat = false
    /** The last floating bounds of this window (kept while it is maximized, so it goes back to them). */
    private var lastFloat: android.graphics.Rect? = null
    private val placeSave = Runnable { recordPlace() }
    /** Where this window was before the program maximized it (null: the program did not). */
    private var beforeMax: android.graphics.Rect? = null
    /** Maximize asked for before the window was shown: done once it is. */
    var maxOnResume: Boolean? = null
    private var handle: app.kestrel.linux.desktop.MenuHandle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val wanted = intent.getIntExtra(EXTRA_ID, 0)
        // a window restored by Android after Kestrel's process died (its id now means another
        // toplevel, or none), one from an earlier compositor run, or one Linux already closed
        if (wanted == 0 || savedInstanceState != null || intent.getLongExtra(EXTRA_SESSION, 0) != Compositor.session || AppWindows.wasClosed(wanted)) {
            closedByLinux = true
            finishAndRemoveTask()
            return
        }
        id = wanted
        input = InputForwarder(id)
        AppWindows.register(id, this)
        title(intent.getStringExtra(EXTRA_TITLE) ?: "Linux")
        appId = intent.getStringExtra(EXTRA_APP_ID) ?: ""
        mainWindow = intent.getBooleanExtra(EXTRA_MAIN, false)
        placeKey = WindowPlaces.placeKey(appId, intent.getBooleanExtra(EXTRA_FIXED, false))
        canFloat = intent.getBooleanExtra(EXTRA_FROM_PLACE, false) || Compositor.isDex(this) || isInMultiWindowMode
        if (mainWindow && appId.isNotEmpty()) WindowPlaces.get(this, placeSystem(), placeKey)?.let { lastFloat = android.graphics.Rect(it.x, it.y, it.x + it.w, it.y + it.h) }
        kotlin.concurrent.thread(name = "kestrel-window-icon") {
            val entry = if (appId.isEmpty()) null else try {
                val apps = GuestApps(app.kestrel.linux.session.Paths(this))
                apps.forAppId(appId)?.let { apps.icon(it.icon) } ?: apps.icon(appId)
            } catch (e: Throwable) { null } // a broken icon must not take the app down
            entryIcon = entry != null
            // no desktop entry icon (none names one the theme has, or a Windows program started from the file
            // manager): the icon the window gave itself; one it sets or changes later comes as an event (refreshOwnIcon)
            val bmp = entry ?: try { Compositor.windowIcon(id) } catch (e: Throwable) { null }
            if (bmp != null) runOnUiThread { if (!isDestroyed) { icon = bmp; title(title.toString()) } }
        }
        // full screen reaches into the camera cutout, as the desktop window does (bars: applyBars)
        window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS }
        view = app.kestrel.linux.input.KestrelView(this, id)
        view.holder.addCallback(this)
        view.isFocusable = true
        view.isFocusableInTouchMode = true
        trackpad = app.kestrel.linux.desktop.Trackpad(id, { k, a, b, x, y, t -> Compositor.inputFrom(id, k, a, b, x, y, t) }, resources.displayMetrics.density)
        pointer = app.kestrel.linux.desktop.CursorOverlay(this, trackpad)
        trackpad.onMoved = { pointer.invalidate() }
        view.setOnTouchListener { _, e -> onPointerEvent(e) }
        view.setOnGenericMotionListener { _, e -> onPointerEvent(e) }
        view.setOnDragListener { _, e -> input.dragEvent(e) }
        view.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> trackpad.width = v.width; trackpad.height = v.height }
        val frame = android.widget.FrameLayout(this)
        frame.addView(view)
        frame.addView(pointer, android.widget.FrameLayout.LayoutParams(-1, -1))
        gestures = app.kestrel.linux.desktop.GestureOverlay(this)
        frame.addView(gestures, android.widget.FrameLayout.LayoutParams(-1, -1))
        Compositor.gestureListeners[id] = gestureListener
        bubble = app.kestrel.linux.desktop.SelectionBubble(this, frame, view as app.kestrel.linux.input.KestrelView, id) { uiChanged() }
        panel = app.kestrel.linux.desktop.QuickPanel(this, frame, view as app.kestrel.linux.input.KestrelView, quick) { uiChanged() }
        // both mouse buttons held: the quick panel, at the pointer
        input.onChordPanel = { x, y -> bubble.hide(); panel.show(x, y) }
        Compositor.selectionListeners[id] = selectionListener
        keyRow = app.kestrel.linux.input.KeyRow.attach(this, frame, id)
        app.kestrel.linux.input.PcKeyboard.of(view)?.onChange = { uiChanged() }
        // the layout name card types hardware keys itself; none that would reach Linux do while it is up
        input.keyHook = { e -> app.kestrel.linux.input.PcKeyboard.of(view).let { if (it == null) false else it.nameKey(e) } }
        // the quick-menu handle: in the window's frame, above the picture and the panel's catcher
        (frame.parent as? app.kestrel.linux.input.KeyboardFrame)?.let { outer ->
            val h = app.kestrel.linux.desktop.MenuHandle(this, outer, view as app.kestrel.linux.input.KestrelView) {
                if (panel.open) panel.hide() else { bubble.hide(); panel.showCentred() }
            }
            handle = h
            // a finger on the handle is never the PC keyboard's
            val before = outer.childTakes
            outer.childTakes = { x, y -> h.hits(x, y) || before(x, y) }
        }
        // the window resized: its place is remembered once it has settled
        window.decorView.addOnLayoutChangeListener { v, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) { v.removeCallbacks(placeSave); v.postDelayed(placeSave, 300) }
        }
        view.requestFocus()
        uiChanged()
    }

    private fun placeSystem() = app.kestrel.linux.session.SessionService.stateSystem ?: app.kestrel.linux.session.Paths(this).system

    /**
     * Remembers where this main window is: maximized (not floating, or covering the whole screen) or
     * its bounds on the screen. Only the live main window of an app with an id, and only where windows can float.
     */
    private fun recordPlace() {
        // maximized by the program: not a place the user chose
        if (!current || !mainWindow || appId.isEmpty() || isDestroyed || beforeMax != null) return
        if (isInMultiWindowMode) canFloat = true
        if (!canFloat) return
        val cur = windowManager.currentWindowMetrics.bounds
        val max = windowManager.maximumWindowMetrics.bounds
        if (cur.isEmpty) return
        // a pop-up as large as the work area is maximized too: One UI shows one (0,64 2960x1848 on the tablet, pushed
        // below the status bar) while it maximizes, and that must not become the floating size
        val bars = windowManager.maximumWindowMetrics.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
        val maximized = !isInMultiWindowMode || cur.contains(max) ||
            (cur.width() >= max.width() - bars.left - bars.right && cur.height() >= max.height() - bars.top - bars.bottom)
        // One UI moves a pop-up window up while Android's keyboard is open: that is not where it was left
        if (!maximized && !imeUp()) lastFloat = android.graphics.Rect(cur)
        val b = lastFloat ?: cur
        val place = WindowPlaces.Place(maximized, b.left, b.top, b.width(), b.height())
        if (WindowPlaces.put(this, placeSystem(), placeKey, place)) android.util.Log.i("kestrel-windows", "place '$placeKey' max ${place.max} ${place.x},${place.y} ${place.w}x${place.h}")
    }

    /** Android's keyboard is up over this window: by its insets, or (a pop-up window gets none) by the visible frame. */
    private fun imeUp(): Boolean {
        val root = window.decorView
        if (root.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == true) return true
        val visible = android.graphics.Rect().also { root.getWindowVisibleDisplayFrame(it) }
        val loc = IntArray(2).also { root.getLocationOnScreen(it) }
        return root.hasWindowFocus() && loc[1] + root.height - visible.bottom >= 120 * resources.displayMetrics.density
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: android.content.res.Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        if (isInMultiWindowMode) canFloat = true
        applyBars()
    }

    /**
     * Full screen (maximized, or not floating at all): the Linux picture takes the whole screen and Android's status
     * and navigation bars are hidden, shown for a moment by a swipe from the edge, as in the desktop window. A
     * floating window keeps them.
     */
    private fun applyBars() {
        // and the menu handle stands off the app's scrollbar strip at the screen's edge
        handle?.fullScreen(!isInMultiWindowMode)
        // full screen: the picture also covers the hidden bars' and the cutout's area (no black band), as on the desktop
        window.setDecorFitsSystemWindows(isInMultiWindowMode)
        val c = window.insetsController ?: return
        if (isInMultiWindowMode) c.show(android.view.WindowInsets.Type.systemBars())
        else {
            c.hide(android.view.WindowInsets.Type.systemBars())
            c.systemBarsBehavior = android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    /** The panel, the bubble, the keyboard or which window is live changed: Back's state, and an overlaying PC keyboard steps aside while the panel is open or this window is a stale one. */
    private fun uiChanged() {
        back.update()
        app.kestrel.linux.input.PcKeyboard.of(view)?.suspend((::panel.isInitialized && panel.open) || !current)
    }

    /** The hardware touchpad follows Android's settings while this window is in front. */
    override fun onPause() {
        if (::view.isInitialized) recordPlace()
        app.kestrel.linux.input.TouchpadSettings.stop(this)
        super.onPause()
    }

    /**
     * The program in this window asked to be maximized ([on]) or restored (its maximize button): the window takes the
     * screen's usable area, not full screen, or goes back to where it was. A floating window is moved by bringing its
     * task to the front with launch bounds (the only way an app resizes its own window). The compositor tells the
     * program the new size once Android reports it.
     */
    fun programMaximize(on: Boolean) {
        if (!isInMultiWindowMode) return
        val target = if (on) {
            if (beforeMax == null) beforeMax = android.graphics.Rect(windowManager.currentWindowMetrics.bounds)
            AppWindows.usableRect(this)
        } else beforeMax.also { beforeMax = null } ?: return
        val opts = android.app.ActivityOptions.makeBasic().setLaunchBounds(target).toBundle()
        try { getSystemService(android.app.ActivityManager::class.java).moveTaskToFront(taskId, 0, opts) }
        catch (e: Exception) { android.util.Log.w("kestrel-windows", "window $id maximize $on: $e") }
        android.util.Log.i("kestrel-windows", "window $id maximize $on: asked ${target.toShortString()}")
    }

    /** The first resume logs how the window opened (a remembered maximized place must open full screen). */
    private var openLogged = false

    override fun onResume() {
        super.onResume()
        if (!openLogged) {
            openLogged = true
            val b = windowManager.currentWindowMetrics.bounds
            android.util.Log.i("kestrel-windows", "window $id opened: multi-window $isInMultiWindowMode bounds ${b.toShortString()}")
            // One UI moved it lower than asked: later windows are placed no higher
            if (isInMultiWindowMode && intent.hasExtra(EXTRA_ASKED_TOP)) AppWindows.learnTop(this, intent.getIntExtra(EXTRA_ASKED_TOP, 0), b.top, b.width() > b.height())
            maxOnResume?.let { on -> maxOnResume = null; window.decorView.post { programMaximize(on) } }
        }
        uiChanged()
        applyBars()
        app.kestrel.linux.input.TouchpadSettings.start(this)
        AppWindows.retryPending(this)
        // the settings may have changed while this window was in the back
        trackpad.speed = getSharedPreferences("desktop", MODE_PRIVATE).getFloat("pointer_speed", 1f)
        trackpad.scale = Compositor.desktopScale(this).let { Math.round(it * 4) / 4f }
        pointer.reload()
        if (!trackpadOn()) pointer.active = false
    }

    /** As the desktop window: in trackpad mode a finger gesture moves this window's pointer. */
    private fun onPointerEvent(e: android.view.MotionEvent): Boolean {
        // a touch outside the bubble closes it and goes on to Linux
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN && ::bubble.isInitialized) bubble.hide()
        val finger = FingerFilter.isFinger(e)
        if (FingerFilter.isPen(e)) fingers.pen(e)
        // palm rejection and the three-finger gestures apply to the Linux picture only
        if (finger && PalmScope.gated(PalmScope.Target.LINUX) && fingers.filter(e)) return true
        if (finger) return deliverFinger(e)
        if (e.isFromSource(android.view.InputDevice.SOURCE_MOUSE)) {
            pointer.active = false // the real mouse has the pointer (Android draws it)
            trackpad.mouseAt(e.x, e.y)
        } else if (e.getToolType(0).let { it == android.view.MotionEvent.TOOL_TYPE_STYLUS || it == android.view.MotionEvent.TOOL_TYPE_ERASER }) {
            trackpad.mouseAt(e.x, e.y)
        }
        return input.pointer(e)
    }

    /** A finger event past the filters: the trackpad's, or raw touch for the compositor. */
    private fun deliverFinger(e: android.view.MotionEvent): Boolean {
        // the whole gesture goes one way, decided when it starts
        if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) padGesture = trackpadOn() && InputForwarder.drag == null
        if (padGesture) {
            pointer.active = true
            return trackpad.touch(e)
        }
        return input.pointer(e)
    }

    /** Palm gate and three-finger recogniser of this window's Linux picture. */
    private val fingers by lazy {
        FingerFilter(
            resources.displayMetrics.density,
            { getSharedPreferences("desktop", MODE_PRIVATE).getBoolean("pen_palm", true) },
            { Compositor.desktopScale(this).let { Math.round(it * 4) / 4f } },
            { penNear ->
                app.kestrel.linux.input.ThreeFinger.Ctx(
                    enabled = getSharedPreferences("desktop", MODE_PRIVATE).getBoolean("kbd_gestures", true),
                    penNear = penNear, plainApp = plainApp(), trackpad = trackpadOn(),
                )
            },
            { p -> FingerFilter.withEvent(p) { e -> deliverFinger(e) } },
            { time ->
                if (padGesture) {
                    val c = android.view.MotionEvent.obtain(time, time, android.view.MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
                    trackpad.touch(c); c.recycle()
                } else input.endTouchForTakeover(time, 8 * resources.displayMetrics.density)
            },
            { f, at ->
                val ime = app.kestrel.linux.input.ImeBridge
                when (f) {
                    app.kestrel.linux.input.ThreeFinger.Fired.SHOW -> if (ime.pcChosen() || !ime.fullKeyboardShowing()) ime.showByHand(view, id)
                    app.kestrel.linux.input.ThreeFinger.Fired.HIDE -> ime.hideKeyboard()
                    app.kestrel.linux.input.ThreeFinger.Fired.MENU -> for (e in app.kestrel.linux.input.ThreeFinger.effects(f, at)) when (e) {
                        is app.kestrel.linux.input.ThreeFinger.Effect.Tick -> app.kestrel.linux.input.Haptics.tick(view, e.kind)
                        is app.kestrel.linux.input.ThreeFinger.Effect.OpenPanel -> {
                            if (::bubble.isInitialized) bubble.hide()
                            panel.show(e.x, e.y)
                        }
                        else -> {}
                    }
                }
            },
        )
    }

    private fun plainApp(): Boolean {
        val appId = Compositor.focusApp?.appId?.takeIf { it.isNotEmpty() } ?: return false
        val sys = app.kestrel.linux.session.SessionService.stateSystem ?: app.kestrel.linux.session.Paths(this).system
        return app.kestrel.linux.input.TouchChoices.get(this, sys, appId) == app.kestrel.linux.input.TouchChoices.Choice.PLAIN
    }

    private var keyRow: app.kestrel.linux.input.KeyRow? = null

    /** Android's Back (also DeX's button) goes to the Linux app of this window. */
    private val back = app.kestrel.linux.input.BackRouter.Hook(
        this,
        { app.kestrel.linux.input.BackRouter.State(linuxShowing = current, menuOpen = false, bubbleOpen = ::bubble.isInitialized && bubble.showing, panelOpen = ::panel.isInitialized && panel.open, keyboardOpen = app.kestrel.linux.input.PcKeyboard.of(view)?.backTakes() == true) },
    ) { d ->
        when (d) {
            app.kestrel.linux.input.BackRouter.Decision.TO_LINUX -> input.back()
            app.kestrel.linux.input.BackRouter.Decision.CLOSE_BUBBLE -> bubble.hide()
            app.kestrel.linux.input.BackRouter.Decision.CLOSE_PANEL -> panel.hide()
            app.kestrel.linux.input.BackRouter.Decision.CLOSE_KEYBOARD -> app.kestrel.linux.input.PcKeyboard.of(view)?.trigger(app.kestrel.linux.input.PcKeyboardPolicy.T.BACK)
            else -> {}
        }
    }

    /** Dark mode can change while only per-app windows are open; a keyboard folded away or back moves the key row. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        Compositor.applyTheme(this)
        keyRow?.update?.invoke()
        handle?.retheme(app.kestrel.linux.ui.Theme.tokens(this))
        if (::view.isInitialized) { window.decorView.removeCallbacks(placeSave); window.decorView.postDelayed(placeSave, 300) }
    }

    /** The window set or changed its own icon: fetched again and put on the task (not when the desktop entry's icon is shown). */
    fun refreshOwnIcon() {
        if (entryIcon) return
        // one fetch at a time: changes that come while one runs are fetched once after it
        synchronized(iconFetch) {
            if (iconFetch[0]) { iconFetch[1] = true; return }
            iconFetch[0] = true
        }
        kotlin.concurrent.thread(name = "kestrel-window-icon") {
            while (true) {
                val bmp = try { Compositor.windowIcon(id) } catch (e: Throwable) { null }
                runOnUiThread { if (!isDestroyed && !entryIcon) { icon = bmp; title(title.toString()) } }
                synchronized(iconFetch) {
                    if (!iconFetch[1] || isDestroyed) { iconFetch[0] = false; iconFetch[1] = false; return@thread }
                    iconFetch[1] = false
                }
            }
        }
    }
    /** An own-icon fetch is running, and another change came meanwhile. */
    private val iconFetch = BooleanArray(2)

    /** A fixed-size window taken for its program's main window turned out to be a dialog (a resizable window of the
     *  program followed): its place is no longer remembered. */
    fun notMain() { mainWindow = false }

    fun title(t: String) {
        title = t.ifEmpty { "Linux" }
        val label = title.toString()
        // a bitmap icon has only the older constructor (the builder takes resource ids, and exists from Android 13)
        @Suppress("DEPRECATION")
        setTaskDescription(icon?.let { ActivityManager.TaskDescription(label, it) }
            ?: if (android.os.Build.VERSION.SDK_INT >= 33) app.kestrel.linux.labelOnly(label) else ActivityManager.TaskDescription(label))
    }

    /** This window's content area on the screen. */
    fun screenBounds(): android.graphics.Rect {
        val xy = IntArray(2)
        view.getLocationOnScreen(xy)
        return android.graphics.Rect(xy[0], xy[1], xy[0] + view.width, xy[1] + view.height)
    }

    /** The Linux window went away: close without asking it. */
    fun closeFromLinux() {
        closedByLinux = true
        finishAndRemoveTask()
    }

    // a stale window (replaced for the same toplevel) must not touch the new one's surface
    override fun surfaceCreated(holder: SurfaceHolder) { if (current) Compositor.setAppSurface(id, holder.surface) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!current) return
        Compositor.setAppSurface(id, holder.surface)
        Compositor.appWindowSize(id, width, height)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { if (current) Compositor.setAppSurface(id, null) }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::input.isInitialized) {
            // only the live window (one restored for a toplevel gone is not)
            if (hasFocus && current) { val dex = app.kestrel.linux.Compositor.isDex(this); app.kestrel.linux.input.SystemKeys.apply(this, dex); app.kestrel.linux.input.KeyCapture.focus(input, dex) }
            else app.kestrel.linux.input.KeyCapture.unfocus(input)
        }
        if (::input.isInitialized) uiChanged()
        if (hasFocus) app.kestrel.linux.input.PcKeyboard.of(view)?.windowFocused()
        if (!current) return
        if (hasFocus) {
            // a modal dialog of this window stays in front of it
            AppWindows.modalChildOf(id)?.let { d ->
                getSystemService(ActivityManager::class.java).moveTaskToFront(d.taskId, 0)
                return
            }
            AppWindows.focused(id)
            Compositor.appWindowFocus(id)
            app.kestrel.linux.input.ImeBridge.windowFocused(id, view)
            Compositor.syncClipboardFrom(this)
            view.pointerIcon = Compositor.cursor.icon(this)
            Compositor.cursorListener = cursorListener
            if (captureListener !in Compositor.captureListeners) Compositor.captureListeners.add(captureListener)
        } else {
            if (::bubble.isInitialized) bubble.hide()
            if (::panel.isInitialized) panel.hide()
            app.kestrel.linux.pad.Pads.rest()
            input.focusLost(); trackpad.cancel(); fingers.focusLost(); app.kestrel.linux.input.StickyMods.releaseAll()
        }
    }

    /** A game controller's sticks and triggers. */
    override fun dispatchGenericMotionEvent(event: android.view.MotionEvent): Boolean =
        current && app.kestrel.linux.pad.Pads.motion(event) || super.dispatchGenericMotionEvent(event)

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!current) return super.dispatchKeyEvent(event)
        // a game controller's buttons, before its Back button could be taken for Android's
        if (app.kestrel.linux.pad.Pads.key(event)) return true
        back.onKey(event)?.let { return it }
        // a key press closes the bubble (the key still goes on)
        if (::bubble.isInitialized) bubble.hide()
        return input.key(event) ?: super.dispatchKeyEvent(event)
    }

    override fun onDestroy() {
        back.release()
        fingers.release()
        if (::input.isInitialized) app.kestrel.linux.input.KeyCapture.unfocus(input)
        if (id != 0) app.kestrel.linux.input.StickyMods.releaseFor(id)
        if (current) {
            // the user closed the window (or removed the task): ask the Linux app to close
            if (isFinishing && !closedByLinux) Compositor.appWindowClose(id)
            Compositor.appWindowGone(id)
            InputForwarder.windowGone(id)
        }
        if (id != 0) AppWindows.unregister(id, this)
        if (Compositor.cursorListener === cursorListener) Compositor.cursorListener = null
        if (id != 0) Compositor.gestureListeners.remove(id, gestureListener)
        if (id != 0) Compositor.selectionListeners.remove(id, selectionListener)
        Compositor.captureListeners.remove(captureListener)
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ID = "id"
        const val EXTRA_TITLE = "title"
        const val EXTRA_APP_ID = "app_id"
        const val EXTRA_SESSION = "session"
        /** An app's main window (no parent): its place is remembered. */
        const val EXTRA_MAIN = "main"
        /** A main window that cannot be resized: its place is kept apart (see [WindowPlaces.placeKey]). */
        const val EXTRA_FIXED = "fixed"
        /** Opened at a remembered place (so it can float here). */
        const val EXTRA_FROM_PLACE = "from_place"
        /** The top of the launch bounds asked for (no extra: none asked). */
        const val EXTRA_ASKED_TOP = "asked_top"
    }
}

/** Open per-app windows by compositor id; the compositor's window events go through here. */
object AppWindows {
    private val open = HashMap<Int, WeakReference<WindowActivity>>()
    /** The desktop window's view (drags that start on the desktop). */
    @Volatile var desktopView: WeakReference<android.view.View>? = null
    /** Windows asked for and not registered yet: started again if Android did not start them. */
    private class Pending(val intent: android.content.Intent, val opts: Bundle?, val since: Long)
    private val pending = HashMap<Int, Pending>()
    /** Closed by Linux before their window registered: the window closes itself when it does. */
    private val closed = HashSet<Int>()

    @Synchronized fun register(id: Int, a: WindowActivity) { open[id] = WeakReference(a); pending.remove(id); maxAsked.remove(id)?.let { a.maxOnResume = it }; waitingDone(a, id) }
    /** Maximize asked for before the window registered (a program that starts maximized). */
    private val maxAsked = HashMap<Int, Boolean>()
    @Synchronized fun unregister(id: Int, a: WindowActivity) {
        if (open[id]?.get() === a) { open.remove(id); modalParent.remove(id); dialogParent.remove(id); minimized.remove(id); focusOrder.remove(id); mainApp.remove(id); dialogLike.remove(id); fixedMain.remove(id) }
    }
    /** Main windows (no parent) by their app id: a second one of an app opens stepped from the first. */
    private val mainApp = HashMap<Int, String>()
    /** Windows the compositor said look like dialogs by their own hints, until they open: true a dialog (modal, a
     *  dialog type), false only a fixed size. */
    private val dialogLike = HashMap<Int, Boolean>()
    /** Fixed-size windows taken for their program's main window (no main window was open). */
    private val fixedMain = HashSet<Int>()

    /** Main windows of [appId] open or asked for, other than [id]. */
    @Synchronized private fun openOf(appId: String, id: Int): Int =
        mainApp.count { (k, v) -> k != id && v == appId && (k in open || k in pending) }

    /** The main window of [appId] open now that its dialogs go over (the one used last), other than [id]; null: none. */
    @Synchronized private fun ownerOf(appId: String, id: Int): Int? {
        if (appId.isEmpty()) return null
        val mine = mainApp.filter { (k, v) -> k != id && v == appId && k in open }.keys
        return focusOrder.lastOrNull { it in mine } ?: mine.firstOrNull()
    }

    /**
     * How a window opens at a remembered [place] (on One UI a full-screen windowing mode in the launch
     * options opens it maximized; launch bounds equal to the screen leave it floating and pushed down).
     */
    fun launchOptions(place: WindowPlaces.Place): Bundle =
        if (place.max) android.app.ActivityOptions.makeBasic().toBundle().apply { putInt("android.activity.windowingMode", 1) }
        else android.app.ActivityOptions.makeBasic().setLaunchBounds(android.graphics.Rect(place.x, place.y, place.x + place.w, place.y + place.h)).toBundle()

    /**
     * The screen's work area for fitting a remembered place: the screen less the status and navigation bars (One UI
     * moves a pop-up window below the status bar, so a window as tall as the screen would end past its bottom).
     */
    private fun screenArea(ctx: android.content.Context): WindowPlaces.Area {
        val r = try {
            val m = (get(focusOrder.lastOrNull() ?: 0) ?: open.values.firstNotNullOfOrNull { it.get() })?.windowManager?.maximumWindowMetrics
                ?: ctx.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics
            val bars = m.windowInsets.getInsetsIgnoringVisibility(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            android.graphics.Rect(m.bounds.left + bars.left, m.bounds.top + bars.top, m.bounds.right - bars.right, m.bounds.bottom - bars.bottom)
        } catch (e: Exception) { null }
        if (r != null && !r.isEmpty) return WindowPlaces.Area(r.left, r.top, r.right, r.bottom)
        val m = ctx.resources.displayMetrics
        return WindowPlaces.Area(0, 0, m.widthPixels, m.heightPixels)
    }
    /** The lowest top One UI gives a floating window, learned per orientation (0: not known). */
    private fun lowestTop(ctx: android.content.Context, landscape: Boolean): Int =
        ctx.getSharedPreferences("kestrel-window-top", android.content.Context.MODE_PRIVATE).getInt(if (landscape) "land" else "port", 0)

    fun learnTop(ctx: android.content.Context, asked: Int, actual: Int, landscape: Boolean) {
        val p = ctx.getSharedPreferences("kestrel-window-top", android.content.Context.MODE_PRIVATE)
        val key = if (landscape) "land" else "port"
        val known = p.getInt(key, 0)
        val now = WindowPlaces.learnTop(known, asked, actual)
        if (now != known) {
            p.edit().putInt(key, now).apply()
            android.util.Log.i("kestrel-windows", "windows open no higher than $now ($key)")
        }
    }

    /** The usable area as a Rect (a maximized program's window). */
    fun usableRect(ctx: android.content.Context): android.graphics.Rect = synchronized(this) { usableArea(ctx) }.let { android.graphics.Rect(it.left, it.top, it.right, it.bottom) }

    /** [screenArea] less what One UI keeps above a floating window. */
    private fun usableArea(ctx: android.content.Context): WindowPlaces.Area {
        val a = screenArea(ctx)
        return WindowPlaces.usable(a, lowestTop(ctx, a.width > a.height))
    }

    @Synchronized fun get(id: Int): WindowActivity? = open[id]?.get()
    @Synchronized fun wasClosed(id: Int): Boolean = closed.remove(id)
    @Synchronized fun count(): Int = open.size

    /** Every per-app window closes (the compositor stopped). */
    fun closeAll() {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            val all = synchronized(this) { pending.clear(); open.values.mapNotNull { it.get() } }
            all.forEach { it.closeFromLinux() }
        }
    }

    /** A window not started this long after it was asked for was held back by Android (see [waiting]). */
    private const val WAITING_AFTER_MS = 2500L
    private const val WAITING_CHANNEL = "windows"

    /**
     * Window [id] of a Linux program was not started: Android starts no activity for an app with no window in front
     * (background start limits; the program opened it while another app was in front). A notification names it, and a
     * tap opens it (a start the user asked for is allowed); bringing any Kestrel window to the front opens it too
     * ([retryPending]). One notification per window, gone once the window is there or Linux closed it.
     */
    private fun waiting(ctx: android.content.Context, id: Int, title: String, i: android.content.Intent, opts: Bundle?) {
        android.util.Log.i("kestrel-windows", "window $id not started: no Kestrel window in front; told by a notification")
        val nm = ctx.getSystemService(android.app.NotificationManager::class.java)
        nm.createNotificationChannel(android.app.NotificationChannel(WAITING_CHANNEL, "Linux windows waiting to open", android.app.NotificationManager.IMPORTANCE_DEFAULT))
        val pi = android.app.PendingIntent.getActivity(ctx, id, i, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT, opts)
        val n = android.app.Notification.Builder(ctx, WAITING_CHANNEL)
            .setSmallIcon(app.kestrel.linux.R.drawable.ic_stat_kestrel)
            .setContentTitle(title.ifEmpty { "A Linux window" })
            .setContentText("A Linux program opened a window. Tap to show it.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        try { nm.notify(WAITING_TAG, id, n) } catch (e: Exception) { android.util.Log.w("kestrel-windows", "window $id: $e") }
    }
    private const val WAITING_TAG = "window-waiting"

    private fun waitingDone(ctx: android.content.Context, id: Int) =
        ctx.getSystemService(android.app.NotificationManager::class.java).cancel(WAITING_TAG, id)

    /**
     * Android may not start a window while no Kestrel window is in front (background start
     * limits): windows still not there after 2 s are asked for again when a Kestrel window
     * comes to the front.
     */
    fun retryPending(ctx: android.content.Context) {
        val now = android.os.SystemClock.uptimeMillis()
        val again = synchronized(this) { pending.filterValues { now - it.since > 2000 }.toList() }
        for ((id, p) in again) {
            synchronized(this) { pending[id] = Pending(p.intent, p.opts, now) }
            try { ctx.startActivity(p.intent, p.opts) } catch (e: Exception) { android.util.Log.w("kestrel-windows", "window $id: $e") }
        }
    }

    /** Windows the compositor minimized, and the open windows by when they last had focus (the latest last). */
    private val minimized = HashSet<Int>()
    private val focusOrder = ArrayList<Int>()

    @Synchronized fun focused(id: Int) { focusOrder.remove(id); focusOrder.add(id); minimized.remove(id) }

    /**
     * A touch on the desktop window brings Android's desktop task above the app windows, which then look closed (no
     * event reaches Linux). With the trackpad the whole desktop is a pad, so a finger anywhere outside a window did
     * it. The windows go back in front, the one used last on top; minimized ones stay away.
     */
    fun raiseOpen(ctx: android.content.Context) {
        val tasks = synchronized(this) {
            focusOrder.filter { it in open && it !in minimized }.mapNotNull { get(it)?.taskId }
        }
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        for (t in tasks) try { am.moveTaskToFront(t, 0) } catch (e: Exception) { android.util.Log.w("kestrel-windows", "raise task $t: $e") }
    }

    /** Modal dialog → its parent; the dialog comes back to the front whenever the parent is focused. */
    private val modalParent = HashMap<Int, Int>()
    /** Every dialog → its parent: a parent window opened again comes back behind its dialogs. */
    private val dialogParent = HashMap<Int, Int>()

    @Synchronized private fun dialogsOf(parent: Int): List<WindowActivity> =
        dialogParent.filterValues { it == parent }.keys.mapNotNull { get(it) }

    @Synchronized fun modalChildOf(parent: Int): WindowActivity? =
        modalParent.entries.firstOrNull { it.value == parent }?.key?.let { get(it) }

    /**
     * Called from the compositor thread (kind 0 open, 1 title, 2 close, 3 minimize, 4 drag
     * start, 5 drag end, 6 to the front, 7 maximize: w 1 on, 0 off, 8 its own icon set or changed, 9 a dialog by its own hints, before its open). For an open, [parent] is the window it is a dialog of (0: none),
     * negative when the dialog is modal.
     */
    fun onEvent(ctx: android.content.Context, kind: Int, id: Int, title: String, appId: String, w: Int, h: Int, parent: Int) {
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        android.util.Log.i("kestrel-windows", "event $kind window $id '$title' app '$appId' ${w}x$h parent $parent")
        when (kind) {
            0 -> main.post {
                // a dialog that names no parent goes over the program's main window; one with no main window yet
                // is not the program's main window (WindowPlaces.roleOf)
                val role = synchronized(this) {
                    closed.remove(id)
                    val hint = dialogLike.remove(id)
                    val r = WindowPlaces.roleOf(parent, hint == true, hint == false, ownerOf(appId, id))
                    if (parent < 0) modalParent[id] = -parent
                    if (r.over != 0) dialogParent[id] = r.over
                    if (r.main && appId.isNotEmpty()) mainApp[id] = appId
                    if (r.main && r.fixed) fixedMain += id
                    // a resizable window of a program whose fixed-size window was taken for its main window: that
                    // one was a dialog (a start-up question); it no longer counts as a main window, and its place
                    // is not kept
                    if (r.main && !r.fixed && appId.isNotEmpty()) {
                        val was = fixedMain.filter { mainApp[it] == appId }
                        for (k in was) { fixedMain.remove(k); mainApp.remove(k); get(k)?.let { a -> a.runOnUiThread { a.notMain() } } }
                        if (was.isNotEmpty()) WindowPlaces.remove(ctx, app.kestrel.linux.session.SessionService.stateSystem ?: app.kestrel.linux.session.Paths(ctx).system, WindowPlaces.placeKey(appId, true))
                    }
                    r
                }
                // a main window opens where the app's was last left
                val sys = app.kestrel.linux.session.SessionService.stateSystem ?: app.kestrel.linux.session.Paths(ctx).system
                val stored = if (role.main) WindowPlaces.get(ctx, sys, WindowPlaces.placeKey(appId, role.fixed)) else null
                val place = stored?.let {
                    WindowPlaces.launchPlace(it, openOf(appId, id), Math.round(32 * ctx.resources.displayMetrics.density), synchronized(this) { usableArea(ctx) })
                }
                val i = android.content.Intent(ctx, WindowActivity::class.java)
                    .setData(android.net.Uri.parse("kestrel://window/$id"))
                    .putExtra(WindowActivity.EXTRA_ID, id).putExtra(WindowActivity.EXTRA_TITLE, title).putExtra(WindowActivity.EXTRA_APP_ID, appId)
                    .putExtra(WindowActivity.EXTRA_SESSION, Compositor.session)
                    .putExtra(WindowActivity.EXTRA_MAIN, role.main).putExtra(WindowActivity.EXTRA_FIXED, role.fixed).putExtra(WindowActivity.EXTRA_FROM_PLACE, place != null)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_NEW_DOCUMENT or android.content.Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                // starting bounds (freeform/DeX): the client's own size (output pixels); a dialog
                // centred over its parent's window, anything else near the top-left; kept on the
                // screen, and maximized when it cannot fit (a program already fullscreen)
                val start = if (place == null) {
                    val area = synchronized(this) { usableArea(ctx) }
                    val over = get(role.over)?.takeIf { role.over != 0 }?.screenBounds()
                    // a dialog alone (no window of its program to go over) is centred on the screen
                    val lone = role.over == 0 && !role.main
                    WindowPlaces.startPlace(w, h, over?.centerX() ?: if (lone) (area.left + area.right) / 2 else null,
                        over?.centerY() ?: if (lone) (area.top + area.bottom) / 2 else null, area)
                } else null
                val opts = (place ?: start)?.let { launchOptions(it) }
                (place ?: start)?.takeIf { !it.max }?.let { i.putExtra(WindowActivity.EXTRA_ASKED_TOP, it.y) }
                if (place != null) android.util.Log.i("kestrel-windows", "window $id opens at the place of '$appId': max ${place.max} ${place.x},${place.y} ${place.w}x${place.h}")
                synchronized(this) { pending[id] = Pending(i, opts, android.os.SystemClock.uptimeMillis()) }
                try { ctx.startActivity(i, opts) } catch (e: Exception) { android.util.Log.w("kestrel-windows", "window $id: $e") }
                // Android does not start a window while no Kestrel window is in front (a program that opens one
                // while another app is in front): the user is told, and a tap opens it
                main.postDelayed({ if (synchronized(this) { id in pending }) waiting(ctx, id, title, i, opts) }, WAITING_AFTER_MS)
                // opened again while its dialogs are up ("Save changes?" after a close): they go
                // back in front of it once it is shown
                if (dialogsOf(id).isNotEmpty()) main.postDelayed({
                    val am = ctx.getSystemService(android.app.ActivityManager::class.java)
                    dialogsOf(id).forEach { am.moveTaskToFront(it.taskId, 0) }
                }, 700)
            }
            1 -> main.post { get(id)?.title(title) }
            2 -> main.post {
                val a = get(id)
                if (a != null) a.closeFromLinux()
                else synchronized(this) {
                    // not registered yet (or never started): it must not stay open when it is
                    pending.remove(id)
                    waitingDone(ctx, id)
                    mainApp.remove(id)
                    dialogLike.remove(id)
                    modalParent.remove(id)
                    dialogParent.remove(id)
                    closed.add(id)
                }
            }
            3 -> main.post { synchronized(this) { minimized.add(id) }; get(id)?.moveTaskToBack(true) }
            // a drag from window [id] (0: the desktop) goes on as an Android drag; w = touch id + 1
            4 -> main.post {
                val v = if (id == 0) desktopView?.get() else get(id)?.surfaceView
                if (v != null) InputForwarder.startDrag(v, id, w - 1)
            }
            // the compositor ended the drag (drop, release, or the client went away)
            5 -> main.post { InputForwarder.dragEnded() }
            // the program asked to be maximized (w = 1) or restored
            7 -> main.post {
                val a = get(id)
                if (a != null) a.programMaximize(w != 0) else synchronized(this) { maxAsked[id] = w != 0 }
            }
            // the window's own icon was set or changed
            8 -> get(id)?.refreshOwnIcon()
            // the window looks like a dialog by its own hints (w 1: modal or a dialog type, 0: only a fixed size); told
            // before its open
            9 -> synchronized(this) { dialogLike[id] = w == 1 }
            // the app asked to come to the front (a notification's action): its window does
            6 -> main.post {
                val a = get(id) ?: return@post
                try { ctx.getSystemService(android.app.ActivityManager::class.java).moveTaskToFront(a.taskId, 0) }
                catch (e: Exception) { android.util.Log.w("kestrel-windows", "window $id to front: $e") }
            }
        }
    }
}
