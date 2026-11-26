package app.kestrel.linux.input

import android.app.Activity
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import app.kestrel.linux.BackCallback
import app.kestrel.linux.desktop.InputForwarder

/**
 * Android's Back for the desktop and the per-app windows: the decision is
 * pure ([decide], [fromKey], [afterSideButton]); [Hook] is the thin Android wrapper.
 */
object BackRouter {
    /** What the window shows: [linuxShowing] is a running system's picture with no start, stop or failure card over it. */
    data class State(val linuxShowing: Boolean, val menuOpen: Boolean, val bubbleOpen: Boolean, val panelOpen: Boolean = false, val keyboardOpen: Boolean = false)

    enum class Decision { CLOSE_PANEL, CLOSE_MENU, CLOSE_BUBBLE, CLOSE_KEYBOARD, TO_LINUX, ANDROID }

    /** Back's order: the quick panel, then the quick menu, then the bubble, then a solid PC keyboard ([State.keyboardOpen], true only when `PcKeyboardPolicy.backTakes`), then Linux; outside that state Android's own Back. */
    fun decide(s: State): Decision = when {
        !s.linuxShowing -> Decision.ANDROID
        s.panelOpen -> Decision.CLOSE_PANEL
        s.menuOpen -> Decision.CLOSE_MENU
        s.bubbleOpen -> Decision.CLOSE_BUBBLE
        s.keyboardOpen -> Decision.CLOSE_KEYBOARD
        else -> Decision.TO_LINUX
    }

    /** What a `KEYCODE_BACK` key event is. */
    enum class KeyBack {
        /** Android's Back (no scan code, or not from a keyboard): decided by [decide]. */
        ANDROID,
        /** A mouse's side button: already sent as a button, so dropped. */
        SWALLOW,
        /** A keyboard's Back key (it has a scan code): goes to Linux as a key, as before. */
        KEY,
    }

    fun fromKey(fromMouse: Boolean, fromKeyboard: Boolean, scanCode: Int): KeyBack = when {
        fromMouse -> KeyBack.SWALLOW
        !fromKeyboard || scanCode == 0 -> KeyBack.ANDROID
        else -> KeyBack.KEY
    }

    /** A Back that follows a mouse side-button event by at most this is that button's, not a second Back. */
    const val SIDE_WINDOW_MS = 100L

    fun afterSideButton(nowMs: Long, lastSideMs: Long): Boolean = lastSideMs != 0L && nowMs - lastSideMs in 0..SIDE_WINDOW_MS

    /** A Back acts on a release that was not cancelled (the system drops a cancelled one) and is not the side button's second Back. */
    fun actsOn(isUp: Boolean, canceled: Boolean, nowMs: Long, lastSideMs: Long): Boolean = isUp && !canceled && !afterSideButton(nowMs, lastSideMs)

    fun fromKey(e: KeyEvent): KeyBack =
        fromKey(e.isFromSource(android.view.InputDevice.SOURCE_MOUSE), e.isFromSource(android.view.InputDevice.SOURCE_KEYBOARD), e.scanCode)

    /**
     * One window's Back: an `OnBackInvokedCallback` registered while [state] says Back is ours, and the
     * key path for devices that still deliver `KEYCODE_BACK`. [act] gets the decision (never ANDROID).
     */
    class Hook(private val activity: Activity, private val state: () -> State, private val act: (Decision) -> Unit) {
        private var registered = false

        /** From Android 13 the system's back dispatcher; below, [onKey] and the activity's `onBackPressed` carry Back. */
        private val back: BackCallback? = if (Build.VERSION.SDK_INT >= 33) BackCallback(activity) {
            val d = decide(state())
            when {
                afterSideButton(SystemClock.uptimeMillis(), InputForwarder.lastSideButtonMs) -> {}
                d == Decision.ANDROID -> {
                    // the state changed since it was registered: Android's usual Back
                    unregister()
                    @Suppress("DEPRECATION") activity.onBackPressed()
                }
                else -> act(d)
            }
        } else null

        /** Call when [state] may have changed (session state, menu or bubble opened or closed). */
        fun update() {
            val want = decide(state()) != Decision.ANDROID
            if (want == registered) return
            if (want) {
                if (Build.VERSION.SDK_INT >= 33) back?.register()
                registered = true
            } else unregister()
        }

        private fun unregister() {
            if (!registered) return
            if (Build.VERSION.SDK_INT >= 33) back?.unregister()
            registered = false
        }

        /** Call from `onDestroy`. */
        fun release() = unregister()

        /**
         * `dispatchKeyEvent`: null means "not a Back for this class, carry on"; true is consumed. The decision is
         * taken on the release, as the system's own Back does.
         */
        fun onKey(e: KeyEvent): Boolean? {
            if (e.keyCode != KeyEvent.KEYCODE_BACK) return null
            return when (fromKey(e)) {
                KeyBack.KEY -> null
                KeyBack.SWALLOW -> true
                KeyBack.ANDROID -> {
                    val d = decide(state())
                    if (d == Decision.ANDROID) return null
                    if (actsOn(e.action == KeyEvent.ACTION_UP, e.isCanceled, SystemClock.uptimeMillis(), InputForwarder.lastSideButtonMs)) act(d)
                    true
                }
            }
        }
    }
}
