package app.kestrel.linux

import app.kestrel.linux.input.TouchpadSettings
import app.kestrel.linux.input.TouchpadSettings.Key
import app.kestrel.linux.input.TouchpadTaps.Pad
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The hardware touchpad's settings source. */
class TouchpadSettingsTest {
    private class Mem : TouchpadSettings.Store {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
    }

    private fun book(store: Mem, android: MutableMap<String, String>) = TouchpadSettings.Book(store) { k ->
        if (k.startsWith("touchpad_")) throw SecurityException("hidden") else android[k]
    }

    @Test fun androidStepMapsToPowerOf1_2() {
        assertEquals(2.07f, TouchpadSettings.speedOf(4), 0.01f)
        assertEquals(1f, TouchpadSettings.speedOf(0), 0f)
        assertEquals(0.83f, TouchpadSettings.speedOf(-1), 0.01f)
    }

    @Test fun hiddenKeysThatThrowAreNotReadable() {
        val b = book(Mem(), HashMap())
        for (k in listOf(Key.DRAG, Key.NATURAL)) assertFalse(k.name, b.readable(k))
        // Samsung's keys are plain Settings.System entries; absent until used
        assertFalse(b.readable(Key.TAP))
    }

    @Test fun firstUseIsAndroidWhenReadableElseTheDefault() {
        val s = Mem()
        val b = book(s, hashMapOf("tap_to_click_enabled" to "0", "pointer_speed" to "4"))
        assertEquals(TouchpadSettings.ANDROID, b.choice(Key.TAP))
        assertEquals(TouchpadSettings.ANDROID, b.choice(Key.SPEED))
        assertEquals("on", b.choice(Key.DRAG))
        assertEquals("on", b.choice(Key.NATURAL))
        assertTrue("nothing is stored by a read", s.m.isEmpty())
        assertEquals(Pad(tap = false, drag = true, natural = true, speed = TouchpadSettings.speedOf(4)), b.effective())
    }

    @Test fun androidValuesFollowTheirKeys() {
        val a = hashMapOf("tap_to_click_enabled" to "1", "pointer_speed" to "-3")
        val b = book(Mem(), a)
        assertTrue(b.effective().tap)
        assertEquals(TouchpadSettings.speedOf(-3), b.effective().speed, 0.001f)
        a["tap_to_click_enabled"] = "0"
        assertFalse(b.effective().tap)
    }

    @Test fun readableToUnreadableFallsToTheDefaultAndSaysSo() {
        val s = Mem()
        val a = hashMapOf("tap_to_click_enabled" to "0")
        val b = book(s, a)
        b.set(Key.TAP, TouchpadSettings.ANDROID) // chosen by hand: "Same as Android"
        assertFalse(b.effective().tap)
        a.remove("tap_to_click_enabled")
        val row = b.row(Key.TAP)
        assertEquals(TouchpadSettings.ANDROID, row.choice)
        assertTrue(row.lost)
        assertTrue("the default (tap on) stands in", b.effective().tap)
    }

    @Test fun aHandChosenValueSurvivesTheKeyBecomingReadable() {
        val s = Mem()
        val a = HashMap<String, String>()
        val b = book(s, a)
        b.set(Key.TAP, "off")
        a["tap_to_click_enabled"] = "1"
        assertEquals("off", b.choice(Key.TAP))
        assertFalse(b.effective().tap)
    }

    @Test fun anExplicitSpeedIsUsed() {
        val b = book(Mem(), HashMap())
        b.set(Key.SPEED, "2.5")
        assertEquals(2.5f, b.effective().speed, 0f)
        b.set(Key.SPEED, "junk")
        assertEquals(2.5f, b.effective().speed, 0f)
    }

    @Test fun anUnreadableKeysDefaultIsResolvedAtReadTimeNotWritten() {
        val s = Mem()
        val a = HashMap<String, String>()
        val b = book(s, a)
        assertEquals("on", b.choice(Key.DRAG))
        assertEquals("on", b.choice(Key.NATURAL))
        assertTrue("nothing stored by reading", s.m.isEmpty())
        // the key becomes readable later: it shows "Same as Android"
        a["tap_to_click_enabled"] = "0"; a["pointer_speed"] = "2"
        assertEquals(TouchpadSettings.ANDROID, b.choice(Key.TAP))
        assertEquals(TouchpadSettings.ANDROID, b.choice(Key.SPEED))
        assertTrue(s.m.isEmpty())
        assertFalse(b.effective().tap)
    }

    @Test fun onlyAHandChoiceIsStored() {
        val s = Mem()
        val b = book(s, hashMapOf("tap_to_click_enabled" to "1"))
        b.row(Key.TAP); b.effective()
        assertTrue(s.m.isEmpty())
        b.set(Key.TAP, "off")
        assertEquals(mapOf("pad_tap" to "off"), s.m)
    }

    @Test fun trackpadModesPointerSpeedIsNotThePadsSpeed() {
        // trackpad mode's pointer_speed (the "desktop" preferences key) is another setting; the pad's speed ignores it
        val s = Mem(); s.put("pointer_speed", "3")
        val b = book(s, HashMap())
        assertEquals(1f, b.effective().speed, 0f)
        b.set(Key.SPEED, "2")
        assertEquals(2f, b.effective().speed, 0f)
        assertEquals("3", s.m["pointer_speed"])
    }
}
