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
        if (!KeyCapturePolicy.takes(focusedDex, event.keyCode, event.isAltPressed, event.isMetaPressed, mapped(event))) return false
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

        /** Whether the focused window's activity runs with Samsung DeX on (the service's own context may differ). */
        @Volatile var focusedDex: Boolean? = null
            private set

        fun focus(input: InputForwarder, dex: Boolean) { focusedDex = dex; focused = input }
        fun unfocus(input: InputForwarder) { if (focused === input) { focused = null; focusedDex = null } }

        /** Whether the user turned the service on in Android's accessibility settings. */
        fun enabled(ctx: android.content.Context): Boolean {
            val list = android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = android.content.ComponentName(ctx, KeyCaptureService::class.java)
            return list.split(':').any { android.content.ComponentName.unflattenFromString(it) == me }
        }
    }
}

/** Which of the keys Android keeps for itself Kestrel takes. Plain Kotlin: unit-tested. */
object KeyCapturePolicy {
    /**
     * Meta and its combinations, Alt+Tab and Alt+Esc, while a Kestrel window is in front. With Samsung DeX on,
     * Alt+Tab stays DeX's own switcher (the Android windows are what it switches), so it is left alone.
     */
    fun reserved(keyCode: Int, alt: Boolean, meta: Boolean, dex: Boolean, mapped: Boolean = false): Boolean {
        if (mapped) return true
        if (keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT || meta) return true
        if (alt && keyCode == KeyEvent.KEYCODE_TAB) return !dex
        return alt && keyCode == KeyEvent.KEYCODE_ESCAPE
    }

    /**
     * Whether the service takes a fresh physical key: only with a Kestrel window in front, and only a reserved one.
     * [focusDex] is that window's DeX state, null while no Kestrel window has the focus.
     */
    fun takes(focusDex: Boolean?, keyCode: Int, alt: Boolean, meta: Boolean, mapped: Boolean = false) =
        focusDex != null && reserved(keyCode, alt, meta, focusDex, mapped)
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
