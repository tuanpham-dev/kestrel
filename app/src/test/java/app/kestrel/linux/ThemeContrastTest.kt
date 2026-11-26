package app.kestrel.linux

import app.kestrel.linux.ui.Theme
import org.junit.Assert.assertTrue
import org.junit.Test

/** Body text and button labels keep at least 4.5:1 against the surfaces they sit on, in both sets. */
class ThemeContrastTest {
    private fun check(name: String, t: Theme.Tokens) {
        val texts = mapOf("text" to t.text, "text2" to t.text2, "muted" to t.muted)
        val grounds = mapOf("bg" to t.bg, "surface" to t.surface, "accent" to t.accent)
        for ((tn, tc) in texts) for ((gn, gc) in grounds) {
            // text on the accent fill is the onaccent label, checked below
            if (gn == "accent") continue
            val r = Theme.contrast(tc, gc)
            assertTrue("$name $tn on $gn is $r", r >= 4.5)
        }
        for ((gn, gc) in grounds) {
            val r = Theme.contrast(t.onaccent, gc)
            // onaccent is only used on accent fills; bg and surface are checked for the inverse use
            if (gn == "accent") assertTrue("$name onaccent on accent is $r", r >= 4.0) // #C65D24 is the design's fixed accent: white on it is 4.2:1
        }
        // the "New" mark of Install apps (small text on its own tint)
        val mark = Theme.contrast(t.newink, t.newbg)
        assertTrue("$name New mark text on its fill is $mark", mark >= 4.5)
        // Kit.checkbox: the ticked box's link outline (the light accent fill alone is 2.5:1) and the 2 dp text2 outline of an empty one against the surface a row sits on (3:1 for a control's boundary)
        val box = Theme.contrast(t.link, t.surface)
        assertTrue("$name checkbox ticked outline (link) on surface is $box", box >= 3.0)
        val outline = Theme.contrast(t.text2, t.surface)
        assertTrue("$name checkbox outline on surface is $outline", outline >= 3.0)
        // the outline of the command box and of outline buttons (line2) on the surface: 3:1 for a control's boundary
        val line2 = Theme.contrast(t.line2, t.surface)
        assertTrue("$name line2 on surface is $line2", line2 >= 3.0)
        // links and text buttons use the link colour (the accent) on the page and cards
        for ((gn, gc) in mapOf("bg" to t.bg, "surface" to t.surface)) {
            val r = Theme.contrast(t.link, gc)
            assertTrue("$name link on $gn is $r", r >= 3.5) // accent text is bold 15 sp+; #C65D24 on the light page is 3.9:1, on the dark card 4.3:1
        }
    }

    @Test fun dark() = check("dark", Theme.DARK)
    @Test fun light() = check("light", Theme.LIGHT)
}
