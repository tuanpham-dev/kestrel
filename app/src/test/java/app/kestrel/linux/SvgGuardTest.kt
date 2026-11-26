package app.kestrel.linux

import app.kestrel.linux.window.SvgGuard
import app.kestrel.linux.window.Xpm
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a guest's SVG or XPM must pass before a renderer sees it (no Android classes). */
class SvgGuardTest {
    private fun ok(s: String) = SvgGuard.check(s.toByteArray()) != null

    @Test fun plainSvgPasses() = assertTrue(ok("""<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 10 10"><g><rect width="5" height="5"/></g></svg>"""))

    @Test fun doctypeAndEntityAreRejected() {
        assertTrue(!ok("""<!DOCTYPE svg [<!ENTITY a "x">]><svg/>"""))
        assertTrue(!ok("""<!doctype svg SYSTEM "x.dtd"><svg/>"""))
        assertTrue(!ok("""<svg><!ENTITY a "x"></svg>"""))
    }

    @Test fun doctypeInUtf16AndBomIsRejected() {
        val doc = """<!DOCTYPE svg [<!ENTITY a "x">]><svg/>"""
        val le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + doc.toByteArray(Charsets.UTF_16LE)
        val be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + doc.toByteArray(Charsets.UTF_16BE)
        val bom8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + doc.toByteArray()
        for (b in listOf(le, be, bom8, doc.toByteArray(Charsets.UTF_16LE), doc.toByteArray(Charsets.UTF_16BE))) assertNull(SvgGuard.check(b))
    }

    @Test fun cleanUtf16WithBomPasses() {
        val b = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "<svg><rect/></svg>".toByteArray(Charsets.UTF_16LE)
        assertNotNull(SvgGuard.check(b))
    }

    @Test fun utf32AndLegacyCodePagesAreRejected() {
        assertNull(SvgGuard.check("<svg/>".toByteArray(Charsets.UTF_16LE).let { byteArrayOf(0x3C, 0, 0, 0) + it }))
        assertTrue(!ok("""<?xml version="1.0" encoding="cp037"?><svg/>"""))
        assertTrue(ok("""<?xml version="1.0" encoding="UTF-8"?><svg/>"""))
    }

    @Test fun deepNestingIsRejectedWithoutRecursion() {
        val n = 200_000
        val s = "<svg>" + "<g>".repeat(n) + "</g>".repeat(n) + "</svg>"
        assertTrue(!ok(s))
        assertTrue(ok("<svg>" + "<g>".repeat(30) + "</g>".repeat(30) + "</svg>"))
    }

    @Test fun tooManyElementsAreRejected() {
        assertTrue(!ok("<svg>" + "<rect/>".repeat(SvgGuard.MAX_ELEMENTS + 1) + "</svg>"))
    }

    /** Two `use` per level, 39 deep: 2^39 drawings from 80 elements. */
    @Test fun aUseBombIsRejected() {
        val sb = StringBuilder("<svg><defs><g id=\"l0\"><rect width=\"1\" height=\"1\"/></g>")
        for (i in 1..39) sb.append("<g id=\"l$i\"><use href=\"#l${i - 1}\"/><use xlink:href=\"#l${i - 1}\"/></g>")
        sb.append("</defs><use href=\"#l39\"/></svg>")
        assertTrue(!ok(sb.toString()))
    }

    @Test fun aSmallUseChainPassesAndALoopIsRejected() {
        assertTrue(ok("""<svg><defs><g id="a"><rect/></g></defs><use href="#a"/><use href="#a"/></svg>"""))
        assertTrue(!ok("""<svg><g id="a"><use href="#b"/></g><g id="b"><use href="#a"/></g></svg>"""))
        assertTrue(!ok("""<svg><g id="a"><use href="#a"/></g></svg>"""))
    }

    @Test fun xpmWithAMegabyteOfTextDoesNotOverflowTheStack() {
        val body = "a".repeat(1_000_000)
        val text = "/* XPM */\nstatic char *x[] = {\n\"2 2 1 1\",\n\"a c red\",\n\"$body\",\n\"aa\"\n};"
        Xpm.decode(text.toByteArray(Charsets.ISO_8859_1)) // returns or null, but no StackOverflowError
        assertTrue(Xpm.quoted("\"a\\\"b\" \"c\"") == listOf("a\\\"b", "c"))
    }
}
