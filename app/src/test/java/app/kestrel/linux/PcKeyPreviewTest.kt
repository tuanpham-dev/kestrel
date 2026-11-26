package app.kestrel.linux

import app.kestrel.linux.input.PcLayouts
import app.kestrel.linux.input.PreviewRule
import app.kestrel.linux.input.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which keys show a key preview and where it goes. */
class PcKeyPreviewTest {
    private fun keys(l: app.kestrel.linux.input.PcLayout) = l.blocks.flatMap { it.rows.flatten() }.filter { it.role != Role.SPACER }
    private fun key(l: app.kestrel.linux.input.PcLayout, code: Int) = keys(l).first { it.code == code && it.role != Role.FN }

    @Test fun charactersPreview() {
        // Q, 5 and /
        for (code in listOf(16, 6, 53)) assertTrue("$code", PreviewRule.shows(key(PcLayouts.TABLET, code), fnOn = false, game = false))
        // every letter, digit and symbol of the tablet layout
        val chars = keys(PcLayouts.TABLET).filter { it.role == Role.KEY && PreviewRule.charCode(it.code) }
        assertEquals(47, chars.size)
        assertTrue(chars.all { PreviewRule.shows(it, fnOn = false, game = false) })
    }

    @Test fun specialKeysDoNot() {
        val none = listOf(PcLayouts.SPACE, PcLayouts.ENTER, PcLayouts.BACKSPACE, PcLayouts.TAB, PcLayouts.ESC, PcLayouts.UP, PcLayouts.LEFT,
            PcLayouts.SHIFT, PcLayouts.CTRL, PcLayouts.ALT, PcLayouts.SUPER, PcLayouts.CAPS, PcLayouts.DEL, PcLayouts.PRTSC, 59, 68, 87, 88)
        for (code in none) assertFalse("$code", PreviewRule.shows(key(PcLayouts.TABLET, code), fnOn = false, game = false))
        // Fn itself
        assertFalse(PreviewRule.shows(keys(PcLayouts.TABLET).first { it.role == Role.FN }, fnOn = false, game = false))
    }

    @Test fun fnLayerFollowsTheKeyItSends() {
        val phone = PcLayouts.PHONE
        // the phone's Fn layer: A is ';' and Shift is Caps, 1 is F1 and Q is F11; comma is '('
        assertTrue(PreviewRule.shows(key(phone, 30), fnOn = true, game = false))
        assertFalse(PreviewRule.shows(key(phone, 2), fnOn = true, game = false))
        assertFalse(PreviewRule.shows(key(phone, 16), fnOn = true, game = false))
        assertTrue(PreviewRule.shows(key(phone, 51), fnOn = true, game = false))
        // Q's own layer key '!' is on Fn + A row's 8th key: shifted 1
        val bang = keys(phone).first { it.fn?.code == 2 && it.fn.shift }
        assertTrue(PreviewRule.shows(bang, fnOn = true, game = false))
        // Home's Fn key is Ins: none either way
        assertFalse(PreviewRule.shows(key(phone, PcLayouts.HOME), fnOn = true, game = false))
    }

    @Test fun neverInTheGameLayout() {
        assertFalse(PreviewRule.shows(key(PcLayouts.TABLET, 16), fnOn = false, game = true))
    }

    private class R(a: FloatArray) {
        val left = a[0]; val top = a[1]; val right = a[2]; val bottom = a[3]
        fun width() = right - left
        fun height() = bottom - top
        fun centerX() = (left + right) / 2
    }

    @Test fun placedAboveTheKeyAndInsideTheWindow() {
        val d = 2f
        // a key in the middle: above it, centred, larger than it
        val r = R(PreviewRule.place(400f, 600f, 80f, 88f, 1600f, 1000f, d))
        assertTrue(r.bottom <= 600f)
        assertEquals(440f, r.centerX(), 0.5f)
        assertTrue(r.width() > 80f && r.height() > 88f)
        // a key at the top edge: beside it, inside the window
        val top = R(PreviewRule.place(10f, 0f, 80f, 88f, 1600f, 1000f, d))
        assertTrue(top.top >= 0f && top.left >= 90f)
        // at the top right corner: to its left
        val corner = R(PreviewRule.place(1510f, 0f, 80f, 88f, 1600f, 1000f, d))
        assertTrue(corner.right <= 1510f && corner.top >= 0f)
        // at the left edge, low: never left of the window
        val left = R(PreviewRule.place(0f, 600f, 40f, 88f, 1600f, 1000f, d))
        assertTrue(left.left >= 0f)
    }
}
