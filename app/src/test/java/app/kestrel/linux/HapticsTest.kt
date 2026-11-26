package app.kestrel.linux

import android.view.HapticFeedbackConstants
import app.kestrel.linux.input.Haptics
import app.kestrel.linux.input.Haptics.Kind
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** Each call site asks for the tick meant for it, once. */
class HapticsTest {
    private val got = mutableListOf<Kind>()

    @Before fun setUp() { got.clear(); Haptics.sink = { got += it } }
    @After fun tearDown() { Haptics.sink = null }

    @Test fun compositorTicksAreRightClickAndDragStart() {
        Haptics.tick(null, Haptics.fromCompositor(0))
        Haptics.tick(null, Haptics.fromCompositor(1))
        assertEquals(listOf(Kind.RIGHT_CLICK, Kind.DRAG_START), got)
    }

    /** The handle's listener (DesktopActivity.addMenuHandle) drives this tracker; so does the test. */
    private fun handleGesture(slop: Float, vararg moves: Float, lift: Boolean = true): Boolean {
        val finger = Haptics.Handle.Tracker(slop)
        finger.down(100f)
        for (y in moves) {
            val tick = finger.move(y)
            if (finger.dragging) tick?.let { Haptics.tick(null, it) }
        }
        if (!lift) return finger.dragging
        // the lift: a drag ends without a tick, a tap ticks
        val tick = finger.up()
        if (!finger.dragging) tick?.let { Haptics.tick(null, it) }
        return finger.dragging
    }

    @Test fun aTapOnTheHandleTicksOnce() {
        assertEquals(false, handleGesture(8f, 102f, 105f))
        assertEquals(listOf(Kind.HANDLE_TAP), got)
    }

    @Test fun aDragOfTheHandleTicksOnceWhenItPassesTheSlopAndNotOnLift() {
        assertEquals(true, handleGesture(8f, 102f, 105f, 109f, 120f, 140f))
        assertEquals(listOf(Kind.HANDLE_DRAG), got)
    }

    @Test fun aCancelledHandleTouchTicksNothing() {
        handleGesture(8f, 102f, lift = false)
        assertEquals(emptyList<Kind>(), got)
    }

    @Test fun theHandleFollowsTheFingerFromWhereItWentDown() {
        val finger = Haptics.Handle.Tracker(8f)
        finger.down(100f)
        assertEquals(40f, finger.offset(140f), 0f)
    }

    @Test fun keysUseTheKeyboardTapAndTheLockUsesLongPress() {
        assertEquals(HapticFeedbackConstants.KEYBOARD_TAP, Haptics.constant(Kind.KEY))
        assertEquals(HapticFeedbackConstants.LONG_PRESS, Haptics.constant(Kind.KEY_LOCK))
    }

    @Test fun gestureTicksMapToTheSpecsConstants() {
        assertEquals(HapticFeedbackConstants.LONG_PRESS, Haptics.constant(Kind.RIGHT_CLICK))
        for (k in listOf(Kind.DRAG_START, Kind.NAV, Kind.HANDLE_TAP, Kind.HANDLE_DRAG))
            assertEquals(HapticFeedbackConstants.CONTEXT_CLICK, Haptics.constant(k))
    }

    @Test fun theShellsTickFileIsTheNavTickAndNothingElseIs() {
        assertEquals(Kind.NAV, Haptics.tickFor("tick"))
        assertEquals(null, Haptics.tickFor("ime"))
        assertEquals(null, Haptics.tickFor(null))
    }

    @Test fun theThreeFingerHoldTicksOnceAndTheSwipesDoNot() {
        for (f in app.kestrel.linux.input.ThreeFinger.Fired.values()) Haptics.forThreeFinger(f)?.let { Haptics.tick(null, it) }
        assertEquals(listOf(Kind.NAV), got)
    }

    @Test fun theHoldTicksOnceAndAsksForThePanelAtTheFingers() {
        val tf = app.kestrel.linux.input.ThreeFinger
        val fx = tf.effects(app.kestrel.linux.input.ThreeFinger.Fired.MENU, 300f to 503f)
        assertEquals(listOf<app.kestrel.linux.input.ThreeFinger.Effect>(
            app.kestrel.linux.input.ThreeFinger.Effect.Tick(Kind.NAV),
            app.kestrel.linux.input.ThreeFinger.Effect.OpenPanel(300f, 503f),
        ), fx)
        assertEquals(listOf<app.kestrel.linux.input.ThreeFinger.Effect>(app.kestrel.linux.input.ThreeFinger.Effect.ShowKeyboard),
            tf.effects(app.kestrel.linux.input.ThreeFinger.Fired.SHOW, 0f to 0f))
        assertEquals(listOf<app.kestrel.linux.input.ThreeFinger.Effect>(app.kestrel.linux.input.ThreeFinger.Effect.HideKeyboard),
            tf.effects(app.kestrel.linux.input.ThreeFinger.Fired.HIDE, 0f to 0f))
    }
}
