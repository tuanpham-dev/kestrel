package app.kestrel.linux.desktop

import android.app.Activity
import android.os.SystemClock
import android.util.Log
import android.view.View
import java.io.File

/**
 * What a desktop window goes through when its size changes, in logcat under [TAG]: configuration
 * changes, the root view's layouts, the picture's surface, focus, resume and pause, and every output
 * size written for Linux. Release builds too: it only logs. One per desktop window ([attach]).
 *
 * 2 s after a configuration change that moved the window's bounds, the window's bounds, the root
 * view's size and the picture surface's size are compared ([mismatch]). When they disagree, one
 * `MISMATCH` block with every value is logged and written to `files/diag/window-<epoch>.txt` (the
 * newest five are kept; Export logs includes them), the window is asked to lay out once more, and 1 s
 * later whether that helped is logged.
 */
class WindowDiag private constructor(private val activity: Activity, private val root: View, private val picture: View, private val handle: () -> View?) {
    data class Size(val w: Int, val h: Int) {
        override fun toString() = "${w}x$h"
    }

    companion object {
        const val TAG = "kestrel-window"
        private const val CHECK_MS = 2000L
        private const val RECOVERY_MS = 1000L
        private const val KEEP = 5
        /** Pixels the widths may differ by (rounding, a DeX window's edge). */
        private const val SLACK = 16

        /** The desktop window that was resumed last, for the debug dump. */
        @Volatile private var active: java.lang.ref.WeakReference<WindowDiag>? = null

        /**
         * Why the [window]'s bounds, the [root] view's size and the picture's [surface] size do not agree, or null
         * when they do: the root laid out since the change ([laidOutSinceChange]), a surface of some size, the root
         * and the surface as wide as the window, and no taller (Android's keyboard and the key row shorten the
         * picture, never widen it).
         */
        fun mismatch(window: Size, root: Size, surface: Size?, laidOutSinceChange: Boolean): String? {
            fun fits(s: Size) = Math.abs(s.w - window.w) <= SLACK && s.h <= window.h + SLACK
            return when {
                !laidOutSinceChange -> "root not laid out since the change"
                surface == null -> "no surface"
                surface.w <= 0 || surface.h <= 0 -> "zero-size surface $surface"
                root.w <= 0 || root.h <= 0 -> "zero-size root $root"
                !fits(root) -> "root $root does not match window $window"
                !fits(surface) -> "surface $surface does not match window $window"
                else -> null
            }
        }

        /** The desktop window [activity] with its [root] frame, the [picture] (the Linux surface) and its menu [handle]. */
        fun attach(activity: Activity, root: View, picture: View, handle: () -> View?): WindowDiag = WindowDiag(activity, root, picture, handle).also { it.start() }

        /** Writes a dump of the desktop window resumed last (reason "requested"); its file, or null with none. */
        fun dump(): File? = active?.get()?.dumpNow()
    }

    private var surface: Size? = null
    private var lastBounds: Size? = null
    /** uptime of the last change of the window's bounds, and of the root's last layout */
    private var changedAt = 0L
    private var laidOutAt = 0L
    private var check: Runnable? = null
    private var attached = true

    private val layoutListener = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
        laidOutAt = SystemClock.uptimeMillis()
        if (r - l != orr - ol || b - t != ob - ot) Log.i(TAG, "layout ${orr - ol}x${ob - ot} -> ${r - l}x${b - t}")
    }

    private fun start() {
        lastBounds = bounds()
        root.addOnLayoutChangeListener(layoutListener)
    }

    fun detach() {
        attached = false
        root.removeOnLayoutChangeListener(layoutListener)
        check?.let { root.removeCallbacks(it) }
        check = null
        if (active?.get() === this) active = null
    }

    private fun bounds(): Size? = activity.windowManager?.currentWindowMetrics?.bounds?.let { Size(it.width(), it.height()) }

    fun configuration(c: android.content.res.Configuration) {
        val b = bounds()
        val o = when (c.orientation) { android.content.res.Configuration.ORIENTATION_LANDSCAPE -> "landscape"; android.content.res.Configuration.ORIENTATION_PORTRAIT -> "portrait"; else -> "undefined" }
        Log.i(TAG, "configuration $o ${c.screenWidthDp}x${c.screenHeightDp} dp, window $b")
        // only a change of the window's bounds asks for a new layout
        if (b != lastBounds) changedAt = SystemClock.uptimeMillis()
        lastBounds = b
        check?.let { root.removeCallbacks(it) }
        val r = Runnable { check = null; compare() }
        check = r
        root.postDelayed(r, CHECK_MS)
    }

    fun surfaceCreated() = Log.i(TAG, "surfaceCreated")
    fun surfaceChanged(w: Int, h: Int) { surface = Size(w, h); Log.i(TAG, "surfaceChanged ${w}x$h") }
    fun surfaceDestroyed() { surface = null; Log.i(TAG, "surfaceDestroyed") }
    fun focus(has: Boolean) = Log.i(TAG, "focus $has")
    fun resume() { active = java.lang.ref.WeakReference(this); Log.i(TAG, "resume") }
    fun pause() = Log.i(TAG, "pause")
    fun output(w: Int, h: Int) = Log.i(TAG, "output $w $h at ${SystemClock.uptimeMillis()}")

    /**
     * Laid out since the change: a layout at or after it, or (the layout pass may run just before the
     * configuration change is delivered) a root already the window's width.
     */
    private fun laidOut(b: Size): Boolean = laidOutAt >= changedAt || Math.abs(root.width - b.w) <= SLACK

    private fun reason(): String? {
        val b = bounds() ?: return null
        return mismatch(b, Size(root.width, root.height), surface, laidOut(b))
    }

    private fun compare() {
        if (!attached) return
        val why = reason() ?: return
        val block = block("MISMATCH", why)
        Log.w(TAG, block)
        write(block)
        activity.window?.decorView?.let { it.requestLayout(); it.invalidate() }
        root.postDelayed({
            if (attached) Log.i(TAG, reason()?.let { "recovery: still $it" } ?: "recovery: agree")
        }, RECOVERY_MS)
    }

    private fun block(head: String, why: String): String {
        fun v(x: View?) = if (x == null) "none" else "${x.width}x${x.height} attached=${x.isAttachedToWindow} visibility=${x.visibility} layoutRequested=${x.isLayoutRequested}"
        val now = SystemClock.uptimeMillis()
        return buildString {
            append("$head $why\n")
            append("time ${System.currentTimeMillis()} uptime $now\n")
            append("window ${bounds()}\n")
            append("surface $surface\n")
            append("changed ${now - changedAt} ms ago, root laid out ${now - laidOutAt} ms ago\n")
            append("root ${v(root)}\n")
            append("picture ${v(picture)}\n")
            append("handle ${v(handle())}\n")
        }
    }

    private fun write(text: String): File? = try {
        val dir = File(activity.filesDir, "diag").apply { mkdirs() }
        val f = File(dir, "window-${System.currentTimeMillis()}.txt")
        f.writeText(text)
        dir.listFiles { x -> x.name.startsWith("window-") }?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
        f
    } catch (e: Exception) {
        Log.w(TAG, "diag not written: $e")
        null
    }

    private fun dumpNow(): File? {
        val text = block("DUMP", "requested")
        Log.i(TAG, text)
        return write(text)
    }
}
