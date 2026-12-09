package app.kestrel.linux

import app.kestrel.linux.install.LinkRecords
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Hard-link records of a system unpacked into `<id>-new` and renamed: retargeted, never followed out. */
class LinkRecordsTest {
    private lateinit var files: File
    @Before fun setUp() { files = Files.createTempDirectory("kestrel-l2s").toFile() }
    @After fun tearDown() { files.deleteRecursively() }

    private fun link(at: File, target: String) { at.parentFile.mkdirs(); Files.createSymbolicLink(at.toPath(), File(target).toPath()) }
    private fun target(f: File) = Files.readSymbolicLink(f.toPath()).toString()

    /** A system `s-a` as the runtime wrote it into `s-a-new`, then renamed. */
    private fun restored(): File {
        val nw = File(files, "s-a-new")
        File(nw, ".l2s").mkdirs()
        File(nw, ".l2s/.l2s.10.0002").writeText("data")
        link(File(nw, ".l2s/.l2s.10"), "$nw/.l2s/.l2s.10.0002")
        link(File(nw, "usr/bin/x"), "$nw/.l2s/.l2s.10")
        link(File(nw, "usr/bin/y"), "$nw/.l2s/.l2s.10")
        link(File(nw, "usr/bin/plain"), "/usr/bin/other")          // an ordinary absolute link stays
        link(File(nw, "usr/bin/out"), "$files/other/.l2s.9")          // a record under no old folder stays
        assertTrue(nw.renameTo(File(files, "s-a")))
        return File(files, "s-a")
    }

    @Test fun retargetsRecordsToTheFinalFolder() {
        val root = restored()
        val n = LinkRecords.retarget(root, "s-a-new", root)
        assertEquals(3, n)
        assertEquals("$root/.l2s/.l2s.10", target(File(root, "usr/bin/x")))
        assertEquals("$root/.l2s/.l2s.10.0002", target(File(root, ".l2s/.l2s.10")))
        assertEquals("/usr/bin/other", target(File(root, "usr/bin/plain")))
        assertEquals("$files/other/.l2s.9", target(File(root, "usr/bin/out")))
        assertEquals("data", File(root, "usr/bin/x").readText())   // resolves again
    }

    @Test fun repairFixesAStaleSystemOnceAndLeavesACleanOneAlone() {
        val root = restored()
        assertEquals(3, LinkRecords.repair(root))
        assertEquals(0, LinkRecords.repair(root))
        assertEquals("data", File(root, "usr/bin/y").readText())
    }

    @Test fun matchesTheFolderUnderAnotherPathOfTheSameData() {
        val root = restored()
        val other = File(files, "alias"); other.mkdirs()
        link(File(root, "usr/bin/z"), "$other/s-a-new/.l2s/.l2s.10")   // written under a different path to the same folder
        assertEquals(4, LinkRecords.retarget(root, "s-a-new", root))
        assertEquals("$root/.l2s/.l2s.10", target(File(root, "usr/bin/z")))
    }

    @Test fun doesNotFollowASymlinkOutOfTheSystem() {
        val root = restored()
        val outside = File(files, "outside"); outside.mkdirs()
        link(File(outside, "hidden"), "${files}/s-a-new/.l2s/.l2s.10")
        link(File(root, "escape"), outside.path)                   // a folder link out of the system
        LinkRecords.repair(root)
        assertEquals("${files}/s-a-new/.l2s/.l2s.10", target(File(outside, "hidden")))
    }

    @Test fun noStoreMeansNothingToRepair() {
        val root = File(files, "s-b"); root.mkdirs()
        assertEquals(0, LinkRecords.repair(root))
    }
}
