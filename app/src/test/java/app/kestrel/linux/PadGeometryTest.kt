package app.kestrel.linux

import app.kestrel.linux.input.Action
import app.kestrel.linux.input.AddKind
import app.kestrel.linux.input.Assign
import app.kestrel.linux.input.Control
import app.kestrel.linux.input.GamePadLayout
import app.kestrel.linux.input.Geom
import app.kestrel.linux.input.GroupType
import app.kestrel.linux.input.Kind
import app.kestrel.linux.input.PadAnchor
import app.kestrel.linux.input.PadBox
import app.kestrel.linux.input.PadDoc
import app.kestrel.linux.input.PadDocs
import app.kestrel.linux.input.PadGeometry
import app.kestrel.linux.input.PadMove
import app.kestrel.linux.input.PadStore
import app.kestrel.linux.input.Shape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.min

/** A layout document on a frame. */
class PadGeometryTest {
    private class Frame(val w: Int, val h: Int, val tablet: Boolean) {
        val arr get() = GamePadLayout.arrangement(tablet, w, h)
        val short get() = min(w, h).toFloat()
        val strip get() = PadMove.stripBox(w, tablet)
        override fun toString() = "$w x $h ${if (tablet) "tablet" else "phone"}"
    }

    private val TABLET = Frame(1280, 800, true)
    private val TABLET_APP = Frame(731, 549, true)
    private val PHONE = Frame(915, 412, false)
    private val PORTRAIT = Frame(390, 844, false)
    private val FRAMES = listOf(TABLET, TABLET_APP, PHONE, PORTRAIT, Frame(1000, 600, true), Frame(412, 915, false))

    private fun gp() = PadDocs.gamepad("l1", "Gamepad")
    private fun laid(d: PadDoc, f: Frame) = PadGeometry.controls(d, f.w, f.h, f.tablet)
    private fun box(c: Control, f: Frame) = PadMove.rect(c, f.w, f.h)
    private fun byId(l: PadGeometry.Laid) = l.controls.associateBy { it.id }

    private fun assertBox(msg: String, a: PadBox, b: PadBox, tol: Float = 0.01f) {
        assertTrue("$msg: $a vs $b", abs(a.l - b.l) <= tol && abs(a.t - b.t) <= tol && abs(a.r - b.r) <= tol && abs(a.b - b.b) <= tol)
    }

    /** [id] placed with its centre at ([cx], [cy]) dp and, when given, its size (height in dp) and aspect. */
    private fun put(d: PadDoc, f: Frame, id: String, cx: Float, cy: Float, h: Float? = null, aspect: Float? = null, pitch: Float? = null) =
        PadDocs.setGeom(d, f.arr, id, Geom(cx / f.w, cy / f.h, h?.div(f.short), aspect, pitch))

    private fun assertNoOverlap(f: Frame, cs: List<Control>) {
        for (i in cs.indices) for (j in i + 1 until cs.size) {
            if (cs[i].kind == Kind.LOOK || cs[j].kind == Kind.LOOK) continue
            assertFalse("$f ${cs[i].id} overlaps ${cs[j].id}", box(cs[i], f).overlaps(box(cs[j], f)))
        }
    }

    private fun assertInside(f: Frame, cs: List<Control>, tol: Float = 0.5f) {
        for (c in cs) {
            val b = box(c, f)
            assertTrue("$f ${c.id} inside: $b", b.l >= -tol && b.t >= -tol && b.r <= f.w + tol && b.b <= f.h + tol)
        }
    }

    // --- the defaults stay

    @Test fun theGamepadDocumentGivesExactlyTodaysDefaultPlaces() {
        for (f in FRAMES) {
            val l = laid(gp(), f)
            assertEquals("$f", 0, l.notFitting)
            val base = GamePadLayout.defaults(f.arr, f.w, f.h).associateBy { it.id }
            assertEquals("$f", base.keys, l.controls.map { it.id }.toSet())
            for (c in l.controls) assertBox("$f ${c.id}", box(c, f), box(base.getValue(c.id), f), 1e-3f)
            assertInside(f, l.controls)
            assertNoOverlap(f, l.controls)
        }
    }

    // --- the move-to-fit rule on the frames measured on the devices; the Note10+'s tiny per-app windows (183 x 128,
    // 160 x 174 dp) are below the rule's 480 x 320 dp and not in it

    /** A measured frame: its size in pixels, the density (px per dp), and every `pad` line's box (x, y, w, h in frame pixels). */
    private class Measured(val name: String, val wPx: Int, val hPx: Int, val density: Float, val tablet: Boolean, val boxes: Map<String, IntArray>) {
        val wDp get() = Math.round(wPx / density)
        val hDp get() = Math.round(hPx / density)
    }

    private val MEASURED_FRAMES = listOf(
        Measured("Tablet, desktop window", 2960, 1848, 1.750f, true, mapOf(
            "l2" to intArrayOf(70, 133, 210, 91), "l1" to intArrayOf(70, 241, 210, 91), "r2" to intArrayOf(2679, 133, 210, 91), "r1" to intArrayOf(2679, 241, 210, 91),
            "stick" to intArrayOf(122, 1165, 350, 350), "dpad_up" to intArrayOf(612, 1515, 87, 87), "dpad_left" to intArrayOf(525, 1603, 87, 87), "dpad_right" to intArrayOf(700, 1603, 87, 87),
            "dpad_down" to intArrayOf(612, 1690, 87, 87), "y" to intArrayOf(2564, 1165, 126, 126), "x" to intArrayOf(2434, 1295, 126, 126), "b" to intArrayOf(2693, 1295, 126, 126),
            "a" to intArrayOf(2564, 1424, 126, 126), "look" to intArrayOf(1909, 367, 454, 350), "select" to intArrayOf(1311, 1729, 140, 77), "start" to intArrayOf(1508, 1729, 140, 77),
            "combo" to intArrayOf(2214, 1687, 168, 91),
        )),
        Measured("Tablet, per-app window", 1280, 960, 1.750f, true, mapOf(
            "l2" to intArrayOf(70, 132, 209, 90), "l1" to intArrayOf(70, 241, 209, 90), "r2" to intArrayOf(999, 132, 209, 90), "r1" to intArrayOf(999, 241, 209, 90),
            "stick" to intArrayOf(122, 339, 349, 349), "dpad_up" to intArrayOf(612, 627, 87, 87), "dpad_left" to intArrayOf(525, 715, 87, 87), "dpad_right" to intArrayOf(700, 715, 87, 87),
            "dpad_down" to intArrayOf(612, 802, 87, 87), "y" to intArrayOf(884, 339, 125, 125), "x" to intArrayOf(754, 468, 125, 125), "b" to intArrayOf(1013, 468, 125, 125),
            "a" to intArrayOf(884, 598, 125, 125), "look" to intArrayOf(493, 367, 190, 239), "select" to intArrayOf(457, 841, 139, 76), "start" to intArrayOf(717, 841, 139, 76),
            "combo" to intArrayOf(338, 736, 167, 90),
        )),
        Measured("Note10+ landscape, desktop window", 3040, 1440, 3.500f, false, mapOf(
            "l2" to intArrayOf(86, 259, 260, 154), "l1" to intArrayOf(86, 427, 260, 154), "r2" to intArrayOf(2692, 259, 260, 154), "r1" to intArrayOf(2692, 427, 260, 154),
            "stick" to intArrayOf(151, 595, 434, 434), "dpad_up" to intArrayOf(746, 951, 154, 154), "dpad_left" to intArrayOf(585, 1113, 154, 154), "dpad_right" to intArrayOf(907, 1113, 154, 154),
            "dpad_down" to intArrayOf(746, 1274, 154, 154), "y" to intArrayOf(2549, 595, 156, 156), "x" to intArrayOf(2386, 759, 156, 156), "b" to intArrayOf(2712, 759, 156, 156),
            "a" to intArrayOf(2549, 922, 156, 156), "look" to intArrayOf(1738, 456, 564, 434), "select" to intArrayOf(1311, 1233, 173, 154), "start" to intArrayOf(1554, 1233, 173, 154),
            "combo" to intArrayOf(2115, 1198, 208, 154),
        )),
        Measured("Note10+ portrait, desktop window", 1440, 3040, 3.500f, false, mapOf(
            "l2" to intArrayOf(77, 345, 288, 173), "l1" to intArrayOf(77, 547, 288, 173), "r2" to intArrayOf(1074, 345, 288, 173), "r1" to intArrayOf(1074, 547, 288, 173),
            "look" to intArrayOf(562, 1007, 721, 721), "dpad_up" to intArrayOf(267, 1581, 165, 165), "dpad_left" to intArrayOf(83, 1761, 165, 165), "dpad_right" to intArrayOf(452, 1761, 165, 165),
            "dpad_down" to intArrayOf(267, 1941, 165, 165), "stick" to intArrayOf(98, 2232, 505, 505), "y" to intArrayOf(969, 2024, 202, 202), "x" to intArrayOf(755, 2233, 202, 202),
            "b" to intArrayOf(1183, 2233, 202, 202), "a" to intArrayOf(969, 2441, 202, 202), "select" to intArrayOf(427, 2802, 252, 158), "start" to intArrayOf(741, 2802, 252, 158),
            "combo" to intArrayOf(1092, 2802, 288, 158),
        )),
    )

    /** The box `GamePadView.describe` gives a control on [f], in frame pixels (as it computes it: centre and size in pixels, then cut to Int). */
    private fun pxBox(c: Control, f: Measured): IntArray {
        val short = min(f.wPx, f.hPx).toFloat()
        val h = c.size * short; val w = h * c.aspect
        val cx = c.x * f.wPx; val cy = c.y * f.hPx
        return intArrayOf((cx - w / 2).toInt(), (cy - h / 2).toInt(), w.toInt(), h.toInt())
    }

    @Test fun everyDefaultBoxIs8dpInsideAndApartOnTheMeasuredFrames() {
        for (f in MEASURED_FRAMES) {
            val l = PadGeometry.controls(gp(), f.wDp, f.hDp, f.tablet)
            assertEquals(f.name, 0, l.notFitting)
            assertEquals(f.name, 17, l.controls.size)
            val fr = Frame(f.wDp, f.hDp, f.tablet)
            for (c in l.controls) {
                val b = box(c, fr)
                val e = GamePadLayout.EDGE_DP - 0.01f
                assertTrue("${f.name} ${c.id} 8 dp inside: $b", b.l >= e && b.t >= e && b.r <= f.wDp - e && b.b <= f.hDp - e)
                // and in the pixels the view draws (the frame in dp is rounded)
                val p = pxBox(c, f)
                val m = (GamePadLayout.EDGE_DP * f.density).toInt() - 1
                assertTrue("${f.name} ${c.id} px ${p.toList()}", p[0] >= m && p[1] >= m && p[0] + p[2] <= f.wPx - m && p[1] + p[3] <= f.hPx - m)
            }
            assertNoOverlap(fr, l.controls)
        }
    }

    @Test fun theDefaultsEqualTheMeasuredTableExceptTheDpadFix() {
        for (f in MEASURED_FRAMES) {
            val got = PadGeometry.controls(gp(), f.wDp, f.hDp, f.tablet).controls.associate { it.id to pxBox(it, f) }
            assertEquals(f.name, f.boxes.keys, got.keys)
            // the move-to-fit rule moves only the Note10+ landscape D-pad: up as one piece, until its down button is 8 dp from the bottom
            val fixed = if (f.name.startsWith("Note10+ landscape")) setOf("dpad_up", "dpad_left", "dpad_right", "dpad_down") else emptySet()
            // the tablet's bottom row is raised clear of XFCE's dock (TABLET_DOCK_DP, a later user request): only its y changes
            val raised = if (f.tablet) setOf("select", "start", "combo") else emptySet()
            for ((id, want) in f.boxes) {
                val g = got.getValue(id)
                if (id in raised) {
                    for (k in listOf(0, 2, 3)) assertEquals("${f.name} $id ${listOf("x", "y", "w", "h")[k]}", want[k].toFloat(), g[k].toFloat(), 1f)
                    assertTrue("${f.name} $id raised: ${want[1]} -> ${g[1]}", g[1] <= want[1])
                    continue
                }
                if (id in fixed) {
                    assertEquals("${f.name} $id x", want[0].toFloat(), g[0].toFloat(), 1f)
                    assertEquals("${f.name} $id size", want[2].toFloat(), g[2].toFloat(), 1f)
                    assertTrue("${f.name} $id moved up: ${want[1]} -> ${g[1]}", g[1] < want[1])
                } else {
                    for (k in 0..3) assertEquals("${f.name} $id ${listOf("x", "y", "w", "h")[k]}", want[k].toFloat(), g[k].toFloat(), 1f)
                }
            }
            if (fixed.isNotEmpty()) {
                val dy = fixed.map { got.getValue(it)[1] - f.boxes.getValue(it)[1] }
                assertTrue("${f.name} the D-pad moves as one: $dy", dy.max() - dy.min() <= 1)
                val down = got.getValue("dpad_down")
                val bottomDp = (f.hPx - down[1] - down[3]) / f.density
                assertTrue("${f.name} dpad_down ${bottomDp} dp from the bottom (measured: 3.4)", bottomDp >= 8f && bottomDp < 9.5f)
            }
        }
    }

    @Test fun defaultsCarryShapesGroupsAndNames() {
        val m = byId(laid(gp(), TABLET))
        assertEquals(Shape.SHOULDER_R, m.getValue("r1").shape)
        assertEquals(Shape.CIRCLE, m.getValue("a").shape)
        assertEquals("dpad", m.getValue("dpad_up").group)
        assertEquals("abxy", m.getValue("x").group)
        assertNull(m.getValue("l1").group)
        assertEquals("D-pad up", m.getValue("dpad_up").name)
        assertEquals("Movement stick", m.getValue("stick").name)
        assertEquals(listOf("stick", "dpad_up", "dpad_right", "dpad_down", "dpad_left"), laid(gp(), TABLET).controls.take(5).map { it.id })
    }

    @Test fun thePitchOfTheDefaultGroupsIsWhatTheBoardGave() {
        val d = gp()
        assertEquals(1.0f, PadGeometry.pitchOf(d, laid(d, TABLET).controls, "dpad", TABLET.w, TABLET.h), 0.01f)
        assertEquals(1.045f, PadGeometry.pitchOf(d, laid(d, PHONE).controls, "dpad", PHONE.w, PHONE.h), 0.01f)
        assertEquals(1.087f, PadGeometry.pitchOf(d, laid(d, PORTRAIT).controls, "dpad", PORTRAIT.w, PORTRAIT.h), 0.01f)
    }

    // --- placing

    @Test fun aSingleButtonInTheDpadsEmptyCornerIsNotMoved() {
        val f = TABLET
        val base = byId(laid(gp(), f))
        val up = box(base.getValue("dpad_up"), f); val left = box(base.getValue("dpad_left"), f)
        val cx = left.l + (left.r - left.l) / 2; val cy = up.t + (up.b - up.t) / 2
        val d = put(PadDocs.add(gp(), AddKind.BUTTON).first.let { it }, f, "c1", cx, cy, h = 44f)
        val c = byId(laid(d, f)).getValue("c1")
        assertBox("corner", box(c, f), PadBox(cx - 22, cy - 22, cx + 22, cy + 22), 0.05f)
        // and the D-pad stays where it was
        for (id in listOf("dpad_up", "dpad_left", "dpad_right", "dpad_down")) assertBox(id, box(byId(laid(d, f)).getValue(id), f), box(base.getValue(id), f), 1e-3f)
    }

    @Test fun aGroupMovesAsOneAndOneMemberTouchingBlocksIt() {
        val f = TABLET
        val d0 = gp()
        val l0 = laid(d0, f).controls
        val g0 = PadGeometry.unitGeom(d0, l0, f.arr, "dpad", f.w, f.h, false)!!
        assertNull(g0.size); assertNull(g0.aspect); assertNotNull(g0.pitch)
        val from = byId(laid(d0, f))
        val d1 = PadDocs.setGeom(d0, f.arr, "dpad", g0.copy(x = g0.x + 0.05f, y = g0.y - 0.06f))
        val to = byId(laid(d1, f))
        val dx = 0.05f * f.w; val dy = -0.06f * f.h
        for (id in listOf("dpad_up", "dpad_left", "dpad_right", "dpad_down")) {
            val a = box(from.getValue(id), f); val b = box(to.getValue(id), f)
            assertBox(id, b, PadBox(a.l + dx, a.t + dy, a.r + dx, a.b + dy), 0.05f)
        }
        // onto the stick: one member box touching is enough
        val stick = box(from.getValue("stick"), f)
        val x = (stick.r + 30f) / f.w
        assertTrue(PadGeometry.moveBlocked(l0, "dpad", x - 0.05f, g0.y - 120f / f.h, f.w, f.h, f.strip))
        assertFalse(PadGeometry.moveBlocked(l0, "dpad", g0.x, g0.y, f.w, f.h, f.strip))
        // onto the handle and the strip
        assertTrue(PadGeometry.moveBlocked(l0, "dpad", 0.5f, 40f / f.h, f.w, f.h, f.strip))
        // the look area is exempt from controls, not from the strip
        val lk = l0.first { it.id == "look" }
        assertFalse(PadGeometry.moveBlocked(l0, "look", 0.2f, 0.5f, f.w, f.h, f.strip))
        assertTrue(PadGeometry.moveBlocked(l0, "look", 0.3f, 50f / f.h, f.w, f.h, f.strip))
        assertEquals(Kind.LOOK, lk.kind)
    }

    @Test fun aDefaultGroupMovedForTheFirstTimeKeepsItsFormationOnEveryArrangement() {
        for (f in listOf(TABLET, TABLET_APP, PHONE, PORTRAIT)) for (gid in listOf("dpad", "abxy")) {
            val d0 = gp()
            val l0 = laid(d0, f)
            val ms = d0.items.filter { it.group == gid }.map { it.id }
            fun offsets(cs: Map<String, Control>): List<Pair<Float, Float>> {
                val bs = ms.map { box(cs.getValue(it), f) }
                val cx = bs.map { (it.l + it.r) / 2 }.average().toFloat(); val cy = bs.map { (it.t + it.b) / 2 }.average().toFloat()
                return bs.map { (it.l + it.r) / 2 - cx to (it.t + it.b) / 2 - cy }
            }
            val g = PadGeometry.unitGeom(d0, l0.controls, f.arr, gid, f.w, f.h, false)!!
            val d1 = PadDocs.setGeom(d0, f.arr, gid, g)
            val a = offsets(byId(l0)); val b = offsets(byId(laid(d1, f)))
            for (i in a.indices) assertTrue("$f $gid member $i: ${a[i]} vs ${b[i]}", abs(a[i].first - b[i].first) <= 0.5f && abs(a[i].second - b[i].second) <= 0.5f)
        }
    }

    @Test fun theFirstMoveOfADefaultGroupWithUnequalPitchesIsAPureTranslation() {
        // the portrait arrangement's places are fractions of 390 x 844, so on other portrait frames its pitches differ per axis
        for (f in listOf(Frame(411, 780, false), Frame(412, 869, false), Frame(360, 740, false), Frame(800, 1232, true))) for (gid in listOf("dpad", "abxy")) {
            val d0 = gp()
            val l0 = laid(d0, f).controls
            val ms = d0.items.filter { it.group == gid }.map { it.id }
            val from = byId(laid(d0, f))
            val up = box(from.getValue(ms[0]), f); val down = box(from.getValue(ms[3]), f)
            val left = box(from.getValue(ms[1]), f); val right = box(from.getValue(ms[2]), f)
            val unequal = abs((right.l - left.l) - (down.t - up.t)) > 1f
            val g = PadGeometry.unitGeom(d0, l0, f.arr, gid, f.w, f.h, false)!!
            assertNull(g.size)
            if (unequal) assertNotNull("$f $gid formation", g.aspect)
            val dy = -60f / 2.625f
            val d1 = PadDocs.setGeom(d0, f.arr, gid, g.copy(y = g.y + dy / f.h))
            val to = byId(laid(d1, f))
            for (id in ms) {
                val a = box(from.getValue(id), f); val b = box(to.getValue(id), f)
                assertBox("$f $gid $id", b, PadBox(a.l, a.t + dy, a.r, a.b + dy), 0.05f)
            }
            // a second move keeps it too, and the saved values survive the store
            val l1 = laid(d1, f).controls
            val g2 = PadGeometry.unitGeom(d1, l1, f.arr, gid, f.w, f.h, false)!!
            assertEquals(g.aspect, g2.aspect); assertEquals(g.pitch, g2.pitch)
            val back = byId(laid(PadStore.load(PadStore.save(listOf(d1), d1.id)).layouts[0], f))
            for (id in ms) assertBox("$f $gid $id stored", box(back.getValue(id), f), box(to.getValue(id), f), 0.05f)
        }
        assertTrue("one frame has unequal pitches", gp().let { d ->
            val f = Frame(411, 780, false)
            PadGeometry.formationOf(d, laid(d, f).controls, "dpad", f.w, f.h) != null
        })
    }

    @Test fun aGroupWithUnequalPitchesResizesWithItsFormation() {
        val f = Frame(411, 780, false)
        val d0 = gp()
        val l0 = laid(d0, f)
        val ms = listOf("dpad_up", "dpad_left", "dpad_right", "dpad_down")
        val bs0 = ms.map { box(byId(l0).getValue(it), f) }
        val g = PadGeometry.resize(d0, l0.controls, "dpad", bs0.maxOf { it.r } + 20f, bs0.maxOf { it.b } + 20f, f.w, f.h, f.strip)!!
        assertNotNull(g.aspect)
        val l1 = laid(PadDocs.setGeom(d0, f.arr, "dpad", g), f)
        val bs1 = ms.map { box(byId(l1).getValue(it), f) }
        val k = (bs1[0].b - bs1[0].t) / (bs0[0].b - bs0[0].t)
        assertTrue("larger: $k", k > 1.05f)
        // the top left corner stays and every member's offset from it scales with the size
        val ul0 = bs0.minOf { it.l }; val ut0 = bs0.minOf { it.t }
        for (i in ms.indices) {
            assertEquals(ms[i], (bs0[i].l - ul0) * k + ul0, bs1[i].l, 0.2f)
            assertEquals(ms[i], (bs0[i].t - ut0) * k + ut0, bs1[i].t, 0.2f)
        }
    }

    @Test fun aGroupSavedWithAPitchButNoFormationStaysSquare() {
        // what Phases 1 to 3 wrote: the pitch only; it keeps laying out as it did
        val f = Frame(411, 780, false)
        val d = PadDocs.setGeom(gp(), f.arr, "dpad", Geom(0.3f, 0.6f, null, null, 1.2f))
        val m = byId(laid(d, f))
        val up = box(m.getValue("dpad_up"), f); val down = box(m.getValue("dpad_down"), f)
        val left = box(m.getValue("dpad_left"), f); val right = box(m.getValue("dpad_right"), f)
        assertEquals(right.l - left.l, down.t - up.t, 0.01f)
    }

    @Test fun anAddedButtonLandsNearestTheCentreClearOfTheLookArea() {
        val f = PHONE
        var d = PadDocs.blank("l", "L")
        d = PadDocs.add(d, AddKind.LOOK).first
        val (d2, id) = PadDocs.add(d, AddKind.BUTTON)
        val l = laid(d2, f)
        assertEquals(0, l.notFitting)
        val m = byId(l)
        val look = box(m.getValue("c1"), f)
        val b = box(m.getValue(id), f)
        assertFalse("clear of the look area", b.overlaps(look))
        assertInside(f, l.controls)
        assertFalse(b.overlaps(f.strip))
        // the look area below the strip, inside
        assertTrue(look.t >= f.strip.b - 0.01f && look.b <= f.h + 0.01f)
        // the nearest to the centre: no free 4 dp step closer exists is checked by distance bound
        val cx = (b.l + b.r) / 2; val cy = (b.t + b.b) / 2
        assertTrue("near the centre: $cx $cy", abs(cx - f.w / 2f) < f.w / 2f && abs(cy - f.h / 2f) < f.h / 2f)
    }

    @Test fun anAddedButtonGoesOverTheLookAreaOnlyWhenNothingElseIsFree() {
        val f = PHONE
        var d = PadDocs.blank("l", "L")
        d = PadDocs.add(d, AddKind.LOOK).first
        d = put(d, f, "c1", f.w / 2f, (f.strip.b + f.h) / 2, h = f.h - f.strip.b, aspect = f.w / (f.h - f.strip.b))
        val (d2, id) = PadDocs.add(d, AddKind.BUTTON)
        val l = laid(d2, f)
        assertEquals(0, l.notFitting)
        val m = byId(l)
        assertTrue(box(m.getValue(id), f).overlaps(box(m.getValue("c1"), f)))
        assertInside(f, l.controls)
    }

    @Test fun fillingTheFrameWithDpadsLeavesPlacedOnesAloneAndReportsTheOneTooMany() {
        val f = Frame(600, 300, false)
        var d = PadDocs.blank("l", "L")
        var placed = 0
        while (true) {
            val (d2, gid) = PadDocs.add(d, AddKind.DPAD)
            val l = laid(d2, f)
            if (l.notFitting > 0) {
                assertEquals(1, l.notFitting)
                assertEquals(0, laid(d, f).notFitting)
                assertEquals(placed * 4, laid(d, f).controls.size)
                break
            }
            val g = PadGeometry.unitGeom(d2, l.controls, f.arr, gid, f.w, f.h, false)!!
            d = PadDocs.setGeom(d2, f.arr, gid, g)
            placed++
            assertTrue("a runaway loop", placed < 40)
            assertNoOverlap(f, laid(d, f).controls)
            assertEquals(0, laid(d, f).notFitting)
        }
        assertTrue("$placed placed", placed in 2..9)
        assertInside(f, laid(d, f).controls)
    }

    @Test fun aRowOfSixFitsABlankLayoutWithMembersOf44dp() {
        val f = Frame(869, 412, false)
        val (d, gid) = PadDocs.add(PadDocs.blank("l", "L"), AddKind.ROW, 6, vertical = false)
        val l = laid(d, f)
        assertEquals(0, l.notFitting)
        assertEquals(6, l.controls.size)
        for (c in l.controls) {
            val b = box(c, f)
            assertEquals(44f, b.r - b.l, 0.01f); assertEquals(44f, b.b - b.t, 0.01f)
            assertEquals(gid, c.group)
        }
        assertEquals((1..6).map { "Key $it" }, d.items.sortedBy { it.slot }.map { byId(l).getValue(it.id).name })
        assertInside(f, l.controls)
        // in a line
        assertEquals(1, l.controls.map { Math.round(it.y * 1000) }.toSet().size)
        assertNoOverlap(f, l.controls)
        // a vertical one too
        val (v, _) = PadDocs.add(PadDocs.blank("l", "L"), AddKind.ROW, 6, vertical = true)
        assertEquals(0, laid(v, Frame(412, 869, false)).notFitting)
    }

    @Test fun addedThingsGetTheirNamesAndSizes() {
        val f = TABLET
        var d = PadDocs.blank("l", "L")
        for (k in listOf(AddKind.BUTTON, AddKind.STICK, AddKind.LOOK, AddKind.DPAD, AddKind.DIAMOND)) d = PadDocs.add(d, k).first
        val l = laid(d, f)
        val m = byId(l)
        assertEquals("Button", m.getValue("c1").name); assertEquals("Stick", m.getValue("c2").name); assertEquals("Look area", m.getValue("c3").name)
        assertEquals(listOf("D-pad up", "D-pad left", "D-pad right", "D-pad down"), listOf(0, 1, 2, 3).map { m.getValue("g4_$it").name })
        assertEquals(listOf("Button group top", "Button group left", "Button group right", "Button group bottom"), listOf(0, 1, 2, 3).map { m.getValue("g5_$it").name })
        assertEquals(64f, box(m.getValue("c1"), f).let { it.b - it.t }, 0.01f)
        assertEquals(160f, box(m.getValue("c2"), f).let { it.b - it.t }, 0.01f)
        assertEquals(260f, box(m.getValue("c3"), f).let { it.r - it.l }, 0.01f)
        assertEquals(50f, box(m.getValue("g4_0"), f).let { it.b - it.t }, 0.01f)
        assertEquals(64f, box(m.getValue("g5_0"), f).let { it.b - it.t }, 0.01f)
        assertEquals(Shape.CIRCLE, m.getValue("c1").shape)
        // a stick is at least 88 dp on a small frame
        val s = byId(laid(PadDocs.add(PadDocs.blank("l", "L"), AddKind.STICK).first, PHONE)).getValue("c1")
        assertTrue(box(s, PHONE).let { it.b - it.t } >= 87.99f)
        assertNoOverlap(f, l.controls)
    }

    @Test fun aPlacedUnitOnTheStripOrOutsideTheFrameGoesToTheNearestFreePlace() {
        val f = PHONE
        var d = PadDocs.add(PadDocs.blank("l", "L"), AddKind.BUTTON).first
        d = put(d, f, "c1", 300f, 50f, h = 60f)
        var b = box(byId(laid(d, f)).getValue("c1"), f)
        assertFalse(b.overlaps(f.strip)); assertTrue(abs((b.l + b.r) / 2 - 300f) < 40f)
        d = PadDocs.setGeom(d, f.arr, "c1", Geom(1f, 0.5f, 60f / f.short))
        b = box(byId(laid(d, f)).getValue("c1"), f)
        assertTrue(b.r <= f.w + 0.01f && b.l > f.w - 120f)
        d = PadDocs.setGeom(d, f.arr, "c1", Geom(1.04f, 0.5f, 60f / f.short))
        assertEquals(0, laid(d, f).notFitting)
    }

    @Test fun anAddedControlWithGeometryOnlyInTheTabletAppearsInPortrait() {
        val (d0, id) = PadDocs.add(PadDocs.blank("l", "L"), AddKind.BUTTON)
        val d = PadDocs.setGeom(d0, "tablet", id, Geom(0.7f, 0.4f))
        val l = laid(d, PORTRAIT)
        assertEquals(0, l.notFitting)
        val c = byId(l).getValue(id)
        assertEquals(0.7f, c.x, 0.01f); assertEquals(0.4f, c.y, 0.01f)
    }

    // --- sizes follow the frame

    @Test fun aControlThatWasOnlyMovedKeepsTheDefaultSizeOnASmallerAndALargerFrame() {
        for (f in listOf(TABLET, TABLET_APP, Frame(1600, 1000, true))) {
            val d = PadDocs.setGeom(gp(), f.arr, "r1", Geom(0.5f, 0.35f))
            val c = byId(laid(d, f)).getValue("r1")
            val def = GamePadLayout.defaults(f.arr, f.w, f.h).first { it.id == "r1" }
            assertEquals("$f", def.size * f.short, c.size * f.short, 0.01f)
            assertEquals(def.aspect, c.aspect, 1e-4f)
        }
    }

    @Test fun aSavedSizeIsTheSameShareAfterTheFrameShrinksAndNeverUnder44dp() {
        val big = Frame(915, 412, false); val mid = Frame(600, 300, false); val tiny = Frame(500, 200, false)
        var d = PadDocs.add(PadDocs.blank("l", "L"), AddKind.BUTTON).first
        d = PadDocs.setGeom(d, "phone_land", "c1", Geom(0.3f, 0.5f, 0.2f, 1f))
        assertEquals(0.2f * 412f, box(byId(laid(d, big)).getValue("c1"), big).let { it.b - it.t }, 0.01f)
        assertEquals(0.2f, byId(laid(d, mid)).getValue("c1").size, 1e-4f)
        val t = box(byId(laid(d, tiny)).getValue("c1"), tiny)
        assertEquals(44f, t.b - t.t, 0.01f)
        // and it is capped at 60 % of the shorter side
        val huge = PadDocs.setGeom(d, "phone_land", "c1", Geom(0.5f, 0.5f, 0.95f, 1f))
        assertEquals(0.6f * 412f, box(byId(laid(huge, big)).getValue("c1"), big).let { it.b - it.t }, 0.5f)
    }

    @Test fun anEnlargedControlThatWouldOverlapAfterTheFrameShrinksIsShownElsewhereAndTheDocumentIsUnchanged() {
        val big = PHONE; val small = Frame(400, 300, false)
        var d = PadDocs.blank("l", "L")
        d = PadDocs.add(d, AddKind.BUTTON).first; d = PadDocs.add(d, AddKind.BUTTON).first
        d = PadDocs.setGeom(d, "phone_land", "c1", Geom(0.3f, 0.5f, 0.3f, 1f))
        d = PadDocs.setGeom(d, "phone_land", "c2", Geom(0.42f, 0.5f, 0.05f, 1f))
        val before = d
        val l0 = byId(laid(d, big))
        assertFalse(box(l0.getValue("c1"), big).overlaps(box(l0.getValue("c2"), big)))
        val l1 = laid(d, small)
        val m = byId(l1)
        assertEquals(0, l1.notFitting)
        assertFalse(box(m.getValue("c1"), small).overlaps(box(m.getValue("c2"), small)))
        assertEquals(before, d)
        assertNotNull(m["c2"])
    }

    // --- resize and step

    private fun lone(f: Frame, shape: Shape, cx: Float, cy: Float, h: Float, aspect: Float): Pair<PadDoc, String> {
        val (d, id) = PadDocs.add(PadDocs.blank("l", "L"), AddKind.BUTTON)
        return put(PadDocs.setShape(d, id, shape), f, id, cx, cy, h, aspect) to id
    }

    private fun resized(d: PadDoc, f: Frame, unit: String, dx: Float, dy: Float): Pair<PadDoc, Map<String, Control>> {
        val l = laid(d, f)
        val g = PadGeometry.resize(d, l.controls, unit, dx, dy, f.w, f.h, f.strip)!!
        val d2 = PadDocs.setGeom(d, f.arr, unit, g)
        return d2 to byId(laid(d2, f))
    }

    @Test fun resizeKeepsACircleRoundAndTheTopLeftCorner() {
        val f = PHONE
        val (d, id) = lone(f, Shape.CIRCLE, 300f, 250f, 60f, 1f)
        val b0 = box(byId(laid(d, f)).getValue(id), f)
        val (_, m) = resized(d, f, id, b0.l + 100f, b0.t + 70f)
        val b = box(m.getValue(id), f)
        assertEquals(b0.l, b.l, 0.1f); assertEquals(b0.t, b.t, 0.1f)
        assertEquals(b.r - b.l, b.b - b.t, 0.05f)
        assertEquals(100f, b.r - b.l, 0.1f)
    }

    @Test fun resizeOfAPillTakesWidthAndHeightSeparately() {
        val f = PHONE
        val (d, id) = lone(f, Shape.PILL, 300f, 250f, 50f, 2f)
        val b0 = box(byId(laid(d, f)).getValue(id), f)
        val (_, m) = resized(d, f, id, b0.l + 180f, b0.t + 60f)
        val b = box(m.getValue(id), f)
        assertEquals(180f, b.r - b.l, 0.1f); assertEquals(60f, b.b - b.t, 0.1f)
        assertEquals(b0.l, b.l, 0.1f); assertEquals(b0.t, b.t, 0.1f)
    }

    @Test fun resizeStopsAtANeighbourTheEdgeTheMinimumAndTheCap() {
        val f = PHONE
        var (d, id) = lone(f, Shape.CIRCLE, 300f, 250f, 60f, 1f)
        val (d1, nid) = PadDocs.add(d, AddKind.BUTTON)
        d = put(d1, f, nid, 420f, 250f, 60f, 1f)
        val b0 = box(byId(laid(d, f)).getValue(id), f)
        val nb = box(byId(laid(d, f)).getValue(nid), f)
        var (_, m) = resized(d, f, id, b0.l + 200f, b0.t + 200f)
        var b = box(m.getValue(id), f)
        assertTrue("stopped at the neighbour: $b vs $nb", b.r <= nb.l + 0.5f && b.r > b0.r)
        assertFalse(b.overlaps(nb))
        // the edge: a lone button near the right edge
        val (e, eid) = lone(f, Shape.RECT, 880f, 250f, 60f, 1f)
        val eb = box(byId(laid(e, f)).getValue(eid), f)
        m = resized(e, f, eid, f.w + 300f, eb.t + 100f).second
        b = box(m.getValue(eid), f)
        assertTrue("edge: $b", b.r <= f.w + 0.01f && b.r > f.w - 1f)
        // the minimum
        m = resized(e, f, eid, eb.l + 5f, eb.t + 5f).second
        b = box(m.getValue(eid), f)
        assertEquals(44f, b.r - b.l, 0.01f); assertEquals(44f, b.b - b.t, 0.01f)
        // 60 % of the shorter side
        val (c, cid) = lone(TABLET, Shape.RECT, 300f, 250f, 60f, 1f)
        val cb = box(byId(laid(c, TABLET)).getValue(cid), TABLET)
        m = resized(c, TABLET, cid, cb.l + 700f, cb.t + 700f).second
        b = box(m.getValue(cid), TABLET)
        assertEquals(0.6f * 800f, b.r - b.l, 0.01f); assertEquals(0.6f * 800f, b.b - b.t, 0.01f)
    }

    @Test fun aStickKeepsItsAspectAndStopsAt88() {
        val f = PHONE
        var d = PadDocs.add(PadDocs.blank("l", "L"), AddKind.STICK).first
        d = put(d, f, "c1", 200f, 250f, 120f, 1f)
        val b0 = box(byId(laid(d, f)).getValue("c1"), f)
        val (_, m) = resized(d, f, "c1", b0.l + 10f, b0.t + 300f)
        val b = box(m.getValue("c1"), f)
        assertEquals(b.r - b.l, b.b - b.t, 0.05f)
    }

    @Test fun aGroupResizesAsOneWithItsFormation() {
        val f = TABLET
        val d0 = gp()
        val l0 = laid(d0, f)
        val u0 = PadGeometry.unitGeom(d0, l0.controls, f.arr, "dpad", f.w, f.h, false)!!
        val ms = listOf("dpad_up", "dpad_left", "dpad_right", "dpad_down")
        val bs0 = ms.map { box(byId(l0).getValue(it), f) }
        val ul = bs0.minOf { it.l }; val ut = bs0.minOf { it.t }; val ur = bs0.maxOf { it.r }
        val g = PadGeometry.resize(d0, l0.controls, "dpad", ur + 40f, bs0.maxOf { it.b } + 40f, f.w, f.h, f.strip)!!
        assertNotNull(g.pitch); assertNull(g.aspect)
        val d1 = PadDocs.setGeom(d0, f.arr, "dpad", g)
        val l1 = laid(d1, f)
        val bs1 = ms.map { box(byId(l1).getValue(it), f) }
        assertEquals(ul, bs1.minOf { it.l }, 0.2f); assertEquals(ut, bs1.minOf { it.t }, 0.2f)
        assertTrue(bs1.maxOf { it.r } > ur)
        assertEquals(0, l1.notFitting)
        assertNoOverlap(f, l1.controls)
        assertEquals(1.0f, g.pitch!!, 0.01f)
        assertEquals(u0.pitch!!, g.pitch!!, 0.01f)
    }

    @Test fun theLookAreaResizesToTheFullFrameBelowTheStrip() {
        for (f in listOf(PHONE, TABLET, PORTRAIT)) {
            var d = PadDocs.add(PadDocs.blank("l", "L"), AddKind.LOOK).first
            val top = f.strip.b
            d = put(d, f, "c1", 150f, top + 60f, h = 120f, aspect = 300f / 120f)
            val b0 = box(byId(laid(d, f)).getValue("c1"), f)
            assertEquals(0f, b0.l, 0.01f); assertEquals(top, b0.t, 0.01f)
            val (_, m) = resized(d, f, "c1", f.w.toFloat() + 50f, f.h.toFloat() + 50f)
            val b = box(m.getValue("c1"), f)
            assertBox("$f full frame", b, PadBox(0f, top, f.w.toFloat(), f.h.toFloat()), 0.5f)
        }
    }

    @Test fun stepScalesAboutTheCentreWithinTheLimits() {
        val f = PHONE
        val (d, id) = lone(f, Shape.CIRCLE, 400f, 250f, 60f, 1f)
        val l = laid(d, f)
        val b0 = box(l.controls.single(), f)
        val up = PadGeometry.step(d, l.controls, id, 1.1f, f.w, f.h, f.strip)!!
        assertEquals(66f, up.size!! * f.short, 0.01f)
        assertEquals((b0.l + b0.r) / 2 / f.w, up.x, 1e-4f)
        val down = PadGeometry.step(d, l.controls, id, 1 / 1.1f, f.w, f.h, f.strip)!!
        assertEquals(60f / 1.1f, down.size!! * f.short, 0.01f)
        // not below 44
        val (s, sid) = lone(f, Shape.CIRCLE, 400f, 250f, 44f, 1f)
        val smaller = PadGeometry.step(s, laid(s, f).controls, sid, 1 / 1.1f, f.w, f.h, f.strip)!!
        assertEquals(44f, smaller.size!! * f.short, 0.01f)
    }

    @Test fun unitGeomWritesSizeAndAspectOnlyForAResizeOrWhenAlreadySaved() {
        val f = PHONE
        val (d, id) = lone(f, Shape.RECT, 300f, 250f, 60f, 2f)
        val moved = PadGeometry.unitGeom(d, laid(d, f).controls, f.arr, id, f.w, f.h, false)!!
        assertEquals(60f / f.short, moved.size!!, 1e-4f); assertEquals(2f, moved.aspect!!, 1e-3f)
        val d2 = PadDocs.setGeom(PadDocs.add(PadDocs.blank("l", "L"), AddKind.BUTTON).first, f.arr, "c1", Geom(0.3f, 0.5f))
        val plain = PadGeometry.unitGeom(d2, laid(d2, f).controls, f.arr, "c1", f.w, f.h, false)!!
        assertNull(plain.size); assertNull(plain.aspect)
        val sized = PadGeometry.unitGeom(d2, laid(d2, f).controls, f.arr, "c1", f.w, f.h, true)!!
        assertNotNull(sized.size); assertNotNull(sized.aspect)
        assertEquals("c1", PadGeometry.unitOf(d2, "c1"))
        assertEquals("dpad", PadGeometry.unitOf(gp(), "dpad_left"))
    }

    @Test fun memberOffsetsOfTheTemplates() {
        assertEquals(listOf(0f to -1f, -1f to 0f, 1f to 0f, 0f to 1f), PadGeometry.memberOffsets(GroupType.DPAD, 4, false))
        assertEquals(PadGeometry.memberOffsets(GroupType.DPAD, 4, false), PadGeometry.memberOffsets(GroupType.DIAMOND, 4, false))
        assertEquals(listOf(-1f to 0f, 0f to 0f, 1f to 0f), PadGeometry.memberOffsets(GroupType.ROW, 3, false))
        assertEquals(listOf(0f to -1.5f, 0f to -0.5f, 0f to 0.5f, 0f to 1.5f), PadGeometry.memberOffsets(GroupType.ROW, 4, true))
        assertEquals(1.04f, PadGeometry.templatePitch(GroupType.DPAD)); assertEquals(1.03f, PadGeometry.templatePitch(GroupType.DIAMOND))
        assertEquals(1.08f, PadGeometry.templatePitch(GroupType.ROW))
    }

    // --- reset collision

    private fun moveR1Away(d: PadDoc, f: Frame) = put(PadDocs.setAssign(d, "r1", Assign(Action.Key(30))), f, "r1", f.w * 0.5f, f.h * 0.35f)

    private fun r1Default(f: Frame): PadBox = box(GamePadLayout.defaults(f.arr, f.w, f.h).first { it.id == "r1" }, f)

    private fun assertResetBesideDefault(f: Frame, d: PadDoc, otherId: String) {
        val before = byId(laid(d, f))
        val def = r1Default(f)
        val r = PadGeometry.resetPlaced(d, "r1", f.w, f.h, f.tablet, f.strip)
        val saved = r.geom[f.arr]?.get("r1")
        assertNotNull("r1 gets a saved place", saved)
        val after = byId(laid(r, f))
        val rb = box(after.getValue("r1"), f)
        assertFalse("$f r1 beside, not on the other", rb.overlaps(box(after.getValue(otherId), f)))
        assertFalse("not at its default place", abs(rb.l - def.l) < 0.5f && abs(rb.t - def.t) < 0.5f)
        assertEquals(PadDocs.resetItem(d, "r1").items, r.items)
        for ((id, c) in before) if (id != "r1") assertBox("$f $id unchanged", box(after.getValue(id), f), box(c, f), 0.01f)
    }

    @Test fun resetOfR1BesideALaterControlOnItsDefaultPlace() {
        val f = TABLET
        val def = r1Default(f)
        val d = put(moveR1Away(gp(), f), f, "start", (def.l + def.r) / 2, (def.t + def.b) / 2)
        assertResetBesideDefault(f, d, "start")
    }

    @Test fun resetOfR1BesideAnAddedButtonOnItsDefaultPlace() {
        val f = TABLET
        val def = r1Default(f)
        val (d0, id) = PadDocs.add(moveR1Away(gp(), f), AddKind.BUTTON)
        val d = put(d0, f, id, (def.l + def.r) / 2, (def.t + def.b) / 2, h = 64f, aspect = 1f)
        assertResetBesideDefault(f, d, id)
    }

    @Test fun resetOfR1BesideAnEarlierControlOnItsDefaultPlace() {
        val f = TABLET
        val def = r1Default(f)
        val d = put(moveR1Away(gp(), f), f, "l1", (def.l + def.r) / 2, (def.t + def.b) / 2)
        assertResetBesideDefault(f, d, "l1")
    }

    @Test fun resetOfAControlWhoseDefaultPlaceIsFreeSavesNoPlace() {
        val f = TABLET
        val d = moveR1Away(gp(), f)
        val r = PadGeometry.resetPlaced(d, "r1", f.w, f.h, f.tablet, f.strip)
        assertNull(r.geom[f.arr]?.get("r1"))
        assertEquals(PadDocs.gamepad("l1", "Gamepad"), r)
        // an item that cannot be reset stays as it is
        val (a, id) = PadDocs.add(gp(), AddKind.BUTTON)
        assertEquals(a, PadGeometry.resetPlaced(a, id, f.w, f.h, f.tablet, f.strip))
        assertEquals(a, PadGeometry.resetPlaced(a, "dpad_up", f.w, f.h, f.tablet, f.strip))
    }

    /** Reset collision in an arrangement the window is not in: r1 moved away in [other], a unit of the document on r1's default place there. */
    private fun resetInOtherArrangement(squatter: String) {
        val cur = TABLET; val other = PORTRAIT
        val def = r1Default(other)
        var d = put(PadDocs.setAssign(gp(), "r1", Assign(Action.Key(30))), other, "r1", other.w * 0.5f, other.h * 0.35f)
        d = put(d, other, squatter, (def.l + def.r) / 2, (def.t + def.b) / 2)
        val r = PadGeometry.resetPlaced(d, "r1", cur.w, cur.h, cur.tablet, cur.strip)
        val saved = r.geom[other.arr]?.get("r1")
        assertNotNull("r1 gets a saved place in the portrait arrangement too", saved)
        val after = byId(laid(r, other))
        assertFalse("r1 beside $squatter in portrait", box(after.getValue("r1"), other).overlaps(box(after.getValue(squatter), other)))
        val before = byId(laid(d, other))
        assertBox("$squatter did not move", box(after.getValue(squatter), other), box(before.getValue(squatter), other), 0.01f)
        assertNull("the current arrangement had no place of r1 to keep", r.geom[cur.arr]?.get("r1"))
    }

    @Test fun resetInAnotherArrangementPutsR1BesideALaterSquatter() = resetInOtherArrangement("start")

    @Test fun resetInAnotherArrangementPutsR1BesideAnEarlierSquatter() = resetInOtherArrangement("l1")

    // --- free place

    @Test fun freePlaceRejectsAUnitWiderThanTheFrameAtOnceAndKeepsTheNearestOfARing() {
        val f = PHONE
        assertNull(PadGeometry.freePlace(listOf(PadBox(-460f, -10f, 460f, 10f)), 400f to 250f, emptyList(), null, f.w, f.h, f.strip))
        // a wall to the right of the wish: the nearest free point of the first free ring is chosen, left of the wish first
        val rel = listOf(PadBox(-22f, -22f, 22f, 22f))
        val wall = PadBox(390f, 200f, 420f, 300f)
        val c = PadGeometry.freePlace(rel, 400f to 250f, listOf(wall), null, f.w, f.h, f.strip)!!
        val d = Math.hypot((c.first - 400f).toDouble(), (c.second - 250f).toDouble())
        assertTrue("nearest free point, got $c", d < 60.0)
        assertFalse(PadBox(c.first - 22, c.second - 22, c.first + 22, c.second + 22).overlaps(wall))
    }

    @Test fun freePlaceFindsTheNearestFreeSpotAndGivesWayToTheLookAreaLast() {
        val f = PHONE
        val rel = listOf(PadBox(-22f, -22f, 22f, 22f))
        val c = PadGeometry.freePlace(rel, 400f to 250f, emptyList(), null, f.w, f.h, f.strip)!!
        assertEquals(400f, c.first, 0.01f); assertEquals(250f, c.second, 0.01f)
        val wall = PadBox(300f, 200f, 500f, 300f)
        val c2 = PadGeometry.freePlace(rel, 400f to 250f, listOf(wall), null, f.w, f.h, f.strip)!!
        assertFalse(PadBox(c2.first - 22, c2.second - 22, c2.first + 22, c2.second + 22).overlaps(wall))
        // all free space is the look area: it is used
        val look = PadBox(0f, 0f, f.w.toFloat(), f.h.toFloat())
        val c3 = PadGeometry.freePlace(rel, 400f to 250f, emptyList(), look, f.w, f.h, f.strip)
        assertNotNull(c3)
        // nowhere: a box the size of the frame
        assertNull(PadGeometry.freePlace(listOf(PadBox(-500f, -300f, 500f, 300f)), 400f to 250f, emptyList(), null, f.w, f.h, f.strip))
    }

    // --- no overlap from resize, add, or the pixel mapping

    /** Edit mode's Add as `PcKeyboard.padAddPicked` does it: the place (and the size when only the minimum fitted) saved; null: No room. */
    private fun addAsKeyboard(d0: PadDoc, f: Frame, kind: AddKind): Pair<PadDoc, String>? {
        val (d2, uid) = PadDocs.add(d0, kind)
        val laid = laid(d2, f).controls
        val placed = laid.filter { (it.group ?: it.id) == uid }
        if (placed.isEmpty()) return null
        var d3 = PadDocs.setGeom(d2, f.arr, uid, PadGeometry.unitGeom(d2, laid, f.arr, uid, f.w, f.h, forResize = false)!!)
        val again = laid(d3, f).controls.filter { (it.group ?: it.id) == uid }
        val same = again.size == placed.size && again.zip(placed).all { (x, y) -> abs(x.x - y.x) < 1e-3f && abs(x.y - y.y) < 1e-3f && abs(x.size - y.size) < 1e-3f }
        if (placed.first().size * f.short <= 44.5f || !same) d3 = PadDocs.setGeom(d2, f.arr, uid, PadGeometry.unitGeom(d2, laid, f.arr, uid, f.w, f.h, forResize = true)!!)
        return d3 to uid
    }

    /** No two non-look boxes overlap at all (touching is fine): in dp, and in pixels on a [pxW] x [pxH] view as GamePadView draws them. */
    private fun assertNothingOverlaps(msg: String, f: Frame, cs: List<Control>, pxW: Int, pxH: Int) {
        val ps = cs.filter { it.kind != Kind.LOOK }
        for (i in ps.indices) for (j in i + 1 until ps.size) {
            val a = box(ps[i], f); val b = box(ps[j], f)
            assertFalse("$msg: ${ps[i].id} on ${ps[j].id} (dp) $a $b", a.overlaps(b, 0.01f))
            val pa = PadGeometry.pxBox(ps[i], f.w, f.h, pxW, pxH); val pb = PadGeometry.pxBox(ps[j], f.w, f.h, pxW, pxH)
            assertFalse("$msg: ${ps[i].id} on ${ps[j].id} (px) $pa $pb", pa.overlaps(pb, 0.05f)) // the geometry's 0.01 dp of float noise
        }
    }

    @Test fun pixelBoxesScaleExactlyWithTheRoundedDpFrame() {
        // the Note10+ landscape: 3040 x 1440 px at 3.5 px/dp is 868.6 x 411.4 dp, laid out as 869 x 411
        val f = Frame(869, 411, false)
        val c = Control("c", Kind.BUTTON, "c", 500f / 869, 200f / 411, 44f / 411, PadAnchor.CENTER, 1f)
        val n = c.copy(id = "n", x = 544f / 869)
        val pc = PadGeometry.pxBox(c, f.w, f.h, 3040, 1440); val pn = PadGeometry.pxBox(n, f.w, f.h, 3040, 1440)
        assertEquals(pc.r, pn.l, 0.01f) // touching in dp is touching in pixels
        assertEquals(3040f / 869 * 44f, pc.r - pc.l, 0.01f)
        assertEquals(1440f / 411 * 44f, pc.b - pc.t, 0.01f)
    }

    @Test fun addingDpadsOnTheNote10LandscapeUntilNoneFitsNeverOverlaps() {
        // Found on a device: blank layout, D-pads added one by one; the 8th lay a pixel on the 4th (g4_1 / g8_1), the 10th on the 5th
        val f = Frame(869, 411, false)
        var d = PadDocs.blank("l", "L")
        var n = 0
        while (PadDocs.canAdd(d, AddKind.DPAD) == null) {
            d = addAsKeyboard(d, f, AddKind.DPAD)?.first ?: break
            n++
            val l = laid(d, f)
            assertEquals(0, l.notFitting)
            assertEquals(n * 4, l.controls.size)
            assertNothingOverlaps("D-pad $n", f, l.controls, 3040, 1440)
            assertInside(f, l.controls, 0.01f)
        }
        assertTrue("$n added", n >= 2)
    }

    @Test fun aGroupResizedAcrossAnInterleavedGroupStopsAtIt() {
        // Found on a phone in portrait: blank layout, two D-pads (the second sits in the first one's gaps), g1's handle dragged far
        val f = Frame(411, 869, false)
        var d = PadDocs.blank("l", "L")
        d = addAsKeyboard(d, f, AddKind.DPAD)!!.first
        d = addAsKeyboard(d, f, AddKind.DPAD)!!.first
        val l0 = laid(d, f)
        assertNothingOverlaps("added", f, l0.controls, 1440, 3040)
        val bs = l0.controls.filter { it.group == "g1" }.map { box(it, f) }
        val r0 = bs.maxOf { it.r }; val b0 = bs.maxOf { it.b }
        var k = 0
        while (k <= 430) {
            for ((dx, dy) in listOf(k to k, k to k / 3, k / 3 to k, -k / 4 to -k / 4)) {
                val g = PadGeometry.resize(d, l0.controls, "g1", r0 + dx, b0 + dy, f.w, f.h, f.strip)!!
                val l = laid(PadDocs.setGeom(d, f.arr, "g1", g), f)
                assertEquals(0, l.notFitting)
                assertNothingOverlaps("drag $dx,$dy", f, l.controls, 1440, 3040)
                // g1 itself kept the size the resize gave (it was not moved aside by the settle)
                val m = l.controls.first { it.id == l.controls.first { c -> c.group == "g1" }.id }
                assertEquals(g.size!!, m.size, 1e-4f)
            }
            k += 3
        }
    }

    @Test fun aGroupGrowingPastAButtonInItsCornerDoesNotJumpOverIt() {
        // a button in a corner gap of the D-pad: further on the gap is over the button again, but a D-pad button passes over it on the
        // way, so the resize stops there instead of jumping past it
        val f = TABLET
        var (d, gid) = PadDocs.add(PadDocs.blank("l", "L"), AddKind.DPAD)
        d = put(d, f, gid, 300f, 400f, 60f, null, 1.04f)
        val (d1, bid) = PadDocs.add(d, AddKind.BUTTON)
        for (bx in listOf(70f, 75f, 80f)) for (by in listOf(-70f, -75f, 70f, 75f)) {
            val db = put(d1, f, bid, 300f + bx, 400f + by, 44f, 1f)
            val l0 = laid(db, f)
            val bs = l0.controls.filter { it.group == gid }.map { box(it, f) }
            val ul = bs.minOf { it.l }; val ut = bs.minOf { it.t }
            var k = 1.05f
            while (k < 4f) {
                val g = PadGeometry.resize(db, l0.controls, gid, ul + k * (bs.maxOf { it.r } - ul), ut + k * (bs.maxOf { it.b } - ut), f.w, f.h, f.strip)!!
                val l = laid(PadDocs.setGeom(db, f.arr, gid, g), f)
                assertNothingOverlaps("button at $bx,$by, drag $k", f, l.controls, 2240, 1400)
                assertTrue("button at $bx,$by, drag $k: stopped at the button, ${g.size!! * f.short} dp", g.size!! * f.short < 100f)
                k += 0.05f
            }
        }
    }

    @Test fun theGamepadDefaultsNeverOverlapOnTabletFramesFrom480x320() {
        // Found on a device: a tablet per-app window of 1200 x 700 px had D-pad down on Select; a narrow one (480 to 522 dp) had D-pad right on X.
        // A default whose arrangement place collides moves to the nearest free place 8 dp inside; none is ever left out. In the corner of
        // 480 to 492 x 320 to 356 dp the face buttons have no free place at all and keep the arrangement's (overlapping, as before).
        val frames = ArrayList<Frame>()
        for (w in 480..1000 step 2) for (h in 320..700 step 2) if (h <= w) frames += Frame(w, h, true)
        frames += listOf(Frame(686, 400, true), Frame(685, 400, true), Frame(731, 549, true), Frame(869, 411, false), Frame(411, 869, false))
        for (f in frames) {
            val l = laid(gp(), f)
            assertEquals("$f", 0, l.notFitting)
            assertEquals("$f", 17, l.controls.size)
            if (f.tablet && f.w <= 492 && f.h <= 356) continue
            val cs = l.controls.filter { it.kind != Kind.LOOK }
            for (i in cs.indices) for (k in i + 1 until cs.size)
                assertFalse("$f ${cs[i].id} on ${cs[k].id}", box(cs[i], f).overlaps(box(cs[k], f), 0.01f))
            for (c in cs) {
                val b = box(c, f)
                assertTrue("$f ${c.id} 8 dp inside: $b", b.l >= 7.99f && b.t >= 7.99f && b.r <= f.w - 7.99f && b.b <= f.h - 7.99f)
            }
        }
        // the bottom row is raised clear of XFCE's dock on the full tablet screen; on the 1200 x 700 px per-app window, where the raised
        // place is taken by the D-pad, it keeps the arrangement's
        fun selectBottom(f: Frame) = box(laid(gp(), f).controls.first { it.id == "select" }, f).b
        assertEquals(1056f - GamePadLayout.TABLET_DOCK_DP, selectBottom(Frame(1691, 1056, true)), 0.5f)
        assertTrue(selectBottom(Frame(686, 400, true)) > 400f - GamePadLayout.TABLET_DOCK_DP)
    }
}
