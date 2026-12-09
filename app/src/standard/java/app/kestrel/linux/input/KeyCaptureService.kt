package app.kestrel.linux.input

import android.accessibilityservice.AccessibilityService
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import app.kestrel.linux.desktop.InputForwarder

/**
 * Keyboard shortcuts Android keeps for itself (Alt+Tab, Alt+Esc, Meta combinations) for Linux.
 * An app sees such keys only through an accessibility service that filters key events,
 * which the user turns on in Android's settings. Only those shortcuts are taken, only from a
 * physical keyboard, only while a Kestrel window has the focus, and only when
 * the key is fresh (never one left from before the user switched away). Everything else (typing,
 * which goes through Android's keyboard; Home, Recents, brightness) stays Android's.
 */
class KeyCaptureService : AccessibilityService() {
    /** The keys whose DOWN this service took, until their UP (so the UP never leaks to Android or Linux alone). */
    private val claims = Claims()

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val id = Claims.id(event.deviceId, event.scanCode, event.keyCode)
        // the matching UP of a DOWN taken before is always taken; a forwarded key's UP also reaches Linux
        if (event.action == KeyEvent.ACTION_UP) {
            val forwarded = claims.release(id) ?: return false
            if (forwarded) KeyCapture.focused?.key(event)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount > 0) {
            val forwarded = claims.forwarded(id) ?: return false
            if (forwarded) KeyCapture.focused?.key(event)
            return true
        }
        // Settings → Key mappings, step 1: the key is the answer, not input for Linux; also with no window focused
        if (KeyCapture.capturable(event)) KeyCapture.capture?.let { hook ->
            val taken = hook(event)
            if (taken) claims.claim(id, false)
            return taken
        }
        val target = KeyCapture.focused ?: return false
        if (!KeyCapture.capturable(event)) return false
        // a key queued before focus moved away is not taken
        if (android.os.SystemClock.uptimeMillis() - event.eventTime > STALE_MS) return false
        if (!KeyCapturePolicy.takes(KeyCapture.focusedDex, event.keyCode, event.isAltPressed, event.isMetaPressed, mapped(event))) return false
        val taken = target.key(event) == true
        if (taken) claims.claim(id, true)
        return taken
    }

    /** Search and Language switch: Android keeps them unless a mapping is for them (the capture is handled before this). */
    private fun mapped(e: KeyEvent) =
        (e.keyCode == KeyEvent.KEYCODE_SEARCH || e.keyCode == KeyEvent.KEYCODE_LANGUAGE_SWITCH) && KeyMappings.has(app.kestrel.linux.desktop.KeyMap.evdev(e))

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object {
        private const val STALE_MS = 150L
    }
}
