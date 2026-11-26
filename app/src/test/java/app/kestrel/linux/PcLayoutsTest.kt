package app.kestrel.linux

import app.kestrel.linux.input.Placed
import app.kestrel.linux.input.PcGeometry
import app.kestrel.linux.input.PcKey
import app.kestrel.linux.input.PcLayout
import app.kestrel.linux.input.PcLayouts
import app.kestrel.linux.input.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The layouts, key for key. */
class PcLayoutsTest {
    private val names = HashMap<Int, String>().apply {
        put(1, "Esc"); put(14, "Bksp"); put(15, "Tab"); put(28, "Enter"); put(29, "Ctrl"); put(42, "Shift"); put(54, "RShift")
        put(56, "Alt"); put(57, "Space"); put(58, "Caps"); put(97, "RCtrl"); put(99, "PrtSc"); put(100, "AltGr")
        put(102, "Home"); put(103, "Up"); put(104, "PgUp"); put(105, "Left"); put(106, "Right"); put(107, "End")
        put(108, "Down"); put(109, "PgDn"); put(110, "Ins"); put(111, "Del"); put(125, "Super")
        put(41, "`"); put(12, "-"); put(13, "="); put(26, "["); put(27, "]"); put(43, "\\"); put(39, ";"); put(40, "'")
        put(51, ","); put(52, "."); put(53, "/")
        for (i in 1..10) put(58 + i, "F$i"); put(87, "F11"); put(88, "F12")
        for (d in 1..9) put(d + 1, "$d"); put(11, "0")
        "qwertyuiop".forEachIndexed { i, c -> put(16 + i, "$c") }
        "asdfghjkl".forEachIndexed { i, c -> put(30 + i, "$c") }
        "zxcvbnm".forEachIndexed { i, c -> put(44 + i, "$c") }
    }

    private fun base(k: PcKey) = when (k.role) { Role.FN -> "Fn"; Role.SPACER -> "_"; else -> names.getValue(k.code) }
    private fun fnName(k: PcKey): String {
        val f = k.fn ?: return base(k)
        if (!f.shift) return names.getValue(f.code)
        val shifted = mapOf(41 to "~", 12 to "_", 26 to "{", 27 to "}", 43 to "|", 39 to ":", 40 to "\"", 51 to "<", 52 to ">", 53 to "?",
            2 to "!", 3 to "@", 4 to "#", 5 to "$", 6 to "%", 7 to "^", 8 to "&", 9 to "*", 10 to "(", 11 to ")", 13 to "+")
        return shifted.getValue(f.code)
    }

    private fun rows(l: PcLayout, block: Int = 0, fn: Boolean = false) =
        l.blocks[block].rows.map { r -> r.joinToString(" ") { if (fn) fnName(it) else base(it) } }

    @Test fun tablet() {
        val expected = listOf(
            "Esc F1 F2 F3 F4 F5 F6 F7 F8 F9 F10 F11 F12 PrtSc Ins Del",
            "` 1 2 3 4 5 6 7 8 9 0 - = Bksp",
            "Tab q w e r t y u i o p [ ] \\",
            "Caps a s d f g h j k l ; ' Enter",
            "Shift z x c v b n m , . / RShift Up",
            "Ctrl Fn Super Alt Space AltGr RCtrl Left Down Right",
        )
        assertEquals(expected, rows(PcLayouts.TABLET))
        // narrower than 960 dp, Home, Page Up, Page Down and End are Fn with the arrows
        assertEquals("Left Down Right".split(" ").zip("Home PgDn End".split(" ")), listOf("Left", "Down", "Right").zip(
            PcLayouts.TABLET.blocks[0].rows[5].takeLast(3).map { fnName(it) }))
        assertEquals("PgUp", fnName(PcLayouts.TABLET.blocks[0].rows[4].last()))
    }

    @Test fun tabletNavAddsTheRightColumn() {
        val r = rows(PcLayouts.TABLET_NAV)
        assertEquals(listOf("_ _", "_ Home", "_ PgUp", "_ PgDn", "_ End", "_ _"), r.map { it.substringAfterLast(" ").let { _ -> it.split(" ").takeLast(2).joinToString(" ") } })
        assertEquals(rows(PcLayouts.TABLET), r.map { it.split(" ").dropLast(2).joinToString(" ") })
    }

    @Test fun tabletSplit() {
        val left = listOf(
            "Esc F1 F2 F3 F4 F5 F6 F7", "` 1 2 3 4 5 6", "Tab q w e r t", "Caps a s d f g", "Shift z x c v b", "Ctrl Fn Super Alt Space")
        val right = listOf(
            "F8 F9 F10 F11 F12 PrtSc Ins Del", "7 8 9 0 - = Bksp", "y u i o p [ ] \\", "h j k l ; ' Enter",
            "n m , . / RShift Up", "Space AltGr RCtrl Left Down Right")
        assertEquals(left, rows(PcLayouts.TABLET_SPLIT, 0))
        assertEquals(right, rows(PcLayouts.TABLET_SPLIT, 1))
        assertEquals(8, PcLayouts.TABLET_SPLIT.blocks[0].rows[0].size)
        assertEquals(8, PcLayouts.TABLET_SPLIT.blocks[1].rows[0].size)
        // no right column: Home, Page Up, Page Down and End are Fn with the arrows
        val all = PcLayouts.TABLET_SPLIT.blocks.flatMap { b -> b.rows.flatten() }.map { base(it) }
        assertTrue(listOf("Home", "PgUp", "PgDn", "End").none { it in all })
        assertEquals(listOf("Home", "PgDn", "End"), PcLayouts.TABLET_SPLIT.blocks[1].rows[5].takeLast(3).map { fnName(it) })
    }

    @Test fun phone() {
        val base = listOf(
            "Esc / - Home Up End PgUp",
            "Tab Ctrl Alt Left Down Right PgDn",
            "1 2 3 4 5 6 7 8 9 0",
            "q w e r t y u i o p",
            "_ a s d f g h j k l _",
            "Shift z x c v b n m Bksp",
            "Fn , Space . Enter",
        )
        val fn = listOf(
            "Esc \\ _ Ins Up Del PrtSc",
            "Tab Ctrl Alt Left Down Right Super",
            "F1 F2 F3 F4 F5 F6 F7 F8 F9 F10",
            "F11 F12 ` = [ ] { } | ~",
            "_ ; : ' \" < > ? ! @ _",
            "Caps # $ % ^ & * + Bksp",
            "Fn ( Space ) Enter",
        )
        assertEquals(base, rows(PcLayouts.PHONE))
        assertEquals(fn, rows(PcLayouts.PHONE, fn = true))
        // the keys that need Shift on the active layout
        val p = PcLayouts.PHONE.blocks[0].rows
        assertTrue(p[0][2].fn!!.shift && p[0][2].fn!!.code == 12)
        assertTrue(!p[0][1].fn!!.shift && p[0][1].fn!!.code == 43)
        assertEquals(58, p[5][0].fn!!.code)
        assertEquals(Role.MODIFIER, p[5][0].role)
        assertTrue(PcLayouts.PHONE.blocks[0].rows.all { r -> r.count { it.role != Role.SPACER } <= 10 })
    }

    @Test fun phoneLand() {
        val leftBase = listOf("Esc Tab Ctrl Alt /", "1 2 3 4 5", "q w e r t", "a s d f g", "Shift z x c v", "Space Space")
        val rightBase = listOf("Left Down Up Right Fn", "6 7 8 9 0", "y u i o p", "h j k l - Enter", "b n m , . Bksp", "Space Space")
        val leftFn = listOf("Esc Tab Ctrl Alt \\", "F1 F2 F3 F4 F5", "F11 F12 ` = [", "; : ' \" <", "Caps # $ % ^", "Ins Del")
        val rightFn = listOf("Home PgDn PgUp End Fn", "F6 F7 F8 F9 F10", "] { } | ~", "> ? ! @ _ Enter", "& * + ( ) Bksp", "PrtSc Super")
        val l = PcLayouts.PHONE_LAND
        assertEquals("phone_land", l.id)
        assertEquals(leftBase, rows(l, 0))
        assertEquals(rightBase, rows(l, 1))
        assertEquals(leftFn, rows(l, 0, fn = true))
        assertEquals(rightFn, rows(l, 1, fn = true))
    }

    @Test fun everyPortraitKeyIsReachableInLandscape() {
        fun reach(l: PcLayout) = l.blocks.flatMap { it.rows.flatten() }.filter { it.role != Role.SPACER }
            .flatMap { k -> listOfNotNull(if (k.role == Role.FN) null else k.code to false, k.fn?.let { it.code to it.shift }) }.toSet()
        fun hasFn(l: PcLayout) = l.blocks.flatMap { it.rows.flatten() }.any { it.role == Role.FN }
        val land = reach(PcLayouts.PHONE_LAND)
        val missing = reach(PcLayouts.PHONE) - land
        assertTrue("missing $missing", missing.isEmpty())
        assertTrue(hasFn(PcLayouts.PHONE_LAND))
        // Esc, Tab, Ctrl and Alt are the same under Fn
        val left = PcLayouts.PHONE_LAND.blocks[0].rows[0]
        assertTrue(left.take(4).all { it.fn == null })
    }

    @Test fun pick() {
        assertSame(PcLayouts.PHONE, PcLayouts.pick(411, 411, 869, false))
        assertSame(PcLayouts.PHONE_LAND, PcLayouts.pick(411, 869, 411, false))
        assertSame(PcLayouts.TABLET_NAV, PcLayouts.pick(800, 1280, 800, false))
        assertSame(PcLayouts.TABLET, PcLayouts.pick(800, 800, 1280, false))
        assertSame(PcLayouts.TABLET, PcLayouts.pick(800, 700, 600, false))
        assertSame(PcLayouts.PHONE, PcLayouts.pick(800, 400, 700, false))
        // split: tablets, 900 dp or more, wider than tall
        assertSame(PcLayouts.TABLET_SPLIT, PcLayouts.pick(800, 1280, 800, true))
        assertSame(PcLayouts.TABLET_SPLIT, PcLayouts.pick(800, 900, 600, true))
        assertSame(PcLayouts.TABLET, PcLayouts.pick(800, 899, 600, true))
        assertSame(PcLayouts.TABLET, PcLayouts.pick(800, 800, 1280, true))
        assertSame(PcLayouts.TABLET_NAV, PcLayouts.pick(800, 1000, 1200, true))
        assertSame(PcLayouts.PHONE_LAND, PcLayouts.pick(411, 900, 400, true))
    }

    @Test fun smallLandscapeWindowFallsBackToPhone() {
        assertSame(PcLayouts.PHONE, PcLayouts.pick(411, 500, 350, false))
        assertSame(PcLayouts.PHONE_LAND, PcLayouts.pick(411, 560, 350, false))
    }

    private fun minWidthDp(l: PcLayout, wDp: Int, density: Float = 2f): Float =
        PcGeometry.rects(l, (wDp * density).toInt(), density, "m").minOf { it.w } / density

    @Test fun keysAreWideEnough() {
        assertTrue(minWidthDp(PcLayouts.PHONE, 360) >= 30f)
        assertTrue(minWidthDp(PcLayouts.PHONE_LAND, 640) >= 30f)
        assertTrue(minWidthDp(PcLayouts.TABLET, 600) >= 34f)
        assertTrue(minWidthDp(PcLayouts.TABLET_SPLIT, 900) >= 34f)
        assertTrue(minWidthDp(PcLayouts.TABLET_NAV, 960) >= 34f)
    }

    @Test fun geometryStaysInsideAndSplitLeavesAGap() {
        val d = 2f
        val w = 1800
        val r = PcGeometry.rects(PcLayouts.TABLET_SPLIT, w, d, "m")
        assertTrue(r.all { it.x >= 0f && it.x + it.w <= w && it.y + it.h <= PcGeometry.height(PcLayouts.TABLET_SPLIT, d, "m") })
        val leftEnd = r.filter { it.x < w / 2f }.maxOf { it.x + it.w }
        val rightStart = r.filter { it.x >= w / 2f }.minOf { it.x }
        assertTrue(rightStart - leftEnd >= w / 4f)
    }

    @Test fun heightsGrowWithTheSetting() {
        for (l in listOf(PcLayouts.PHONE, PcLayouts.TABLET)) {
            val s = PcGeometry.height(l, 2f, "s"); val m = PcGeometry.height(l, 2f, "m"); val big = PcGeometry.height(l, 2f, "l")
            assertTrue(s < m && m < big)
        }
        // phone: 6 + 7 x 44 + 6 x 4 + 6 = 344 dp
        assertEquals(688, PcGeometry.height(PcLayouts.PHONE, 2f, "m"))
    }

    @Test fun hitExactAndNearest() {
        val r: List<Placed> = PcGeometry.rects(PcLayouts.PHONE, 720, 2f, "m")
        val a = r[0]
        assertSame(a, PcGeometry.hit(r, a.x + 1, a.y + 1, exact = true))
        // in the gap between two keys: nothing when exact, a neighbour otherwise
        val gapX = a.x + a.w + 1f
        assertNull(PcGeometry.hit(r, gapX, a.y + 1, exact = true))
        assertNotNull(PcGeometry.hit(r, gapX, a.y + 1, exact = false))
        assertNull(PcGeometry.hit(r, 100000f, 100000f, exact = false, reach = 50f))
    }
}
