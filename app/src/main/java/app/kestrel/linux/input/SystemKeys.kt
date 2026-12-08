package app.kestrel.linux.input

import android.app.Activity
import android.content.ComponentName
import android.util.Log

/**
 * System shortcuts for Linux (without them Alt+Tab switched Android's windows instead of Linux's, and
 * the Meta key never reached Linux). Samsung's window manager hands a window that asks for them the
 * keys DeX and One UI keep otherwise (Alt+Tab, Meta and its combinations); asked for whenever a
 * Kestrel window has the focus, unless the user leaves them to Android (Settings). Elsewhere it does
 * nothing.
 */
object SystemKeys {
    private const val TAG = "kestrel-keys"

    fun wanted(a: Activity) = a.getSharedPreferences("desktop", Activity.MODE_PRIVATE).getBoolean("system_keys", true)

    /**
     * With Samsung DeX on ([dex], the focused window's own state, the same the capture service uses), the window does
     * not ask: Alt+Tab is DeX's own switcher there (an asked-for key would reach the window and go on to Linux, and
     * nothing would switch), so the keys stay the window manager's. The request cannot be made per key, so Meta
     * shortcuts then reach Linux only through the capture service.
     */
    fun apply(a: Activity, dex: Boolean) = request(a, wanted(a) && !dex)

    fun request(a: Activity, on: Boolean) {
        try {
            val c = Class.forName("com.samsung.android.view.SemWindowManager")
            val wm = c.getMethod("getInstance").invoke(null)
            c.getMethod("requestMetaKeyEvent", ComponentName::class.java, Boolean::class.javaPrimitiveType).invoke(wm, a.componentName, on)
        } catch (e: ClassNotFoundException) {
            // not a Samsung device
        } catch (e: Throwable) {
            Log.w(TAG, "system shortcuts not available: $e")
        }
    }
}
