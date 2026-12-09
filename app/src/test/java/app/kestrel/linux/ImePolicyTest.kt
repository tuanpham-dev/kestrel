package app.kestrel.linux

import app.kestrel.linux.input.ImePolicy
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the pop-up setting decides. */
class ImePolicyTest {
    @Test fun aFieldOpensTheKeyboardOnlyWithThePopUpOn() {
        for (hw in listOf(false, true)) {
            assertTrue(ImePolicy.openOnField(true, hw))
            assertFalse(ImePolicy.openOnField(false, hw))
        }
    }

    @Test fun aFieldNoPressAskedForOpensNoKeyboard() {
        for (hw in listOf(false, true)) {
            assertTrue(ImePolicy.openOnField(true, hw, tapped = true))
            assertFalse(ImePolicy.openOnField(true, hw, tapped = false))
            assertFalse(ImePolicy.openOnField(false, hw, tapped = true))
        }
    }

    @Test fun thePcKeyboardOpensOnlyForARequestedFieldWithThePopUpOnAndNoHardwareKeyboard() {
        assertTrue(ImePolicy.openOnFieldPc(auto = true, hardwareKeyboard = false, tapped = true))
        assertFalse(ImePolicy.openOnFieldPc(auto = true, hardwareKeyboard = true, tapped = true))
        assertFalse(ImePolicy.openOnFieldPc(auto = false, hardwareKeyboard = false, tapped = true))
        assertFalse(ImePolicy.openOnFieldPc(auto = true, hardwareKeyboard = false, tapped = false))
    }

    @Test fun aFieldEndingClosesTheKeyboardOnlyWithThePopUpOnAndNotByHand() {
        assertTrue(ImePolicy.closeOnBlur(auto = true, byHand = false))
        assertFalse(ImePolicy.closeOnBlur(auto = true, byHand = true))
        assertFalse(ImePolicy.closeOnBlur(auto = false, byHand = true))
        // turning the switch off does not close a keyboard a field opened
        assertFalse(ImePolicy.closeOnBlur(auto = false, byHand = false))
    }

    @Test fun aTapReopensAHiddenKeyboardOnlyWithThePopUpOn() {
        assertTrue(ImePolicy.reopenOnTap(true))
        assertFalse(ImePolicy.reopenOnTap(false))
    }

    @Test fun turningThePopUpOnOpensForAnActiveFieldWithoutAHardwareKeyboard() {
        assertTrue(ImePolicy.openOnEnable(fieldActive = true, windowFocused = true, hardwareKeyboard = false))
        assertFalse(ImePolicy.openOnEnable(fieldActive = true, windowFocused = true, hardwareKeyboard = true))
        assertFalse(ImePolicy.openOnEnable(fieldActive = false, windowFocused = true, hardwareKeyboard = false))
        assertFalse(ImePolicy.openOnEnable(fieldActive = true, windowFocused = false, hardwareKeyboard = false))
    }

    @Test fun onlyAnInsetOver120dpIsAFullKeyboard() {
        assertTrue(ImePolicy.isFull(300 * 2, 2f))
        assertTrue(ImePolicy.isFull(241, 2f))
        assertFalse(ImePolicy.isFull(240, 2f))
        assertFalse(ImePolicy.isFull(40 * 2, 2f))   // the toolbar
        assertFalse(ImePolicy.isFull(0, 2f))
    }

    @Test fun aNestedWindowsProgramsFieldOpensNoKeyboardByItself() {
        assertFalse(ImePolicy.openForNestedField("supertux2.exe"))
        assertFalse(ImePolicy.openForNestedField("NPP.8.9.9.1.Installer.x64.EXE"))
        assertTrue(ImePolicy.openForNestedField("org.kde.kate"))
        assertTrue(ImePolicy.openForNestedField("desktop:plasma"))
        assertTrue(ImePolicy.openForNestedField(""))
        assertTrue(ImePolicy.openForNestedField(null))
    }

    @Test fun aNestedFieldsCaretIsThePressThatFocusedItOnlyWhenThatPressIsRecent() {
        assertTrue(ImePolicy.caretFromPress(0))
        assertTrue(ImePolicy.caretFromPress(ImePolicy.TAP_FOCUS_MS))
        assertFalse(ImePolicy.caretFromPress(ImePolicy.TAP_FOCUS_MS + 1))
        assertFalse(ImePolicy.caretFromPress(null))
        assertFalse(ImePolicy.caretFromPress(-5))
    }

    @Test fun aTrackpadFingersPressIsNoCaretAsItClicksWhereThePointerIs() {
        assertTrue(ImePolicy.caretFromPress(100, trackpadFinger = false))
        assertFalse(ImePolicy.caretFromPress(100, trackpadFinger = true))
        assertFalse(ImePolicy.caretFromPress(null, trackpadFinger = true))
    }

    @Test fun aBrowsersEmptyCaretLeavesThePressStandingIn() {
        assertTrue(ImePolicy.caretReported(32))
        assertTrue(ImePolicy.caretReported(1))
        assertFalse(ImePolicy.caretReported(0))
        assertFalse(ImePolicy.caretReported(-1))
    }
}
