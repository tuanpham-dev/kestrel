package app.kestrel.linux

import app.kestrel.linux.input.PcGeometry
import app.kestrel.linux.input.PcLayouts
import app.kestrel.linux.input.PcPrefs
import app.kestrel.linux.input.PcResize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The keyboard's resize handle: limits, clamping, the saved text per orientation and Settings' preset choice. */
class PcResizeTest {
    private val eps = 0.01f
    // the strip's heights: tablet 6 + 36 + 6, phone 5 + 36 + 5
    private val tabletStrip = 48f
    private val phoneStrip = 46f

    @Test fun minIsSmall() {
        assertEquals(42f, PcResize.limits(PcLayouts.TABLET, 1280f, tabletStrip).start, eps)
        assertEquals(38f, PcResize.limits(PcLayouts.PHONE, 800f, phoneStrip).start, eps)
        assertEquals(38f, PcResize.clamp(10f, PcResize.limits(PcLayouts.PHONE, 800f, phoneStrip)), eps)
    }

    @Test fun maxIsHalfTheWindowWhenThatIsAboveLarge() {
        // tablet Full, 6 rows: 12 dp padding and 5 gaps of 6 dp; a 1280 dp tall window leaves 640 dp for strip and keys
        val r = PcResize.limits(PcLayouts.TABLET, 1280f, tabletStrip)
        assertEquals((640f - 48f - 12f - 30f) / 6f, r.endInclusive, eps)
        // the whole keyboard at the max is exactly half the window
        assertEquals(640f, tabletStrip + PcGeometry.heightDp(PcLayouts.TABLET, r.endInclusive), eps)
        assertEquals(r.endInclusive, PcResize.clamp(500f, r), eps)
        // phone portrait, 7 rows of 4 dp gaps: 900 dp tall gives (450 - 46 - 12 - 24) / 7, above Large's 50
        val p = PcResize.limits(PcLayouts.PHONE, 900f, phoneStrip)
        assertEquals((450f - 46f - 12f - 24f) / 7f, p.endInclusive, eps)
    }

    @Test fun maxIsAtLeastLarge() {
        // tablet landscape, 800 dp: half the window would stop at 51.7, between Medium and Large; Large is reachable
        assertEquals(58f, PcResize.limits(PcLayouts.TABLET, 800f, tabletStrip).endInclusive, eps)
        assertEquals(58f, PcResize.clamp(70f, PcResize.limits(PcLayouts.TABLET, 800f, tabletStrip)), eps)
        // phone portrait, 640 dp: half would give 39.7; Large is 50
        assertEquals(50f, PcResize.limits(PcLayouts.PHONE, 640f, phoneStrip).endInclusive, eps)
    }

    @Test fun thePictureKeeps160Dp() {
        // tablet, 580 dp: Large (58) would leave too little above; the picture keeps 160 dp, so rows stop at 55
        val r = PcResize.limits(PcLayouts.TABLET, 580f, tabletStrip)
        assertEquals(55f, r.endInclusive, eps)
        assertEquals(160f, 580f - tabletStrip - PcGeometry.heightDp(PcLayouts.TABLET, r.endInclusive), eps)
        // so short a window has no room above Small: Small wins
        val low = PcResize.limits(PcLayouts.TABLET, 300f, tabletStrip)
        assertEquals(42f, low.start, eps)
        assertEquals(42f, low.endInclusive, eps)
    }

    @Test fun tooShortAWindowStaysAtSmall() {
        // a solid layout 380 dp tall: Small already leaves less than 160 dp above, so the range is Small alone
        val r = PcResize.limits(PcLayouts.PHONE, 380f, phoneStrip)
        assertEquals(38f, r.start, eps)
        assertEquals(38f, r.endInclusive, eps)
        assertEquals(38f, PcResize.clamp(50f, r), eps)
        assertNull(PcResize.step(PcLayouts.PHONE, 38f, up = true, range = r))
    }

    @Test fun overThePictureSkipsThe160DpRule() {
        // phone landscape is drawn over the picture: the same 380 dp window reaches Large
        val r = PcResize.limits(PcLayouts.PHONE_LAND, 380f, phoneStrip, overPicture = true)
        assertEquals(38f, r.start, eps)
        assertEquals(50f, r.endInclusive, eps)
        assertEquals(50f, PcResize.step(PcLayouts.PHONE_LAND, 44f, up = true, range = r)!!, eps)
        // without the exemption it would be Small only
        assertEquals(38f, PcResize.limits(PcLayouts.PHONE_LAND, 380f, phoneStrip).endInclusive, eps)
        // half the window still applies when it is above Large (a tall overlay window)
        assertEquals((500f - 46f - 32f) / 6f, PcResize.limits(PcLayouts.PHONE_LAND, 1000f, phoneStrip, overPicture = true).endInclusive, eps)
    }

    @Test fun orientationKeys() {
        assertEquals(PcPrefs.HEIGHT_L, PcResize.key(landscape = true))
        assertEquals(PcPrefs.HEIGHT_P, PcResize.key(landscape = false))
        assertTrue(PcPrefs.HEIGHT_L != PcPrefs.HEIGHT_P && PcPrefs.HEIGHT_L != PcPrefs.HEIGHT)
    }

    @Test fun savedTextAndItsMeaning() {
        // nothing per orientation: the global preset (saves from before the handle)
        assertEquals("l", PcResize.effective(null, "l"))
        assertEquals("m", PcResize.effective(null, null))
        assertEquals("m", PcResize.effective("junk", "x"))
        assertEquals("47.5", PcResize.effective("47.5", "s"))
        assertEquals("s", PcResize.effective("s", "l"))
        assertNull(PcResize.custom("m"))
        assertNull(PcResize.custom("-3"))
        assertNull(PcResize.custom("NaN"))
        assertEquals(47.5f, PcResize.custom("47.5")!!, eps)
        assertEquals(58f, PcResize.rowDp(PcLayouts.TABLET, "l"), eps)
        assertEquals(44f, PcResize.rowDp(PcLayouts.PHONE, "m"), eps)
        assertEquals(47.5f, PcResize.rowDp(PcLayouts.PHONE, "47.5"), eps)
    }

    @Test fun presetToCustomAndBack() {
        // a dragged height on a preset's row (within half a dp) is saved as the preset
        assertEquals("m", PcResize.toSaved(PcLayouts.TABLET, 50.2f))
        assertEquals("s", PcResize.toSaved(PcLayouts.PHONE, 38f))
        assertEquals("l", PcResize.toSaved(PcLayouts.PHONE, 49.7f))
        assertEquals("47.3", PcResize.toSaved(PcLayouts.TABLET, 47.26f))
        // Settings: one preset in both orientations selects it; a custom height or two different ones select none
        assertEquals(1, PcResize.settingsIndex(null, null, "m"))
        assertEquals(2, PcResize.settingsIndex("l", "l", "s"))
        assertEquals(0, PcResize.settingsIndex("s", null, "s"))
        assertEquals(-1, PcResize.settingsIndex("47.3", "m", "m"))
        assertEquals(-1, PcResize.settingsIndex("m", "l", "m"))
    }

    @Test fun dragFollowsTheTopEdge() {
        // up by 60 dp on a 6-row layout: each row 10 dp taller, so the keys grow by 60 dp
        val r = PcResize.dragged(PcLayouts.TABLET, 50f, -60f)
        assertEquals(60f, r, eps)
        assertEquals(60f, PcGeometry.heightDp(PcLayouts.TABLET, r) - PcGeometry.heightDp(PcLayouts.TABLET, 50f), eps)
        assertEquals(40f, PcResize.dragged(PcLayouts.PHONE, 44f, 28f), eps)
    }

    @Test fun rowsScaleTogether() {
        val d = 2f
        val keys = PcGeometry.rectsForRow(PcLayouts.TABLET, 2000, d, 55f)
        assertTrue(keys.all { Math.abs(it.h - 55f * d) < eps })
        assertEquals(PcGeometry.height(PcLayouts.TABLET, d, "m"), PcGeometry.heightForRow(PcLayouts.TABLET, d, 50f))
        assertEquals(PcGeometry.rects(PcLayouts.PHONE, 800, d, "l"), PcGeometry.rectsForRow(PcLayouts.PHONE, 800, d, 50f))
    }

    @Test fun accessibilityStepsThroughPresets() {
        val r = PcResize.limits(PcLayouts.TABLET, 1280f, tabletStrip)
        assertEquals(50f, PcResize.step(PcLayouts.TABLET, 42f, true, r)!!, eps)
        assertEquals(58f, PcResize.step(PcLayouts.TABLET, 50f, true, r)!!, eps)
        // past Large: to the max, then nothing
        assertEquals(r.endInclusive, PcResize.step(PcLayouts.TABLET, 58f, true, r)!!, eps)
        assertNull(PcResize.step(PcLayouts.TABLET, r.endInclusive, true, r))
        // a custom height steps to the next preset either way
        assertEquals(50f, PcResize.step(PcLayouts.TABLET, 47f, true, r)!!, eps)
        assertEquals(42f, PcResize.step(PcLayouts.TABLET, 47f, false, r)!!, eps)
        assertNull(PcResize.step(PcLayouts.TABLET, 42f, false, r))
        // where the picture rule caps rows below Large, a step up from Medium stops at that cap
        val short = PcResize.limits(PcLayouts.TABLET, 580f, tabletStrip)
        assertEquals(55f, PcResize.step(PcLayouts.TABLET, 50f, true, short)!!, eps)
        assertNull(PcResize.step(PcLayouts.TABLET, 55f, true, short))
        // tablet landscape, 800 dp: Medium steps to Large, which is the max
        val land = PcResize.limits(PcLayouts.TABLET, 800f, tabletStrip)
        assertEquals(58f, PcResize.step(PcLayouts.TABLET, 50f, true, land)!!, eps)
        assertNull(PcResize.step(PcLayouts.TABLET, 58f, true, land))
    }
}
