package app.kestrel.linux

import app.kestrel.linux.input.PcKeyboardPolicy
import app.kestrel.linux.input.PcKeyboardPolicy.Ctx
import app.kestrel.linux.input.PcKeyboardPolicy.S
import app.kestrel.linux.input.PcKeyboardPolicy.T
import app.kestrel.linux.input.PcPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The keyboard states table, one test per cell (rows by trigger, columns Hidden / Open auto / Open hand / Bubble). */
class PcKeyboardPolicyTest {
    private val c = Ctx(auto = true, hardwareKeyboard = false, solidFull = true)
    private fun n(s: S, t: T, ctx: Ctx = c) = PcKeyboardPolicy.next(s, t, ctx)

    // Text field tapped
    @Test fun tappedHidden() = assertEquals(S.OPEN_AUTO, n(S.HIDDEN, T.FIELD_TAPPED))
    @Test fun tappedOpenAuto() = assertEquals(S.OPEN_AUTO, n(S.OPEN_AUTO, T.FIELD_TAPPED))
    @Test fun tappedOpenHand() = assertEquals(S.OPEN_HAND, n(S.OPEN_HAND, T.FIELD_TAPPED))
    @Test fun tappedBubble() = assertEquals(S.BUBBLE, n(S.BUBBLE, T.FIELD_TAPPED))
    @Test fun tappedPopUpOffStaysHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.FIELD_TAPPED, c.copy(auto = false)))
    @Test fun tappedWithHardwareKeyboardStaysHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.FIELD_TAPPED, c.copy(hardwareKeyboard = true)))

    // That text field ends
    @Test fun endedHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.FIELD_ENDED))
    @Test fun endedOpenAuto() = assertEquals(S.HIDDEN, n(S.OPEN_AUTO, T.FIELD_ENDED))
    @Test fun endedOpenHand() = assertEquals(S.OPEN_HAND, n(S.OPEN_HAND, T.FIELD_ENDED))
    @Test fun endedBubble() = assertEquals(S.BUBBLE, n(S.BUBBLE, T.FIELD_ENDED))

    // Three-finger swipe up
    @Test fun swipeUpHidden() = assertEquals(S.OPEN_HAND, n(S.HIDDEN, T.SWIPE_UP))
    @Test fun swipeUpOpenAutoBecomesByHand() = assertEquals(S.OPEN_HAND, n(S.OPEN_AUTO, T.SWIPE_UP))
    @Test fun swipeUpOpenHand() = assertEquals(S.OPEN_HAND, n(S.OPEN_HAND, T.SWIPE_UP))
    @Test fun swipeUpBubble() = assertEquals(S.OPEN_HAND, n(S.BUBBLE, T.SWIPE_UP))

    // Three-finger swipe down, or the Keyboard item (open: hides; hidden: the item opens by hand, which the caller maps to SWIPE_UP)
    @Test fun swipeDownHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.SWIPE_DOWN))
    @Test fun swipeDownOpenAuto() = assertEquals(S.HIDDEN, n(S.OPEN_AUTO, T.SWIPE_DOWN))
    @Test fun swipeDownOpenHand() = assertEquals(S.HIDDEN, n(S.OPEN_HAND, T.SWIPE_DOWN))
    @Test fun swipeDownBubbleRemovesIt() = assertEquals(S.HIDDEN, n(S.BUBBLE, T.SWIPE_DOWN))

    // Strip: Bubble
    @Test fun stripBubbleHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.STRIP_BUBBLE))
    @Test fun stripBubbleOpenAuto() = assertEquals(S.BUBBLE, n(S.OPEN_AUTO, T.STRIP_BUBBLE))
    @Test fun stripBubbleOpenHand() = assertEquals(S.BUBBLE, n(S.OPEN_HAND, T.STRIP_BUBBLE))
    @Test fun stripBubbleBubble() = assertEquals(S.BUBBLE, n(S.BUBBLE, T.STRIP_BUBBLE))

    // Tap on the bubble
    @Test fun bubbleTapHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.BUBBLE_TAP))
    @Test fun bubbleTapOpenAuto() = assertEquals(S.OPEN_AUTO, n(S.OPEN_AUTO, T.BUBBLE_TAP))
    @Test fun bubbleTapOpenHand() = assertEquals(S.OPEN_HAND, n(S.OPEN_HAND, T.BUBBLE_TAP))
    @Test fun bubbleTapBubbleOpensByHand() = assertEquals(S.OPEN_HAND, n(S.BUBBLE, T.BUBBLE_TAP))

    // Strip: Hide
    @Test fun stripHideHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.STRIP_HIDE))
    @Test fun stripHideOpenAuto() = assertEquals(S.HIDDEN, n(S.OPEN_AUTO, T.STRIP_HIDE))
    @Test fun stripHideOpenHand() = assertEquals(S.HIDDEN, n(S.OPEN_HAND, T.STRIP_HIDE))
    @Test fun stripHideBubble() = assertEquals(S.BUBBLE, n(S.BUBBLE, T.STRIP_HIDE))

    // Back (solid, Full layout)
    @Test fun backSolidHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.BACK))
    @Test fun backSolidOpenAuto() = assertEquals(S.HIDDEN, n(S.OPEN_AUTO, T.BACK))
    @Test fun backSolidOpenHand() = assertEquals(S.HIDDEN, n(S.OPEN_HAND, T.BACK))
    @Test fun backSolidBubble() = assertEquals(S.BUBBLE, n(S.BUBBLE, T.BACK))

    // Back (see-through or Game layout)
    private val pass = c.copy(solidFull = false)
    @Test fun backPassHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.BACK, pass))
    @Test fun backPassOpenAuto() = assertEquals(S.OPEN_AUTO, n(S.OPEN_AUTO, T.BACK, pass))
    @Test fun backPassOpenHand() = assertEquals(S.OPEN_HAND, n(S.OPEN_HAND, T.BACK, pass))
    @Test fun backPassBubble() = assertEquals(S.BUBBLE, n(S.BUBBLE, T.BACK, pass))

    // The Keyboard item of the quick menu
    @Test fun itemHidden() = assertEquals(S.OPEN_HAND, n(S.HIDDEN, T.KEYBOARD_ITEM))
    @Test fun itemOpenAuto() = assertEquals(S.HIDDEN, n(S.OPEN_AUTO, T.KEYBOARD_ITEM))
    @Test fun itemOpenHand() = assertEquals(S.HIDDEN, n(S.OPEN_HAND, T.KEYBOARD_ITEM))
    @Test fun itemBubble() = assertEquals(S.HIDDEN, n(S.BUBBLE, T.KEYBOARD_ITEM))

    @Test fun backClosesFullKeyboardsInPortraitAndLandscapeOnly() {
        assertTrue(PcKeyboardPolicy.fullKeyboard(false, "phone"))
        assertTrue(PcKeyboardPolicy.fullKeyboard(false, PcKeyboardPolicy.PHONE_LAND_ID))
        assertTrue(PcKeyboardPolicy.fullKeyboard(false, "tablet"))
        assertFalse(PcKeyboardPolicy.fullKeyboard(true, "phone"))
        assertFalse(PcKeyboardPolicy.fullKeyboard(false, PcKeyboardPolicy.GAME_ID))
        val land = c.copy(solidFull = PcKeyboardPolicy.fullKeyboard(false, PcKeyboardPolicy.PHONE_LAND_ID))
        assertTrue(PcKeyboardPolicy.backTakes(S.OPEN_HAND, land))
        assertEquals(S.HIDDEN, n(S.OPEN_AUTO, T.BACK, land))
        assertFalse(PcKeyboardPolicy.backTakes(S.BUBBLE, land))
    }

    @Test fun backTakesOnlyWhenSolidAndOpen() {
        for (s in S.values()) {
            assertEquals(s == S.OPEN_AUTO || s == S.OPEN_HAND, PcKeyboardPolicy.backTakes(s, c))
            assertFalse(PcKeyboardPolicy.backTakes(s, pass))
        }
    }

    // Kestrel or the system restarts, and the keyboard setting changes
    @Test fun restartAlwaysHides() { for (s in S.values()) assertEquals(S.HIDDEN, n(s, T.RESTART)) }
    @Test fun focusToOtherWindowHidesEveryState() { for (s in S.values()) assertEquals(S.HIDDEN, n(s, T.FOCUS_TO_OTHER_WINDOW)) }
    @Test fun focusToOtherWindowOpenAuto() = assertEquals(S.HIDDEN, n(S.OPEN_AUTO, T.FOCUS_TO_OTHER_WINDOW))
    @Test fun focusToOtherWindowOpenHand() = assertEquals(S.HIDDEN, n(S.OPEN_HAND, T.FOCUS_TO_OTHER_WINDOW))
    @Test fun focusToOtherWindowBubble() = assertEquals(S.HIDDEN, n(S.BUBBLE, T.FOCUS_TO_OTHER_WINDOW))
    @Test fun focusToOtherWindowHidden() = assertEquals(S.HIDDEN, n(S.HIDDEN, T.FOCUS_TO_OTHER_WINDOW))
    @Test fun kindChangedAlwaysHides() { for (s in S.values()) assertEquals(S.HIDDEN, n(s, T.KIND_CHANGED)) }

    @Test fun passThroughOnlyForSeeGameAndPhoneLandscape() {
        assertTrue(PcKeyboardPolicy.passThrough(true, "full"))
        assertTrue(PcKeyboardPolicy.passThrough(false, PcKeyboardPolicy.GAME_ID))
        assertTrue(PcKeyboardPolicy.passThrough(false, PcKeyboardPolicy.PHONE_LAND_ID))
        for (id in listOf("tablet", "tablet_nav", "tablet_split", "phone")) assertFalse(id, PcKeyboardPolicy.passThrough(false, id))
    }

    @Test fun prefsDefaultsAndBubbleParsing() {
        assertFalse(PcPrefs.isPc(null as String?))
        assertFalse(PcPrefs.isPc("android"))
        assertTrue(PcPrefs.isPc("pc"))
        assertEquals(0.92f to 0.5f, PcPrefs.parseBubble(null))
        assertEquals(0.1f to 0.25f, PcPrefs.parseBubble("0.1,0.25"))
        assertEquals(0.92f to 0.5f, PcPrefs.parseBubble("junk"))
        assertEquals(0.92f to 0.5f, PcPrefs.parseBubble("1.5,0.2"))
    }
}
