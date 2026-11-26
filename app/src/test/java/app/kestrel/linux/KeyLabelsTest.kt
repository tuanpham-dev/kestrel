package app.kestrel.linux

import app.kestrel.linux.input.KeyLabels
import app.kestrel.linux.input.PcLayouts
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

class KeyLabelsTest {
    private val us = "layout us level3=0\n16\tq\tQ\t\t\n2\t1\t!\t\t\n"
    private val de = "layout de level3=100\n21\tz\tZ\t←\t¥\n16\tq\tQ\t@\tΩ\n2\t1\t!\t\t\n"

    @After fun reset() = KeyLabels.load(null)

    @Test fun us_letters_and_digits() {
        KeyLabels.load(us)
        assertEquals("q", KeyLabels.label(16, false, false, false))
        assertEquals("Q", KeyLabels.label(16, true, false, false))
        assertEquals("1", KeyLabels.label(2, false, false, false))
        assertEquals("!", KeyLabels.label(2, true, false, false))
        assertEquals(0, KeyLabels.level3Code)
    }

    @Test fun caps_flips_letters_only() {
        KeyLabels.load(us)
        assertEquals("Q", KeyLabels.label(16, false, true, false))
        assertEquals("q", KeyLabels.label(16, true, true, false))
        assertEquals("1", KeyLabels.label(2, false, true, false))
    }

    @Test fun de_layout() {
        KeyLabels.load(de)
        assertEquals("z", KeyLabels.label(21, false, false, false))
        assertEquals("@", KeyLabels.label(16, false, false, true))
        assertEquals("Ω", KeyLabels.label(16, true, false, true))
        // level 3 of a key without one falls back to the lower level
        assertEquals("1", KeyLabels.label(2, false, false, true))
        assertEquals(100, KeyLabels.level3Code)
        assertEquals("AltGr", KeyLabels.label(100, false, false, false))
        assertEquals("AltGr", KeyLabels.spoken(100))
    }

    @Test fun right_alt_without_level3() {
        KeyLabels.load(us)
        assertEquals("Alt", KeyLabels.label(100, false, false, false))
        assertEquals("Right Alt", KeyLabels.spoken(100))
    }

    @Test fun empty_input_uses_builtin_us() {
        for (t in listOf(null, "", "garbage")) {
            KeyLabels.load(de)
            KeyLabels.load(t)
            assertEquals("q", KeyLabels.label(16, false, false, false))
            assertEquals("Q", KeyLabels.label(16, true, false, false))
            assertEquals("Q", KeyLabels.label(16, false, true, false))
            assertEquals(0, KeyLabels.level3Code)
        }
    }

    @Test fun fixed_names() {
        assertEquals("Esc", KeyLabels.label(1, false, false, false))
        assertEquals("Escape", KeyLabels.spoken(1))
        assertEquals("⌫", KeyLabels.label(14, false, false, false))
        assertEquals("Backspace", KeyLabels.spoken(14))
        assertEquals("PgDn", KeyLabels.label(109, false, false, false))
        assertEquals("Page Down", KeyLabels.spoken(109))
        assertEquals("F1", KeyLabels.label(59, false, false, false))
        assertEquals("F10", KeyLabels.label(68, false, false, false))
        assertEquals("F11", KeyLabels.label(87, false, false, false))
        assertEquals("F12", KeyLabels.spoken(88))
        assertEquals("Caps", KeyLabels.label(58, false, false, false))
        assertEquals("Caps Lock", KeyLabels.spoken(58))
        assertEquals("Print Screen", KeyLabels.spoken(99))
        assertEquals("Space", KeyLabels.label(57, false, false, false))
        assertEquals("Fn", KeyLabels.label(0, false, false, false))
    }

    /** The Fn layer's symbols in order, through the layouts' own Fn keys. */
    @Test fun fn_symbols_of_r34() {
        val fns = listOf(
            "\\", "_", "Ins", "Del", "PrtSc", "Super",
            "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10",
            "F11", "F12", "`", "=", "[", "]", "{", "}", "|", "~",
            ";", ":", "'", "\"", "<", ">", "?", "!", "@",
            "Caps", "#", "$", "%", "^", "&", "*", "+", "(", ")",
        )
        val layout = PcLayouts.PHONE
        val got = layout.blocks.flatMap { it.rows }.flatten().mapNotNull { k -> k.fn }
            .map { KeyLabels.label(it.code, it.shift, false, false) }
        assertEquals(fns, got.take(fns.size))
    }

    @Test fun space_keeps_its_name_when_the_layout_lists_it() {
        KeyLabels.load("layout us level3=0\n57\t \t \t\t\n")
        assertEquals("Space", KeyLabels.label(57, false, false, false))
        assertEquals("Space", KeyLabels.label(57, true, false, false))
    }
}
