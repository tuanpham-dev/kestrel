package app.kestrel.linux

import app.kestrel.linux.input.StickyMods
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** The key row's modifier gestures: tap latches, a quick second tap or a long press locks, a tap on a locked key releases. */
class StickyModsTest {
    private val ctrl = 29
    private val shift = 42
    private val sent = mutableListOf<Pair<Int, Boolean>>()

    @Before fun setUp() { StickyMods.sender = { _, c, d -> sent += c to d } }
    @After fun tearDown() { StickyMods.releaseAll(); StickyMods.sender = { _, _, _ -> } ; StickyMods.listeners.clear() }

    @Test fun oneTapLatches() {
        StickyMods.tap(ctrl, 0, 1000)
        assertEquals(1, StickyMods.state(ctrl))
        assertEquals(listOf(ctrl to true), sent)
    }

    @Test fun nextKeyReleasesALatch() {
        StickyMods.tap(ctrl, 0, 1000)
        StickyMods.afterKey()
        assertEquals(0, StickyMods.state(ctrl))
        assertEquals(listOf(ctrl to true, ctrl to false), sent)
    }

    @Test fun quickSecondTapLocks() {
        StickyMods.tap(ctrl, 0, 1000)
        StickyMods.tap(ctrl, 0, 1000 + StickyMods.DOUBLE_MS)
        assertEquals(2, StickyMods.state(ctrl))
        // held once, not pressed again
        assertEquals(listOf(ctrl to true), sent)
        StickyMods.afterKey()
        assertEquals(2, StickyMods.state(ctrl))
    }

    @Test fun slowSecondTapReleases() {
        StickyMods.tap(ctrl, 0, 1000)
        StickyMods.tap(ctrl, 0, 1000 + StickyMods.DOUBLE_MS + 1)
        assertEquals(0, StickyMods.state(ctrl))
        assertEquals(listOf(ctrl to true, ctrl to false), sent)
    }

    @Test fun tapOnLockedReleases() {
        StickyMods.tap(ctrl, 0, 1000)
        StickyMods.tap(ctrl, 0, 1100)
        StickyMods.tap(ctrl, 0, 1150)
        assertEquals(0, StickyMods.state(ctrl))
        assertEquals(listOf(ctrl to true, ctrl to false), sent)
    }

    @Test fun longPressLocksFromOffAndFromLatched() {
        StickyMods.lock(ctrl, 0)
        assertEquals(2, StickyMods.state(ctrl))
        StickyMods.tap(shift, 0, 5000)
        StickyMods.lock(shift, 0)
        assertEquals(2, StickyMods.state(shift))
        assertEquals(listOf(ctrl to true, shift to true), sent)
    }

    @Test fun aLatchTimedFromItsOwnTap() {
        StickyMods.tap(ctrl, 0, 1000)
        StickyMods.afterKey()
        // a new latch, long after the first: its second tap is measured from the new one
        StickyMods.tap(ctrl, 0, 9000)
        StickyMods.tap(ctrl, 0, 9100)
        assertEquals(2, StickyMods.state(ctrl))
    }

    // the PC keyboard's press and lift

    @Test fun pressGoesDownAtOnceAndAPlainLiftReleases() {
        StickyMods.press(shift, 0)
        assertEquals(listOf(shift to true), sent)
        assertEquals(true, StickyMods.down(shift))
        assertEquals(0, StickyMods.state(shift))
        assertEquals(true, StickyMods.any())
        StickyMods.lift(shift, 0, 3000, plain = true)
        assertEquals(listOf(shift to true, shift to false), sent)
        assertEquals(false, StickyMods.any())
    }

    @Test fun aTapLiftLatchesLocksAndReleases() {
        StickyMods.press(ctrl, 0); StickyMods.lift(ctrl, 0, 1000, plain = false)
        assertEquals(1, StickyMods.state(ctrl))
        StickyMods.press(ctrl, 0); StickyMods.lift(ctrl, 0, 1000 + StickyMods.DOUBLE_MS, plain = false)
        assertEquals(2, StickyMods.state(ctrl))
        StickyMods.press(ctrl, 0); StickyMods.lift(ctrl, 0, 5000, plain = false)
        assertEquals(0, StickyMods.state(ctrl))
        // down once, up once
        assertEquals(listOf(ctrl to true, ctrl to false), sent)
    }

    @Test fun aSlowSecondTapReleasesTheLatch() {
        StickyMods.press(ctrl, 0); StickyMods.lift(ctrl, 0, 1000, plain = false)
        StickyMods.press(ctrl, 0); StickyMods.lift(ctrl, 0, 2000, plain = false)
        assertEquals(0, StickyMods.state(ctrl))
        assertEquals(listOf(ctrl to true, ctrl to false), sent)
    }

    @Test fun aLatchedOrLockedOneChordedIsAPlainHold() {
        StickyMods.tap(ctrl, 0, 1000)
        StickyMods.press(ctrl, 0)
        StickyMods.lift(ctrl, 0, 1100, plain = true)
        assertEquals(0, StickyMods.state(ctrl))
        assertEquals(listOf(ctrl to true, ctrl to false), sent)
        sent.clear()
        StickyMods.lock(shift, 0)
        StickyMods.press(shift, 0)
        StickyMods.lift(shift, 0, 9000, plain = true)
        assertEquals(0, StickyMods.state(shift))
        assertEquals(listOf(shift to true, shift to false), sent)
    }

    @Test fun afterKeyLeavesAModifierAFingerIsOn() {
        StickyMods.tap(ctrl, 0, 1000)
        StickyMods.press(ctrl, 0)
        StickyMods.afterKey()
        assertEquals(1, StickyMods.state(ctrl))
        assertEquals(listOf(ctrl to true), sent)
    }

    @Test fun releaseAllReleasesAPressedOnlyModifier() {
        StickyMods.press(rightAlt, 0)
        StickyMods.releaseAll()
        assertEquals(listOf(rightAlt to true, rightAlt to false), sent)
        assertEquals(false, StickyMods.any())
    }

    @Test fun rightAltIsAModifier() {
        assertEquals(true, StickyMods.isModifier(100))
    }

    private val rightAlt = 100
}
