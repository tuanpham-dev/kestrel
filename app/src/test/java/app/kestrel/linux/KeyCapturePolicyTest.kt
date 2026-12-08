package app.kestrel.linux

import android.view.KeyEvent.KEYCODE_A
import android.view.KeyEvent.KEYCODE_ESCAPE
import android.view.KeyEvent.KEYCODE_META_LEFT
import android.view.KeyEvent.KEYCODE_TAB
import app.kestrel.linux.input.KeyCapturePolicy.takes
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which shortcuts the key capture service takes, without Android. */
class KeyCapturePolicyTest {
    @Test fun altTabWithDexOnIsLeftToDex() {
        assertFalse(takes(focusDex = true, keyCode = KEYCODE_TAB, alt = true, meta = false))
    }

    @Test fun altTabWithDexOffGoesToLinuxFromAKestrelWindow() {
        assertTrue(takes(focusDex = false, keyCode = KEYCODE_TAB, alt = true, meta = false))
    }

    @Test fun altTabWithAnotherAppInFrontIsNotTaken() {
        assertFalse(takes(focusDex = null, keyCode = KEYCODE_TAB, alt = true, meta = false))
        assertFalse(takes(focusDex = null, keyCode = KEYCODE_META_LEFT, alt = false, meta = true))
    }

    @Test fun metaStaysLinuxsWithDexOn() {
        assertTrue(takes(true, KEYCODE_META_LEFT, alt = false, meta = true))
        assertTrue(takes(true, KEYCODE_A, alt = false, meta = true))
    }

    @Test fun theFocusedWindowsDexStateDecidesNotTheServicesOwn() {
        // the same key, two windows: DeX on in one, off in the other
        assertFalse(takes(focusDex = true, keyCode = KEYCODE_TAB, alt = true, meta = false))
        assertTrue(takes(focusDex = false, keyCode = KEYCODE_TAB, alt = true, meta = false))
    }

    @Test fun altEscapeIsUnchanged() {
        assertTrue(takes(false, KEYCODE_ESCAPE, alt = true, meta = false))
        assertTrue(takes(true, KEYCODE_ESCAPE, alt = true, meta = false))
    }

    @Test fun plainKeysAreNeverTaken() {
        assertFalse(takes(false, KEYCODE_TAB, alt = false, meta = false))
        assertFalse(takes(false, KEYCODE_A, alt = true, meta = false))
    }
}
