package app.kestrel.linux

import app.kestrel.linux.input.PointerKeep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the pointer is captured, the drawn pointer's clamping, the Ctrl+Alt chord and the mouse speed. */
class PointerKeepTest {
    @Test fun captureTruthTable() {
        for (on in listOf(false, true)) for (desk in listOf(false, true)) for (focus in listOf(false, true)) for (lock in listOf(false, true)) {
            val want = lock || (on && desk && focus)
            assertEquals("on=$on desk=$desk focus=$focus lock=$lock", want, PointerKeep.wantCapture(on, desk, focus, lock))
        }
        // a few by name
        assertFalse(PointerKeep.wantCapture(true, false, true, false)) // per-app windows never
        assertFalse(PointerKeep.wantCapture(true, true, false, false)) // no focus: Android has its pointer back
        assertTrue(PointerKeep.wantCapture(false, false, false, true)) // a game's lock, as before
    }

    @Test fun aLinuxLockMakesItRelativeElseDrawn() {
        assertEquals(PointerKeep.Mode.RELATIVE, PointerKeep.mode(true))
        assertEquals(PointerKeep.Mode.DRAWN, PointerKeep.mode(false))
    }

    @Test fun thePointerStopsAtAllFourEdges() {
        val p = PointerKeep.Pos(100, 50)
        assertEquals(49.5f to 24.5f, p.move(0f, 0f, 1f))   // starts at the centre
        assertEquals(99f to 24.5f, p.move(500f, 0f, 1f))
        assertEquals(99f to 49f, p.move(0f, 500f, 1f))
        assertEquals(0f to 49f, p.move(-500f, 0f, 1f))
        assertEquals(0f to 0f, p.move(0f, -500f, 1f))      // the top edge: no way past it
    }

    @Test fun speedScalesTheMotionAndSeedingStartsWhereTheLastPointerWas() {
        val p = PointerKeep.Pos(1000, 1000)
        p.seed(100f, 200f)
        assertEquals(110f to 220f, p.move(5f, 10f, 2f))
        val q = PointerKeep.Pos(100, 100)
        q.seed(-1f, -1f) // none known: the centre
        assertEquals(59.5f to 49.5f, q.move(10f, 0f, 1f))
        q.seed(500f, 500f) // clamped
        assertEquals(99f to 99f, q.move(0f, 0f, 1f))
    }

    private fun chord(vararg steps: Pair<Int, Boolean>): List<Boolean> {
        val c = PointerKeep.CtrlAlt()
        return steps.map { c.key(it.first, it.second) }
    }
    private val lctrl = 29; private val rctrl = 97; private val lalt = 56; private val ralt = 100; private val t = 20

    @Test fun ctrlAltPressedAndReleasedAloneFires() {
        assertTrue(chord(lctrl to true, lalt to true, lctrl to false, lalt to false).last())
        // and only at the end
        assertEquals(listOf(false, false, false, true), chord(lctrl to true, lalt to true, lalt to false, lctrl to false))
    }

    @Test fun anyOtherKeyInBetweenCancelsIt() {
        assertFalse(chord(lctrl to true, lalt to true, t to true, t to false, lalt to false, lctrl to false).any { it })
        assertFalse(chord(t to true, lctrl to true, lalt to true, lalt to false, lctrl to false, t to false).any { it })
    }

    @Test fun eitherCtrlWithEitherAltCounts() {
        assertTrue(chord(rctrl to true, lalt to true, rctrl to false, lalt to false).last())
        assertTrue(chord(lctrl to true, ralt to true, ralt to false, lctrl to false).last())
        assertTrue(chord(rctrl to true, ralt to true, ralt to false, rctrl to false).last())
    }

    @Test fun altAloneOrCtrlAloneDoesNothing() {
        assertFalse(chord(lalt to true, lalt to false).any { it })
        assertFalse(chord(lctrl to true, lctrl to false).any { it })
    }

    @Test fun aLoneChordAfterCtrlAltTWorksAgain() {
        val c = PointerKeep.CtrlAlt()
        listOf(lctrl to true, lalt to true, t to true, t to false, lalt to false, lctrl to false).forEach { assertFalse(c.key(it.first, it.second)) }
        assertFalse(c.key(lctrl, true)); assertFalse(c.key(lalt, true)); assertFalse(c.key(lalt, false))
        assertTrue(c.key(lctrl, false))
    }

    @Test fun focusLostForgetsAHalfSeenChord() {
        val c = PointerKeep.CtrlAlt()
        c.key(lctrl, true); c.key(lalt, true); c.reset()
        assertFalse(c.key(lctrl, true)); assertFalse(c.key(lctrl, false))
    }

    /** The gain after 100 ms of steady movement at [speed] counts per second, a sample every 8 ms. */
    private fun steady(speed: Float, sdk: Int, step: Int = 0): Float {
        val g = PointerKeep.MouseGain()
        var last = 0f
        for (i in 0..12) last = g.gain(speed * 0.008f, 0f, 1000L + i * 8, step, sdk)
        return last
    }

    @Test fun capturedMouseIsAcceleratedAsAndroidDoesUpTo15() {
        assertEquals(1f, steady(400f, 35), 0.01f)
        assertEquals(2f, steady(1750f, 35), 0.01f)
        assertEquals(3f, steady(5000f, 35), 0.01f)
        assertEquals(2f, steady(200f, 35, 4), 0.01f) // the speed step alone, below the acceleration
        assertEquals(6f, steady(5000f, 35, 4), 0.01f)
    }

    @Test fun capturedMouseFollowsAndroid16sCurve() {
        assertEquals(2.04f, steady(500f, 36), 0.01f)
        assertEquals(5.16f, steady(5000f, 36), 0.01f)
        assertEquals(2 * 5.16f, steady(5000f, 36, 7), 0.02f)
        assertEquals(2.25, PointerKeep.MouseGain.forSpeed(5000.0, 0, 36, accelerate = false), 0.001)
    }

    @Test fun aPauseEndsTheAcceleration() {
        val g = PointerKeep.MouseGain()
        assertEquals(1f, g.gain(40f, 0f, 1000, 0, 35), 0f) // no speed known yet
        assertTrue(g.gain(40f, 0f, 1008, 0, 35) > 2.9f)
        assertFalse(g.starts(1016))
        assertTrue(g.starts(1100))
        assertEquals(1f, g.gain(40f, 0f, 1100, 0, 35), 0f)
        // a burst of samples at one time gives no speed
        assertEquals(1f, g.gain(40f, 0f, 1101, 0, 35), 0f)
    }

    // ── Kestrel's own UI, an empty picture and the Ctrl+Alt chord ──

    @Test fun kestrelsOwnUiOverThePictureGivesTheMouseBackButNotAGamesLock() {
        assertFalse(PointerKeep.wantCapture(true, true, true, false, uiOver = true))
        assertTrue(PointerKeep.wantCapture(true, true, true, false, uiOver = false))
        assertTrue(PointerKeep.wantCapture(false, true, true, true, uiOver = true))
    }

    @Test fun seedingAPictureOfNoSizeDoesNotThrow() {
        val p = PointerKeep.Pos(0, 0)
        p.seed(10f, 10f)
        assertEquals(0f to 0f, p.move(5f, 5f, 1f))
    }

    @Test fun aPointerButtonOrWheelDuringCtrlAltMakesItNotAlone() {
        val c = PointerKeep.CtrlAlt()
        c.key(lctrl, true); c.key(lalt, true); c.pointerUsed()
        c.key(lalt, false)
        assertFalse(c.key(lctrl, false))
        // with no chord in progress it is nothing
        c.pointerUsed()
        c.key(lctrl, true); c.key(lalt, true); c.key(lalt, false)
        assertTrue(c.key(lctrl, false))
    }

    /** The capture lifecycle as the view runs it: capture is asked for while wanted and not held, released when no longer wanted. */
    private class Capture(var on: Boolean = false, var focus: Boolean = false, var lock: Boolean = false, var ui: Boolean = false) {
        var held = false
        val asks get() = log.count { it == "ask" }
        val log = ArrayList<String>()
        fun update() {
            val want = PointerKeep.wantCapture(on, true, focus, lock, ui)
            if (want && !held) { log += "ask"; held = true } else if (!want && held) { log += "release"; held = false }
        }
        /** Android took the pointer back by itself. */
        fun lost() { held = false }
    }

    @Test fun focusLostAndGainedAsksAgainOnlyWhileTheSettingIsOn() {
        val off = Capture(on = false)
        off.focus = true; off.update(); off.focus = false; off.update(); off.focus = true; off.update()
        assertEquals(0, off.asks)
        val on = Capture(on = true)
        on.focus = true; on.update(); assertTrue(on.held)
        on.focus = false; on.update(); assertFalse(on.held)
        on.focus = true; on.update(); assertTrue(on.held)
        assertEquals(2, on.asks)
    }

    @Test fun aLinuxLockTakesPrecedenceAndHandsBack() {
        val c = Capture(on = true, focus = true)
        c.update(); assertTrue(c.held); assertEquals(PointerKeep.Mode.DRAWN, PointerKeep.mode(c.lock))
        c.lock = true; c.update()
        // still held (no release in between), now relative
        assertTrue(c.held); assertEquals(PointerKeep.Mode.RELATIVE, PointerKeep.mode(c.lock)); assertEquals(1, c.asks)
        c.lock = false; c.update()
        assertTrue("the setting still holds it", c.held); assertEquals(PointerKeep.Mode.DRAWN, PointerKeep.mode(c.lock))
        // with the setting off a lock's end lets go
        c.on = false; c.lock = true; c.update(); c.lock = false; c.update()
        assertFalse(c.held)
    }

    @Test fun thePanelOrMenuOverThePictureReleasesAndClosingAsksAgain() {
        val c = Capture(on = true, focus = true)
        c.update(); c.ui = true; c.update(); assertFalse(c.held)
        c.ui = false; c.update(); assertTrue(c.held); assertEquals(2, c.asks)
        c.lost(); c.update(); assertEquals(3, c.asks)
    }
}
