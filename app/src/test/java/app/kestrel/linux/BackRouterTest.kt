package app.kestrel.linux

import app.kestrel.linux.input.BackRouter
import app.kestrel.linux.input.BackRouter.Decision
import app.kestrel.linux.input.BackRouter.KeyBack
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Where Android's Back goes, without Android. */
class BackRouterTest {
    private fun d(linux: Boolean, menu: Boolean = false, bubble: Boolean = false, panel: Boolean = false, keyboard: Boolean = false) = BackRouter.decide(BackRouter.State(linux, menu, bubble, panel, keyboard))

    @Test fun linuxShowingSendsBackToLinux() = assertEquals(Decision.TO_LINUX, d(true))

    @Test fun anOpenMenuClosesFirst() {
        assertEquals(Decision.CLOSE_MENU, d(true, menu = true))
        assertEquals(Decision.CLOSE_MENU, d(true, menu = true, bubble = true))
    }

    @Test fun anOpenPanelClosesFirstOfAll() {
        assertEquals(Decision.CLOSE_PANEL, d(true, panel = true))
        assertEquals(Decision.CLOSE_PANEL, d(true, menu = true, panel = true))
        assertEquals(Decision.CLOSE_PANEL, d(true, menu = true, bubble = true, panel = true))
        assertEquals("not over a start, stop or failure card", Decision.ANDROID, d(false, panel = true))
    }

    @Test fun theBubbleClosesBeforeLinux() = assertEquals(Decision.CLOSE_BUBBLE, d(true, bubble = true))

    @Test fun theKeyboardClosesAfterThePanelMenuAndBubbleAndBeforeLinux() {
        assertEquals(Decision.CLOSE_KEYBOARD, d(true, keyboard = true))
        assertEquals(Decision.CLOSE_BUBBLE, d(true, bubble = true, keyboard = true))
        assertEquals(Decision.CLOSE_MENU, d(true, menu = true, keyboard = true))
        assertEquals(Decision.CLOSE_PANEL, d(true, menu = true, bubble = true, panel = true, keyboard = true))
        assertEquals("not over a start, stop or failure card", Decision.ANDROID, d(false, keyboard = true))
    }

    @Test fun startingStoppedFailureAndOtherScreensKeepAndroidsBack() {
        assertEquals(Decision.ANDROID, d(false))
        assertEquals(Decision.ANDROID, d(false, menu = true))
        assertEquals(Decision.ANDROID, d(false, bubble = true))
    }

    @Test fun aMouseBackIsSwallowed() = assertEquals(KeyBack.SWALLOW, BackRouter.fromKey(fromMouse = true, fromKeyboard = false, scanCode = 0))

    @Test fun aMouseBackWithAKeyboardSourceToo() = assertEquals(KeyBack.SWALLOW, BackRouter.fromKey(fromMouse = true, fromKeyboard = true, scanCode = 158))

    @Test fun aKeyboardBackWithAScanCodeStaysAKey() = assertEquals(KeyBack.KEY, BackRouter.fromKey(fromMouse = false, fromKeyboard = true, scanCode = 158))

    @Test fun aBackWithoutAScanCodeOrKeyboardIsAndroids() {
        assertEquals(KeyBack.ANDROID, BackRouter.fromKey(fromMouse = false, fromKeyboard = true, scanCode = 0))
        assertEquals(KeyBack.ANDROID, BackRouter.fromKey(fromMouse = false, fromKeyboard = false, scanCode = 0))
        assertEquals(KeyBack.ANDROID, BackRouter.fromKey(fromMouse = false, fromKeyboard = false, scanCode = 158))
    }

    @Test fun aBackWithin100MsOfTheSideButtonIsNotASecondBack() {
        assertTrue(BackRouter.afterSideButton(1000, 1000))
        assertTrue(BackRouter.afterSideButton(1100, 1000))
        assertFalse(BackRouter.afterSideButton(1101, 1000))
        assertFalse("never pressed", BackRouter.afterSideButton(50, 0))
        assertFalse("not from the future", BackRouter.afterSideButton(900, 1000))
    }

    @Test fun aCancelledReleaseDoesNotAct() {
        assertTrue(BackRouter.actsOn(isUp = true, canceled = false, nowMs = 5000, lastSideMs = 0))
        assertFalse(BackRouter.actsOn(isUp = true, canceled = true, nowMs = 5000, lastSideMs = 0))
        assertFalse("a press is not a release", BackRouter.actsOn(isUp = false, canceled = false, nowMs = 5000, lastSideMs = 0))
        assertFalse("right after the side button", BackRouter.actsOn(isUp = true, canceled = false, nowMs = 1050, lastSideMs = 1000))
    }
}
