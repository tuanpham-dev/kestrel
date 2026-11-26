package app.kestrel.linux

import app.kestrel.linux.input.GamePadView
import app.kestrel.linux.input.KeyLabels
import app.kestrel.linux.input.PadCards
import app.kestrel.linux.input.PcKeyboardView
import app.kestrel.linux.input.PcStrip
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The gamepad's spoken key names and the Edit strip's fit. */
class PadA11yNamesTest {
    @After fun reset() = KeyLabels.load(null)

    @Test fun spoken_letters_are_capitals_as_drawn() {
        KeyLabels.load("layout us level3=0\n34\tg\tG\t\t\n16\tq\tQ\t\t\n2\t1\t!\t\t\n")
        assertEquals("G", GamePadView.spokenKey(34))
        assertEquals("Q", GamePadView.spokenKey(16))
        assertEquals(GamePadView.keyName(34), GamePadView.spokenKey(34))
        // digits and named keys stay as they are
        assertEquals("1", GamePadView.spokenKey(2))
        assertEquals("Space", GamePadView.spokenKey(57))
        assertEquals("Control", GamePadView.spokenKey(29))
        assertEquals("F5", GamePadView.spokenKey(63))
    }

    @Test fun spoken_letters_of_another_layout_are_capitals() {
        KeyLabels.load("layout de level3=100\n21\tz\tZ\t←\t¥\n")
        assertEquals("Z", GamePadView.spokenKey(21))
        assertEquals("AltGr", GamePadView.spokenKey(100))
    }

    /** The name card's keyboard as the screen reader hears it: its own table, whatever the Linux key layout. */
    private fun nameSpoken(code: Int, shift: Boolean = false, shiftOn: Boolean = false) =
        PcKeyboardView.pickSpoken(code, PadCards.nameKeyLabel(code, shift), code == 42, shiftOn)

    @Test fun name_keyboard_speaks_its_own_table() {
        // a German layout: Linux would type z on key 21 and ß on key 12; the card types y and the hyphen
        KeyLabels.load("layout de level3=100\n21\tz\tZ\t←\t¥\n12\tß\t?\t\\\t\n")
        assertEquals("Y", nameSpoken(21))
        assertEquals("Y", nameSpoken(21, shift = true))
        assertEquals("Q", nameSpoken(16))
        assertEquals("M", nameSpoken(50))
        assertEquals("1", nameSpoken(2))
        assertEquals("0", nameSpoken(11))
        assertEquals("Hyphen", nameSpoken(12))
        assertEquals("Space", nameSpoken(57))
        assertEquals("Backspace", nameSpoken(14))
        // Shift from the card's own flag
        assertEquals("Shift, off", nameSpoken(42))
        assertEquals("Shift, on", nameSpoken(42, shift = true, shiftOn = true))
        // keys that type nothing are not read (left out of the tree)
        for (code in listOf(1, 15, 28, 29, 54, 56, 58, 103)) assertNull("$code", nameSpoken(code))
    }

    @Test fun edit_fit_counts_one_gap_per_pill_beside_the_name() {
        // name | Add | Undo | Reset all |  ...  | Done: the name, Add, Undo and Reset all each have the gap after them
        assertEquals(100 + 80 + 90 + 70 + 4 * 8, PcStrip.editFixed(listOf(100, 80, 90, 70), 8))
        // Reset all hidden: name, Add and Undo have gaps (3)
        assertEquals(100 + 80 + 70 + 3 * 8, PcStrip.editFixed(listOf(100, 80, 70), 8))
        assertEquals(0, PcStrip.editFixed(emptyList(), 8))
    }
}
