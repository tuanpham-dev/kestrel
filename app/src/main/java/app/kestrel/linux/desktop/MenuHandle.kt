package app.kestrel.linux.desktop

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import app.kestrel.linux.input.Haptics
import app.kestrel.linux.input.KestrelView
import app.kestrel.linux.input.PcKeyboard
import app.kestrel.linux.ui.Theme

/**
 * The quick-menu handle of an app window: the desktop window's handle
 * (`DesktopActivity.addMenuHandle`, same size and colours) at the right edge of [host], the window's frame. A finger
 * tap calls [onTap]; a finger drag moves it up or down and the place (a fraction of the height, the pref
 * `window_handle_y`) is shared by every app window. A primary-button mouse click on the visible bar is a tap too
 * (not with [mouseTaps] off, the desktop window's: its right edge is a maximized app's scrollbar);
 * every other mouse event, and every pen event, goes on to the Linux picture under it.
 *
 * It lives in [host] (not in the picture's frame), so a picture lifted or zoomed for a keyboard does not carry it,
 * and it never sits lower than the bottom of the visible picture ([KestrelView.visibleBottomOnScreen]): an open
 * keyboard does not cover it.
 */
class MenuHandle(
    private val activity: Activity,
    private val host: FrameLayout,
    private val view: KestrelView,
    /** The "desktop" pref that holds the place: a fraction of [host]'s height. */
    private val prefKey: String = PREF,
    /** The desktop window's own look (thin line outline in the theme's line colour) instead of the app windows' two-tone bar. */
    private val desktopLook: Boolean = false,
    /** Whether a primary-button mouse click on the bar is a tap; off, every mouse event goes on to the Linux picture (the desktop window's). */
    private val mouseTaps: Boolean = true,
    private val onTap: () -> Unit,
) {
    private val d = activity.resources.displayMetrics.density
    private val prefs = activity.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    // a 6 x 44 dp visual in the handle token, inside a 24 x 64 dp touch area at the right edge (as the desktop's)
    private val bar = View(activity).apply { background = shape(Theme.tokens(activity)) }
    private val handle = FrameLayout(activity).apply {
        contentDescription = "Kestrel menu"
        addView(bar, FrameLayout.LayoutParams((6 * d).toInt(), (44 * d).toInt(), Gravity.END or Gravity.CENTER_VERTICAL))
    }
    private val lp = FrameLayout.LayoutParams((24 * d).toInt(), (64 * d).toInt(), Gravity.END or Gravity.TOP)
    private var dragging = false
    private var startTop = 0
    private val finger = Haptics.Handle.Tracker(8 * d)
    /** A primary-button mouse press on the bar: the stream is the handle's until the button is let go. */
    private var mouseDown = false

    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { if (!dragging) place() }
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == prefKey && !dragging) host.post { place() } }

    init {
        host.addView(handle, lp)
        handle.setOnTouchListener { _, e -> touch(e) }
        // a mouse's button press and release come as generic events: on the bar they are the handle's too, so Linux
        // never sees half a click (hover still goes on to Linux)
        handle.setOnGenericMotionListener { _, e ->
            mouseTaps && e.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE &&
                (e.actionMasked == MotionEvent.ACTION_BUTTON_PRESS || e.actionMasked == MotionEvent.ACTION_BUTTON_RELEASE) &&
                (mouseDown || (e.actionButton == MotionEvent.BUTTON_PRIMARY && onBar(e)))
        }
        // the keyboard opening or closing, the window resized: placed again (only when the place changes)
        host.viewTreeObserver.addOnGlobalLayoutListener(layoutListener)
        host.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { prefs.registerOnSharedPreferenceChangeListener(prefsListener) }
            override fun onViewDetachedFromWindow(v: View) {
                prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
                v.viewTreeObserver.removeOnGlobalLayoutListener(layoutListener)
            }
        })
        if (host.isAttachedToWindow) prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        host.post { place() }
    }

    /** Whether ([x], [y]) in [host]'s pixels is on the handle's touch area (the PC keyboard leaves such a finger alone). */
    fun hits(x: Float, y: Float): Boolean =
        handle.visibility == View.VISIBLE && x >= handle.left && x < handle.right && y >= handle.top && y < handle.bottom

    /**
     * A maximized or full-screen window: the handle stands 6 dp in from the right edge, so the edge strip
     * (a Linux app's scrollbar) stays the app's; a floating window keeps it at the edge.
     */
    fun fullScreen(on: Boolean) {
        val m = if (on) Math.round(INSET_DP * d) else 0
        if (lp.rightMargin != m) { lp.rightMargin = m; handle.layoutParams = lp }
    }

    /** The touch area, for the window's diagnostics. */
    val touchArea: View get() = handle

    /** Slides the handle sideways ([dx] px; 0 puts it back), as the desktop's menu does while it is open. */
    fun slide(dx: Float) { handle.translationX = dx }

    /** The theme changed: the bar is drawn again. */
    fun retheme(t: Theme.Tokens) { bar.background = shape(t) }

    /**
     * The lowest top the handle may have: its bottom at the bottom of the visible picture (above Android's keyboard
     * and a lifting PC keyboard), and above an open PC keyboard's strip also when it lies over the picture (See-through).
     */
    private fun lowest(): Int {
        val full = host.height - lp.height
        val loc = IntArray(2).also { host.getLocationOnScreen(it) }
        var bottom = (view.visibleBottomOnScreen() - loc[1]).toInt()
        val pc = PcKeyboard.of(view)
        val box = pc?.view?.parent as? View
        if (pc != null && pc.isOpen && box != null && box.isShown) {
            val b = IntArray(2).also { box.getLocationOnScreen(it) }
            bottom = minOf(bottom, b[1] - loc[1])
        }
        return minOf(full, bottom - lp.height).coerceAtLeast(0)
    }

    private fun place() {
        val full = host.height - lp.height
        if (full <= 0) return
        val top = (prefs.getFloat(prefKey, 0.5f).coerceIn(0f, 1f) * full).toInt().coerceAtMost(lowest())
        // only when it changes (setting the same layout again would loop layout passes)
        if (top != lp.topMargin) { lp.topMargin = top; handle.layoutParams = lp }
    }

    private fun onBar(e: MotionEvent): Boolean =
        e.x >= bar.left && e.x < bar.right && e.y >= bar.top && e.y < bar.bottom

    private fun touch(e: MotionEvent): Boolean {
        val tool = e.getToolType(0)
        if (tool == MotionEvent.TOOL_TYPE_MOUSE) return mouseTaps && mouse(e)
        // a finger's handle; a pen reaches Linux under it
        if (tool != MotionEvent.TOOL_TYPE_FINGER) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { finger.down(e.rawY); startTop = lp.topMargin; dragging = true }
            MotionEvent.ACTION_MOVE -> {
                val tick = finger.move(e.rawY)
                if (finger.dragging) {
                    tick?.let { Haptics.tick(handle, it) }
                    lp.topMargin = (startTop + finger.offset(e.rawY)).toInt().coerceIn(0, lowest()); handle.layoutParams = lp
                }
            }
            MotionEvent.ACTION_CANCEL -> dragging = false
            MotionEvent.ACTION_UP -> {
                dragging = false
                val tick = finger.up()
                if (finger.dragging) {
                    prefs.edit().putFloat(prefKey, lp.topMargin.toFloat() / (host.height - lp.height).coerceAtLeast(1)).apply()
                } else {
                    tick?.let { Haptics.tick(handle, it) }
                    onTap()
                }
            }
        }
        return true
    }

    /** Only a primary-button press on the visible bar is the handle's; it acts on release. */
    private fun mouse(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                mouseDown = e.buttonState and MotionEvent.BUTTON_PRIMARY != 0 && e.buttonState and MotionEvent.BUTTON_SECONDARY == 0 && onBar(e)
                return mouseDown
            }
            MotionEvent.ACTION_UP -> if (mouseDown) { mouseDown = false; onTap(); return true }
            MotionEvent.ACTION_CANCEL -> if (mouseDown) { mouseDown = false; return true }
            else -> if (mouseDown) return true
        }
        return false
    }

    /**
     * The bar's visual: rounded on the screen side, two-tone so it holds 3:1 over any app content: the fill
     * in the `handle` token (light in a light theme, dark in a dark one) and a 1.5 dp outline of the opposite tone, so
     * one of the two stands out on a light app edge (a scrollbar trough) and the other on a dark one. The desktop
     * window's own handle keeps its look.
     */
    private fun shape(t: Theme.Tokens) = GradientDrawable().apply {
        val r = 3 * d
        cornerRadii = floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        setColor(t.handle)
        if (desktopLook) { setStroke(d.toInt(), t.line2); return@apply }
        setStroke(Math.round(1.5f * d).coerceAtLeast(1), if (t.dark) OUTLINE_ON_DARK else OUTLINE_ON_LIGHT)
    }

    companion object {
        /** Where the handle of app windows sits: a fraction of the window's height ("desktop" prefs). */
        const val PREF = "window_handle_y"
        /** How far in from the right edge the handle stands in a full-screen window (dp). */
        const val INSET_DP = 6
        /** The outline of the light-theme bar: 6.2:1 on #d2d2d2, 9.3:1 against its white fill (which is 21:1 on black). */
        private const val OUTLINE_ON_LIGHT = 0xFF3D4852.toInt()
        /** The outline of the dark-theme bar: 12:1 on black, and its dark fill is about 11:1 on #d2d2d2. */
        private const val OUTLINE_ON_DARK = 0xFFC2C7CE.toInt()
    }
}
