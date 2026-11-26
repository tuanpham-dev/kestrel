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
            if (forwarded) focused?.key(event)
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount > 0) {
            val forwarded = claims.forwarded(id) ?: return false
            if (forwarded) focused?.key(event)
            return true
        }
        // Settings → Key mappings, step 1: the key is the answer, not input for Linux; also with no window focused
        if (capturable(event)) capture?.let { hook ->
            val taken = hook(event)
            if (taken) claims.claim(id, false)
            return taken
        }
        val target = focused ?: return false
        if (!capturable(event)) return false
        // a key queued before focus moved away is not taken
        if (android.os.SystemClock.uptimeMillis() - event.eventTime > STALE_MS) return false
        if (!reserved(event)) return false
        val taken = target.key(event) == true
        if (taken) claims.claim(id, true)
        return taken
    }

    /** The shortcuts Android acts on before an app sees them. */
    private fun reserved(e: KeyEvent): Boolean {
        val code = e.keyCode
        // Search and Language switch: Android keeps them unless a mapping is for them (the capture is handled before this)
        if ((code == KeyEvent.KEYCODE_SEARCH || code == KeyEvent.KEYCODE_LANGUAGE_SWITCH) && KeyMappings.has(app.kestrel.linux.desktop.KeyMap.evdev(e))) return true
        if (code == KeyEvent.KEYCODE_META_LEFT || code == KeyEvent.KEYCODE_META_RIGHT || e.isMetaPressed) return true
        return e.isAltPressed && (code == KeyEvent.KEYCODE_TAB || code == KeyEvent.KEYCODE_ESCAPE)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    companion object {
        private const val STALE_MS = 150L

        /** The focused Kestrel window's input (set and cleared as focus moves). */
        @Volatile var focused: InputForwarder? = null

        /**
         * Set while step 1 of Settings → Add a mapping waits for a key: gets every physical key the
         * service is offered, before the focus check, and returns true to take it.
         */
        @Volatile var capture: ((KeyEvent) -> Boolean)? = null

        /**
         * The one rule for what a person's key press is, shared by this service and the capture
         * dialog: a physical keyboard's key. Volume and Power stay Android's; so do the on-screen
         * keyboard's and navigation bar's keys (virtual device or hard-key flag, and a Back with no
         * scan code); a keyboard's own Back key (it has a scan code) is a key like the others.
         */
        fun capturable(e: KeyEvent): Boolean {
            when (e.keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE,
                KeyEvent.KEYCODE_POWER -> return false
                KeyEvent.KEYCODE_BACK -> if (e.scanCode == 0) return false
            }
            if (e.flags and KeyEvent.FLAG_VIRTUAL_HARD_KEY != 0) return false
            if (e.deviceId == android.view.KeyCharacterMap.VIRTUAL_KEYBOARD) return false
            return e.isFromSource(android.view.InputDevice.SOURCE_KEYBOARD) && e.device?.isVirtual == false
        }

        fun focus(input: InputForwarder) { focused = input }
        fun unfocus(input: InputForwarder) { if (focused === input) focused = null }

        /** Whether the user turned the service on in Android's accessibility settings. */
        fun enabled(ctx: android.content.Context): Boolean {
            val list = android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = android.content.ComponentName(ctx, KeyCaptureService::class.java)
            return list.split(':').any { android.content.ComponentName.unflattenFromString(it) == me }
        }
    }
}

/** Which (device, key) presses the service took, and whether each was also sent to Linux. Plain Kotlin: unit-tested. */
class Claims {
    private val keys = HashMap<Long, Boolean>()

    fun claim(id: Long, forwarded: Boolean) { keys[id] = forwarded }

    /** Whether the held key [id] was forwarded; null when it was not taken. */
    fun forwarded(id: Long): Boolean? = keys[id]

    /** The release of [id]: forwarded or not, null when the press was not taken (the release is not ours either). */
    fun release(id: Long): Boolean? = keys.remove(id)

    companion object {
        /** Keys of two keyboards stay apart; a key with no scan code is told by its key code. */
        fun id(deviceId: Int, scanCode: Int, keyCode: Int): Long =
            (deviceId.toLong() shl 32) or (if (scanCode != 0) scanCode.toLong() else 0x10000L + keyCode)
    }
}
