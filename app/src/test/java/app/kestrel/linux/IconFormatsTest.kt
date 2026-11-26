package app.kestrel.linux

import app.kestrel.linux.window.SvgColor
import app.kestrel.linux.window.SvgCss
import app.kestrel.linux.window.SvgPathData
import app.kestrel.linux.window.SvgTransform
import app.kestrel.linux.window.Xpm
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Android-free parts of the icon formats: SVG path data, colours, transforms, CSS and XPM. */
class IconFormatsTest {
    private fun ops(d: String) = SvgPathData.parse(d).joinToString("") { it.op.toString() }

    @Test fun pathAbsoluteAndRelative() {
        val s = SvgPathData.parse("M10 10 l5 0 L20 20 h-5 v-5 z")
        assertEquals("MLLLLZ", s.joinToString("") { it.op.toString() })
        assertArrayEquals(doubleArrayOf(15.0, 10.0), s[1].v, 1e-9)
        assertArrayEquals(doubleArrayOf(15.0, 20.0), s[3].v, 1e-9)
        assertArrayEquals(doubleArrayOf(15.0, 15.0), s[4].v, 1e-9)
    }

    @Test fun pathImplicitLineAfterMoveAndCompactNumbers() {
        val s = SvgPathData.parse("m1,1 2,2-1.5.5")
        assertEquals("MLL", ops("m1,1 2,2-1.5.5"))
        assertArrayEquals(doubleArrayOf(3.0, 3.0), s[1].v, 1e-9)
        assertArrayEquals(doubleArrayOf(1.5, 3.5), s[2].v, 1e-9)
    }

    @Test fun pathCurvesAndSmoothReflection() {
        val s = SvgPathData.parse("M0 0 C1 1 2 1 3 0 S5 -1 6 0")
        assertEquals("MCC", ops("M0 0 C1 1 2 1 3 0 S5 -1 6 0"))
        // the first control point of S mirrors the last control point of C about (3, 0)
        assertArrayEquals(doubleArrayOf(4.0, -1.0, 5.0, -1.0, 6.0, 0.0), s[2].v, 1e-9)
        assertEquals("MQQ", ops("M0 0 Q1 1 2 0 T4 0"))
    }

    @Test fun pathArcEndsWhereItShould() {
        val s = SvgPathData.parse("M0 0 a5 5 0 0 1 10 0")
        assertTrue(s.size >= 2 && s.drop(1).all { it.op == 'C' })
        val last = s.last().v
        assertEquals(10.0, last[4], 1e-9); assertEquals(0.0, last[5], 1e-9)
        // half a circle bulging up (y negative with sweep=1 in a y-down plane is above)
        assertTrue(s.drop(1).flatMap { listOf(it.v[1], it.v[3]) }.any { it > 1.0 || it < -1.0 })
    }

    @Test fun pathArcFlagsWithoutSeparators() {
        assertEquals("MC", ops("M0 0a1 1 0 1110 0").take(2).let { if (it == "MC") "MC" else it })
    }

    @Test fun pathStopsAtGarbage() {
        assertEquals("ML", ops("M1 1 L2 2 L x"))
        assertEquals("", ops("foo"))
    }

    @Test fun colors() {
        assertEquals(0xFF112233.toInt(), SvgColor.parse("#123"))
        assertEquals(0xFF123456.toInt(), SvgColor.parse("#123456"))
        // hex letters in the short forms (Blender's icon fills with "#fff"; this once threw, so the icon was a letter tile)
        assertEquals(0xFFFFFFFF.toInt(), SvgColor.parse("#fff"))
        assertEquals(0xFFAABBCC.toInt(), SvgColor.parse("#ABC"))
        assertEquals(0x88FF0000.toInt(), SvgColor.parse("#f008"))
        assertEquals(0xFFE87D0D.toInt(), SvgColor.parse("#e87d0d"))
        assertEquals(0x80123456.toInt(), SvgColor.parse("#12345680"))
        assertEquals(0xFFFF8000.toInt(), SvgColor.parse("rgb(255, 128, 0)"))
        assertEquals(0xFF000000.toInt(), SvgColor.parse(" black "))
        assertNull(SvgColor.parse("none")); assertNull(SvgColor.parse("url(#a)")); assertNull(SvgColor.parse("#12")); assertNull(SvgColor.parse("rgb(x,y,z)"))
    }

    @Test fun transforms() {
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 5.0, 6.0), SvgTransform.parse("translate(5,6)"), 1e-9)
        assertArrayEquals(doubleArrayOf(2.0, 0.0, 0.0, 3.0, 0.0, 0.0), SvgTransform.parse("scale(2 3)"), 1e-9)
        // translate then scale: a point is scaled first, then moved
        assertArrayEquals(doubleArrayOf(2.0, 0.0, 0.0, 2.0, 10.0, 0.0), SvgTransform.parse("translate(10) scale(2)"), 1e-9)
        val r = SvgTransform.parse("rotate(90)")
        assertEquals(0.0, r[0], 1e-9); assertEquals(1.0, r[1], 1e-9)
        val rc = SvgTransform.parse("rotate(180, 5, 5)")
        assertEquals(10.0, rc[4], 1e-9); assertEquals(10.0, rc[5], 1e-9)
        assertArrayEquals(SvgTransform.IDENTITY, SvgTransform.parse("matrix(1 2)"), 1e-9)
        assertArrayEquals(doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0), SvgTransform.parse("matrix(1 2 3 4 5 6)"), 1e-9)
    }

    @Test fun transformsWithoutSeparators() {
        // Inkscape writes a negative number right after the previous one; this once left the transform undone (a blank icon)
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, -1004.36), SvgTransform.parse("translate(0-1004.36)"), 1e-9)
        assertArrayEquals(doubleArrayOf(-1.0, 0.0, 0.0, 1.0, 839.14, -40.0), SvgTransform.parse("matrix(-1 0 0 1 839.14-40)"), 1e-9)
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.5, 0.25), SvgTransform.parse("translate(.5.25)"), 1e-9)
        assertArrayEquals(doubleArrayOf(1.0, 0.0, 0.0, 1.0, 1e2, 2.0), SvgTransform.parse("translate(1e2,2)"), 1e-9)
        assertEquals(listOf(0.0, 0.0, 48.0, 48.0), SvgTransform.numbers("0 0 48 48"))
        assertEquals(listOf(0.0, -1.5, 3.0), SvgTransform.numbers("0-1.5,3"))
    }

    @Test fun cssRulesAndDeclarations() {
        val rules = SvgCss.rules("/* c */ .ColorScheme-Text { color:#232629; } .a, path.b { fill:red !important; stroke : blue }")
        assertEquals(2, rules.size)
        assertEquals("#232629", rules[0].props["color"])
        assertEquals("red", rules[1].props["fill"]); assertEquals("blue", rules[1].props["stroke"])
        assertEquals(mapOf("fill" to "#fff", "opacity" to ".5"), SvgCss.declarations("fill:#fff;opacity:.5;"))
        assertTrue(SvgCss.matches(".ColorScheme-Text", "path", null, listOf("ColorScheme-Text")))
        assertTrue(SvgCss.matches("path.b", "path", "x", listOf("b")))
        assertFalse(SvgCss.matches("rect.b", "path", null, listOf("b")))
        assertTrue(SvgCss.matches("#x", "g", "x", emptyList()))
        assertFalse(SvgCss.matches(".a", "g", null, emptyList()))
    }

    @Test fun xpm() {
        val src = """/* XPM */
static char * t_xpm[] = {
"3 2 3 1",
"  c None",
". c #FF0000",
"# c blue",
".#.",
" ##"};"""
        val i = Xpm.decode(src.toByteArray())!!
        assertEquals(3, i.width); assertEquals(2, i.height)
        assertEquals(0xFFFF0000.toInt(), i.argb[0]); assertEquals(0, i.argb[3]); assertEquals(0xFF0000FF.toInt(), i.argb[4])
        assertNull(Xpm.decode("not an xpm".toByteArray()))
        assertNull(Xpm.decode("\"3 2 1 1\",\"a c red\",\"aa\"".toByteArray()))
        assertNotNull(Xpm.decode("\"1 1 1 1\",\"a c #00FF00\",\"a\"".toByteArray()))
    }
}
