package app.kestrel.linux

import app.kestrel.linux.desktop.XCursorTheme
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Xcursor parser and the theme search, in a temp directory tree. */
class XCursorThemeTest {
    /** [images]: (nominal, w, h, hotX, hotY, delay, argb of every pixel) */
    private fun xcur(vararg images: IntArray): ByteArray {
        val size = 16 + 12 * images.size + images.sumOf { 36 + 4 * it[1] * it[2] }
        val b = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x72756358).putInt(16).putInt(0x10000).putInt(images.size)
        var pos = 16 + 12 * images.size
        for (im in images) { b.putInt(0xfffd0002.toInt()).putInt(im[0]).putInt(pos); pos += 36 + 4 * im[1] * im[2] }
        for (im in images) {
            b.putInt(36).putInt(0xfffd0002.toInt()).putInt(im[0]).putInt(1).putInt(im[1]).putInt(im[2]).putInt(im[3]).putInt(im[4]).putInt(im[5])
            repeat(im[1] * im[2]) { b.putInt(im[6]) }
        }
        return b.array()
    }

    private fun img(nominal: Int, w: Int, h: Int, hx: Int, hy: Int, delay: Int, argb: Int) = intArrayOf(nominal, w, h, hx, hy, delay, argb)

    private fun tmp(): File = Files.createTempDirectory("xcur").toFile().also { it.deleteOnExit() }
    private fun put(root: File, path: String, bytes: ByteArray) { File(root, path).also { it.parentFile.mkdirs() }.writeBytes(bytes) }

    @Test fun twoFramesKeepHotspotAndDelays() {
        val f = XCursorTheme.parse(xcur(img(24, 2, 2, 1, 0, 50, 0xFF112233.toInt()), img(24, 2, 2, 0, 1, 80, 0xFF445566.toInt())), 24)!!
        assertEquals(2, f.frames.size)
        assertEquals(1, f.frames[0].hotX); assertEquals(0, f.frames[0].hotY)
        assertEquals(0, f.frames[1].hotX); assertEquals(1, f.frames[1].hotY)
        assertEquals(50, f.frames[0].delayMs); assertEquals(80, f.frames[1].delayMs)
        assertEquals(0xFF112233.toInt(), f.frames[0].argb[0])
    }

    @Test fun picksTheNearestNominalSize() {
        val f = XCursorTheme.parse(xcur(img(24, 1, 1, 0, 0, 0, -1), img(48, 1, 1, 0, 0, 0, -1)), 42)!!
        assertEquals(48, f.nominal)
    }

    @Test fun oversizedImageIsRejected() {
        assertNull(XCursorTheme.parse(xcur(img(257, 257, 1, 0, 0, 0, -1)), 24))
        assertNull(XCursorTheme.parse("garbage".toByteArray(), 24))
    }

    @Test fun inheritanceAndLegacyNamesResolve() {
        val root = tmp(); val home = File(root, "home/u")
        put(root, "usr/share/icons/Mine/index.theme", "[Icon Theme]\nInherits=Base,Other\n".toByteArray())
        put(root, "usr/share/icons/Base/cursors/left_ptr", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        put(root, "usr/share/icons/Mine/cursors/pointer", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        val t = XCursorTheme(root, home, "Mine")
        assertNotNull(t.load("pointer", 24))   // by its own name
        assertNotNull(t.load("default", 24))   // legacy left_ptr, from the inherited theme
        assertNull(t.load("help", 24))
    }

    /** On Android the files directory is reached through a link (/data/user/0 -> /data/data): the directories found are canonical and must load. */
    @Test fun rootReachedThroughALinkLoads() {
        val real = tmp(); val via = File(tmp(), "via")
        Files.createSymbolicLink(via.toPath(), real.toPath())
        put(real, "usr/share/icons/Adwaita/cursors/pointer", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        put(real, "usr/share/icons/Adwaita/cursor.theme", "[Icon Theme]\nInherits=Adwaita\n".toByteArray())
        Files.createDirectories(File(real, "etc/alternatives").toPath())
        Files.createSymbolicLink(File(real, "etc/alternatives/x-cursor-theme").toPath(), File("/usr/share/icons/Adwaita/cursor.theme").toPath())
        Files.createDirectories(File(real, "usr/share/icons/default").toPath())
        Files.createSymbolicLink(File(real, "usr/share/icons/default/index.theme").toPath(), File("/etc/alternatives/x-cursor-theme").toPath())
        assertNotNull(XCursorTheme(via, File(via, "home/u"), "default").load("pointer", 24))
    }

    @Test fun defaultThemeIsTheLastResort() {
        val root = tmp()
        put(root, "usr/share/icons/default/cursors/xterm", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        assertNotNull(XCursorTheme(root, File(root, "home/u"), "Missing").load("text", 24))
    }

    @Test fun linksInsideTheRootResolveAndOutsideAreIgnored() {
        val root = tmp(); val outside = tmp(); val home = File(root, "home/u")
        put(root, "usr/share/icons/real/cursors/left_ptr", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        // an absolute link is relative to the root
        File(root, "usr/share/icons/Abs").mkdirs()
        Files.createSymbolicLink(File(root, "usr/share/icons/Abs/cursors").toPath(), File("/usr/share/icons/real/cursors").toPath())
        assertNotNull(XCursorTheme(root, home, "Abs").load("default", 24))
        // a link that leaves the root is ignored
        put(outside, "cursors/left_ptr", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        File(root, "usr/share/icons/Out").mkdirs()
        Files.createSymbolicLink(File(root, "usr/share/icons/Out/cursors").toPath(), File(outside, "cursors").toPath())
        // "..": more of them than the root has
        Files.createSymbolicLink(File(root, "usr/share/icons/Up").toPath(), File("../../../../../../../../" + outside.path.trimStart('/')).toPath())
        assertNull(XCursorTheme(root, home, "Out").load("default", 24))
        assertNull(XCursorTheme(root, home, "Up").load("default", 24))
        assertTrue(true)
    }

    @Test fun nominalSizeZeroOrOutOfRangeIsIgnored() {
        assertNull(XCursorTheme.parse(xcur(img(0, 2, 2, 0, 0, 0, -1)), 24))
        assertNull(XCursorTheme.parse(xcur(img(513, 2, 2, 0, 0, 0, -1)), 24))
        assertNull(XCursorTheme.parse(xcur(img(-5, 2, 2, 0, 0, 0, -1)), 24))
        // the usable image wins over a bad one, even when the bad one is nearer to the wanted size
        val f = XCursorTheme.parse(xcur(img(0, 2, 2, 0, 0, 0, -1), img(32, 2, 2, 0, 0, 0, -1)), 1)!!
        assertEquals(32, f.nominal)
    }

    @Test fun repeatedEntriesAreCapped() {
        // the same image 1000 times: 128 frames at most
        val one = xcur(img(24, 4, 4, 0, 0, 10, -1))
        val n = 1000
        val b = ByteBuffer.allocate(16 + 12 * n + 36 + 4 * 16).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(0x72756358).putInt(16).putInt(0x10000).putInt(n)
        val pos = 16 + 12 * n
        repeat(n) { b.putInt(0xfffd0002.toInt()).putInt(24).putInt(pos) }
        b.put(one, 16 + 12, 36 + 4 * 16)
        val f = XCursorTheme.parse(b.array(), 24)!!
        assertEquals(128, f.frames.size)
        // many big frames: capped by the total pixel count
        val big = (0 until 40).map { img(24, 256, 256, 0, 0, 10, -1) }.toTypedArray()
        val g = XCursorTheme.parse(xcur(*big), 24)!!
        assertTrue(g.frames.size in 1..31)
    }

    @Test fun delaysAreClamped() {
        val f = XCursorTheme.parse(xcur(img(24, 1, 1, 0, 0, Int.MAX_VALUE, -1), img(24, 1, 1, 0, 0, -7, -1)), 24)!!
        assertEquals(10_000, f.frames[0].delayMs)
        assertEquals(0, f.frames[1].delayMs)
    }

    @Test fun scaledSizeIsClamped() {
        assertEquals(512f, 256 * XCursorTheme.clampScale(100f, 256, 100), 0.01f)
        assertEquals(2f, XCursorTheme.clampScale(2f, 24, 24), 0f)
    }

    @Test fun outOfRangePositionIsRejected() {
        val ok = xcur(img(24, 2, 2, 0, 0, 0, -1))
        for (pos in listOf(-1, 16, 1_000_000, Int.MAX_VALUE, ok.size - 10)) {
            val bad = ok.copyOf()
            ByteBuffer.wrap(bad).order(ByteOrder.LITTLE_ENDIAN).putInt(16 + 8, pos)
            assertNull("position $pos", XCursorTheme.parse(bad, 24))
        }
        // a chunk that says another nominal size than its table entry
        val liar = ok.copyOf()
        ByteBuffer.wrap(liar).order(ByteOrder.LITTLE_ENDIAN).putInt(16 + 12 + 8, 48)
        assertNull(XCursorTheme.parse(liar, 24))
        // a count the file cannot hold
        val many = ok.copyOf()
        ByteBuffer.wrap(many).order(ByteOrder.LITTLE_ENDIAN).putInt(12, 4096)
        assertNull(XCursorTheme.parse(many, 24))
    }

    @Test fun inheritsLoopEnds() {
        val root = tmp()
        put(root, "usr/share/icons/A/index.theme", "[Icon Theme]\nInherits=B\n".toByteArray())
        put(root, "usr/share/icons/B/index.theme", "[Icon Theme]\nInherits=A,C\n".toByteArray())
        put(root, "usr/share/icons/C/cursors/left_ptr", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        val t = XCursorTheme(root, File(root, "home/u"), "A")
        assertNotNull(t.load("default", 24))
        assertNull(t.load("help", 24))
        // a theme that names itself, and a chain longer than the depth limit
        put(root, "usr/share/icons/S/index.theme", "[Icon Theme]\nInherits=S\n".toByteArray())
        assertNull(XCursorTheme(root, File(root, "home/u"), "S").load("default", 24))
        for (i in 0 until 8) put(root, "usr/share/icons/L$i/index.theme", "[Icon Theme]\nInherits=L${i + 1}\n".toByteArray())
        put(root, "usr/share/icons/L8/cursors/left_ptr", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        assertNull(XCursorTheme(root, File(root, "home/u"), "L0").load("default", 24))
    }

    @Test fun missingShapeIsLookedUpOnce() {
        val root = tmp()
        put(root, "usr/share/icons/T/cursors/left_ptr", xcur(img(24, 1, 1, 0, 0, 0, -1)))
        val t = XCursorTheme(root, File(root, "home/u"), "T")
        repeat(5) { assertNull(t.load("help", 24)) }
        assertEquals(1, t.lookups)
        assertNotNull(t.load("default", 24))
        assertEquals(2, t.lookups)
        // a size change does not search again for what is not there
        assertNull(t.load("help", 48))
        assertEquals(2, t.lookups)
    }
}
