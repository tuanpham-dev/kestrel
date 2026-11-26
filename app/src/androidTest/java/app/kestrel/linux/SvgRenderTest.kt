package app.kestrel.linux

import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.platform.app.InstrumentationRegistry
import app.kestrel.linux.window.SvgRender
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SVG icons drawn on a device. The fixtures are small files that use what real app icons from the Phone's
 * Debian KDE system use and what once drew nothing: "#fff" colours (Blender), numbers with no separator in
 * transforms (Breeze's Calculator, Hardware Info and Spectacle), gradients that inherit from another by href.
 * Both the library and the small fallback renderer must draw each of them, and so must the combination.
 */
class SvgRenderTest {
    private fun asset(name: String) = InstrumentationRegistry.getInstrumentation().context.assets.open("icons/$name").readBytes()

    private val draws: List<Pair<String, (ByteArray, Int) -> Bitmap?>> = listOf(
        "library" to { b, s -> SvgRender.renderLibrary(b, s) },
        "lite" to { b, s -> SvgRender.renderLite(b, s) },
        "final" to { b, s -> SvgRender.render(b, s) })

    private fun each(name: String, size: Int, check: (Bitmap, String) -> Unit) {
        for ((who, draw) in draws) {
            val b = draw(asset(name), size)
            assertNotNull("$who drew $name", b)
            assertEquals(size, b!!.width)
            check(b, "$who $name")
        }
    }

    private fun near(want: Int, got: Int, what: String) {
        for (shift in intArrayOf(16, 8, 0)) {
            val w = (want shr shift) and 0xFF; val g = (got shr shift) and 0xFF
            assertTrue("$what: want ${Integer.toHexString(want)} got ${Integer.toHexString(got)}", Math.abs(w - g) <= 12)
        }
    }

    @Test fun shortHexColoursDraw() = each("short-hex.svg", 64) { b, w ->
        near(0xFFFFFF, b.getPixel(32, 32), "$w centre")
        near(0xE87D0D, b.getPixel(3, 3), "$w corner")
        assertEquals("$w opaque corner", 255, Color.alpha(b.getPixel(3, 3)))
    }

    @Test fun numbersWithoutSeparatorsKeepTheTransform() = each("no-separator.svg", 96) { b, w ->
        assertEquals("$w centre drawn", 255, Color.alpha(b.getPixel(48, 48)))
        assertEquals("$w outside the square", 0, Color.alpha(b.getPixel(2, 2)))
        // the gradient runs from red at the bottom to blue at the top
        assertTrue("$w bottom red", Color.red(b.getPixel(48, 84)) > 150 && Color.blue(b.getPixel(48, 84)) < 100)
        assertTrue("$w top blue", Color.blue(b.getPixel(48, 12)) > 150 && Color.red(b.getPixel(48, 12)) < 100)
    }

    @Test fun cssAndCurrentColour() = each("css-currentcolor.svg", 44) { b, w -> near(0x232629, b.getPixel(22, 22), "$w fill") }

    @Test fun viewBoxOnlyAndEvenOdd() = each("viewbox-only.svg", 48) { b, w ->
        near(0x3584E4, b.getPixel(3, 3), "$w frame")
        assertEquals("$w hole", 0, Color.alpha(b.getPixel(24, 24)))
    }

    @Test fun gzippedSvgDraws() {
        val gz = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(asset("short-hex.svg")) } }.toByteArray()
        near(0xFFFFFF, SvgRender.render(gz, 64)!!.getPixel(32, 32), "svgz centre")
    }

    @Test fun notAnSvgGivesNull() = assertNull(SvgRender.render("not an svg".toByteArray(), 48))

    @Test fun anEmptyDrawingGivesNull() {
        assertNull(SvgRender.render("<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 8 8\"></svg>".toByteArray(), 48))
    }
}
