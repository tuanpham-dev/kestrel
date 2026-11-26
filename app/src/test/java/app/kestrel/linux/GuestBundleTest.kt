package app.kestrel.linux

import app.kestrel.linux.session.GuestBundle
import app.kestrel.linux.session.GuestMesa
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/** The guest bundles' verification (files and symbolic links against the MANIFEST) and pruning, without Android. */
class GuestBundleTest {
    private lateinit var tmp: File

    @Before fun setUp() { tmp = Files.createTempDirectory("kestrel-bundle").toFile() }
    @After fun tearDown() { tmp.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** A bundle folder with a file, a link and a MANIFEST, and its id. */
    private fun bundle(): Pair<File, String> {
        val d = File(tmp, "b").apply { mkdirs() }
        File(d, "lib").mkdirs()
        File(d, "lib/libx.so.0.0.0").writeText("x")
        Files.createSymbolicLink(File(d, "lib/libx.so.0").toPath(), File("libx.so.0.0.0").toPath())
        val m = "${sha(byteArrayOf('x'.code.toByte()))}  ./lib/libx.so.0.0.0\n${sha("libx.so.0.0.0".toByteArray())}  ./lib/libx.so.0\n"
        File(d, "MANIFEST").writeText(m)
        return d to sha(m.toByteArray()).take(16)
    }

    private fun fails(d: File, id: String) = try { GuestBundle.verify(d, id); false } catch (_: java.io.IOException) { true }

    @Test fun intactBundleVerifies() { val (d, id) = bundle(); GuestBundle.verify(d, id) }

    @Test fun otherIdFails() { val (d, _) = bundle(); assertTrue(fails(d, "0000000000000000")) }

    @Test fun changedFileFails() { val (d, id) = bundle(); File(d, "lib/libx.so.0.0.0").writeText("y"); assertTrue(fails(d, id)) }

    @Test fun missingFileFails() { val (d, id) = bundle(); File(d, "lib/libx.so.0.0.0").delete(); assertTrue(fails(d, id)) }

    @Test fun retargetedLinkFails() {
        val (d, id) = bundle()
        File(d, "lib/libx.so.0").delete()
        Files.createSymbolicLink(File(d, "lib/libx.so.0").toPath(), File("other").toPath())
        assertTrue(fails(d, id))
    }

    @Test fun extraFileOrLinkFails() {
        val (d, id) = bundle(); File(d, "extra").writeText("1"); assertTrue(fails(d, id))
        File(d, "extra").delete()
        Files.createSymbolicLink(File(d, "extra").toPath(), File("lib/libx.so.0.0.0").toPath()); assertTrue(fails(d, id))
    }

    @Test fun pruneKeepsCurrentAndInUse() {
        val root = File(tmp, "root").apply { mkdirs() }
        for (n in listOf("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb", "cccccccccccccccc", ".tmp-old")) File(root, n).mkdirs()
        val removed = mutableListOf<String>()
        GuestBundle.prune(root, setOf("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb")) { removed += it.name; it.deleteRecursively() }
        assertEquals(setOf("cccccccccccccccc", ".tmp-old"), removed.toSet())
        assertEquals(setOf("aaaaaaaaaaaaaaaa", "bbbbbbbbbbbbbbbb"), root.list()!!.toSet())
    }

    @Test fun pruneOfMissingRootIsNoop() { GuestBundle.prune(File(tmp, "none"), emptySet()) { fail() } }

    @Test fun mesaVersion() {
        assertNull(GuestMesa.versionOf(tmp))
        File(tmp, "kestrel-mesa.version").writeText("26.2.7-k2\n")
        assertEquals("26.2.7-k2", GuestMesa.versionOf(tmp))
    }
}
