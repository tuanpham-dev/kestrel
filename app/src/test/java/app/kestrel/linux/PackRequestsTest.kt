package app.kestrel.linux

import app.kestrel.linux.integration.PackRequests
import app.kestrel.linux.packs.PackState
import app.kestrel.linux.packs.Packs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The guest's request for a pack: which lines are taken, and that nothing is ever written through a link the guest planted. */
class PackRequestsTest {
    private lateinit var run: File
    private lateinit var outside: File

    @Before fun setUp() {
        val root = Files.createTempDirectory("packreq").toFile()
        run = File(root, "run").apply { mkdirs() }
        outside = File(root, "outside").apply { mkdirs() }
    }

    @After fun tearDown() { run.parentFile.deleteRecursively() }

    @Test fun onlyTheWindowsPackIsTaken() {
        assertEquals("windows", PackRequests.parse("pack\twindows", true))
        // the images' packs are not the guest's to ask for
        assertNull(PackRequests.parse("pack\tdebian_xfce", true))
        assertNull(PackRequests.parse("pack\tdebian_base", true))
        assertNull(PackRequests.parse("pack\t../windows", true))
        assertNull(PackRequests.parse("pack\twindows\textra", true))
        assertNull(PackRequests.parse("pack", true))
        assertNull(PackRequests.parse("open\twindows", true))
        // the standard build has no packs
        assertNull(PackRequests.parse("pack\twindows", false))
    }

    private fun handover() = PackRequests.Handover(File(run, "pack-handover"))

    @Test fun aLinkInPlaceOfTheFolderIsReplacedNotFollowed() {
        File(outside, "keep.txt").writeText("mine")
        val base = File(run, "pack-handover")
        Files.createSymbolicLink(base.toPath(), outside.toPath())
        val h = handover()
        assertTrue(h.fresh())
        assertTrue(Files.isDirectory(base.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertTrue(h.writeFile("windows.status", "progress 1 2\n"))
        // nothing was written or removed outside
        assertEquals(listOf("keep.txt"), outside.list()!!.toList())
        assertEquals("mine", File(outside, "keep.txt").readText())
        assertEquals("progress 1 2\n", File(base, "windows.status").readText())
    }

    @Test fun aLinkSwappedInAfterTheStartIsNeverWrittenThrough() {
        val base = File(run, "pack-handover")
        val h = handover()
        assertTrue(h.fresh())
        assertTrue(h.writeFile("windows.status", "progress 1 2\n"))
        // the folder is taken away and a link to an outside folder put in its place
        base.deleteRecursively()
        Files.createSymbolicLink(base.toPath(), outside.toPath())
        assertFalse(h.writeFile("windows.status", "ready b1\n"))
        val src = File(outside, "src").apply { writeText("bundle") }
        assertFalse(h.copyFile("b1", src))
        assertEquals(listOf("src"), outside.list()!!.toList())
        // clearing removes the link and nothing behind it
        h.clear()
        assertFalse(Files.exists(base.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals(listOf("src"), outside.list()!!.toList())
        // a fresh folder works again
        assertTrue(h.fresh())
        assertTrue(h.writeFile("windows.status", "x\n"))
    }

    @Test fun aLinkInPlaceOfAFileIsReplacedNotWrittenThrough() {
        val h = handover(); assertTrue(h.fresh())
        val d = File(run, "pack-handover")
        val target = File(outside, "target").apply { writeText("keep") }
        Files.createSymbolicLink(File(d, "windows.status").toPath(), target.toPath())
        assertTrue(h.writeFile("windows.status", "ready b1\n"))
        assertEquals("keep", target.readText())
        assertEquals("ready b1\n", File(d, "windows.status").readText())
        assertFalse(Files.isSymbolicLink(File(d, "windows.status").toPath()))
        // a link planted where the temporary name goes does not matter either
        Files.createSymbolicLink(File(d, ".windows.status.tmp").toPath(), target.toPath())
        assertTrue(h.writeFile("windows.status", "error x\n"))
        assertEquals("keep", target.readText())
    }

    @Test fun aFolderWhereAFileGoesIsReplaced() {
        val h = handover(); assertTrue(h.fresh())
        val d = File(run, "pack-handover")
        File(d, "b1").mkdirs(); File(d, "b1/inner").writeText("x")
        val src = File(outside, "src").apply { writeText("bundle") }
        assertTrue(h.copyFile("b1", src))
        assertEquals("bundle", File(d, "b1").readText())
    }

    @Test fun clearingFollowsNoLink() {
        val h = handover(); assertTrue(h.fresh())
        val d = File(run, "pack-handover")
        File(outside, "keep.txt").writeText("mine")
        Files.createSymbolicLink(File(d, "inside").toPath(), outside.toPath())
        h.clear()
        assertFalse(d.exists())
        assertEquals("mine", File(outside, "keep.txt").readText())
    }

    @Test fun badNamesAreRefused() {
        val h = handover(); assertTrue(h.fresh())
        assertFalse(h.writeFile("../x", "a"))
        assertFalse(h.writeFile("a/b", "a"))
        assertFalse(h.writeFile("..", "a"))
    }

    @Test fun packdoneIsTakenForTheWindowsPackOnly() {
        assertEquals("windows", PackRequests.parseDone("packdone\twindows", true))
        assertNull(PackRequests.parseDone("packdone\tdebian_xfce", true))
        assertNull(PackRequests.parseDone("packdone\twindows", false))
        assertNull(PackRequests.parseDone("pack\twindows", true))
    }

    /** A pack source that lets the test drive the states. */
    private class FakePacks(val bundleFolder: File? = null) : Packs {
        var listener: ((PackState) -> Unit)? = null
        var fetches = 0
        val cancelled = ArrayList<String>()
        val removed = ArrayList<String>()
        override fun images() = emptyList<app.kestrel.linux.create.ImageIndex.Image>()
        override fun fetch(name: String, onState: (PackState) -> Unit) { fetches++; listener = onState }
        override fun cancel(name: String) { cancelled.add(name); listener?.invoke(PackState.Cancelled) }
        override fun folder(name: String) = bundleFolder
        override fun remove(name: String) { removed.add(name) }
    }

    private fun runner(p: FakePacks, free: Long = 1L shl 40) =
        PackRequests.Runner(handover(), { p }, { free }, { _, body -> body() })

    private fun status() = File(run, "pack-handover/windows.status").readText()

    @Test fun aSecondRequestWhileOneRunsMakesTheFolderAgainAndRepeatsTheStatus() {
        val p = FakePacks(); val r = runner(p)
        r.request("windows")
        p.listener!!(PackState.Progress(5, 10))
        assertEquals("progress 5 10\n", status())
        // the guest lost the folder (or never saw the line): it asks again
        File(run, "pack-handover").deleteRecursively()
        r.request("windows")
        assertEquals("progress 5 10\n", status())
        // no second request to Play
        assertEquals(1, p.fetches)
        assertTrue(r.running)
        // and the request goes on
        p.listener!!(PackState.WaitingForWifi)
        assertTrue(status().startsWith("waiting "))
    }

    @Test fun aRequestEndedByAFailureCanBeMadeAgain() {
        val p = FakePacks(); val r = runner(p)
        r.request("windows")
        p.listener!!(PackState.NoConnection("No connection."))
        assertEquals("error No connection.\n", status())
        assertFalse(r.running)
        r.request("windows")
        assertEquals(2, p.fetches)
    }

    @Test fun stoppingCancelsTheRequestAndEmptiesTheFolder() {
        val p = FakePacks(); val r = runner(p)
        r.request("windows")
        p.listener!!(PackState.Progress(1, 2))
        r.stop()
        assertEquals(listOf("windows"), p.cancelled)
        assertFalse(r.running)
        assertFalse(File(run, "pack-handover").exists())
        // the cancelled state that came back for the old request wrote nothing
        assertFalse(File(run, "pack-handover").exists())
        // a new request after the stop is a new one
        r.request("windows")
        assertEquals(2, p.fetches)
        assertEquals("", File(run, "pack-handover").list()!!.joinToString())
        // the new request is cancelled by the next stop, and a stop with nothing running cancels nothing
        r.stop(); r.stop()
        assertEquals(2, p.cancelled.size)
    }

    @Test fun aBundleHandedOverStaysUntilTheGuestSaysDone() {
        val pack = File(outside, "windows").apply { mkdirs() }
        File(pack, "b1").writeText("bundle")
        val p = FakePacks(pack); val r = runner(p)
        r.request("windows")
        p.listener!!(PackState.Ready(pack))
        assertEquals("ready b1\n", status())
        assertEquals("bundle", File(run, "pack-handover/b1").readText())
        assertEquals(listOf("windows"), p.removed)
        r.done()
        assertFalse(File(run, "pack-handover").exists())
    }

    @Test fun anUncollectedHandOverIsRemovedAtStop() {
        val pack = File(outside, "windows").apply { mkdirs() }
        File(pack, "b1").writeText("bundle")
        val p = FakePacks(pack); val r = runner(p)
        r.request("windows")
        p.listener!!(PackState.Ready(pack))
        assertTrue(File(run, "pack-handover/b1").exists())
        r.stop()
        assertFalse(File(run, "pack-handover").exists())
    }

    @Test fun withoutSpaceThePackStaysOnTheDevice() {
        val pack = File(outside, "windows").apply { mkdirs() }
        File(pack, "b1").writeText("bundle")
        val p = FakePacks(pack); val r = runner(p, free = 10)
        r.request("windows")
        p.listener!!(PackState.Ready(pack))
        assertTrue(status().startsWith("error "))
        assertTrue(p.removed.isEmpty())
        assertFalse(File(run, "pack-handover/b1").exists())
    }

    @Test fun statusLines() {
        assertEquals("progress 5 10", PackRequests.statusLine(PackState.Progress(5, 10)))
        assertEquals("waiting Waiting for Wi-Fi", PackRequests.statusLine(PackState.WaitingForWifi))
        assertEquals("needs-foreground", PackRequests.statusLine(PackState.NeedsForeground))
        assertEquals("ready b1", PackRequests.statusLine(PackState.Ready(File("/x")), "b1"))
        assertEquals("error Update Kestrel in Google Play, then try again.", PackRequests.statusLine(PackState.PackUnavailable))
        assertTrue(PackRequests.statusLine(PackState.NoConnection("No connection.")).startsWith("error "))
    }

    @Test fun theBundleIsThePacksOneFile() {
        val pack = File(outside, "windows").apply { mkdirs() }
        File(pack, "bundle.tar.zst").writeText("x")
        assertEquals("bundle.tar.zst", PackRequests.bundleIn(pack)!!.name)
        File(pack, "second").writeText("y")
        assertNull(PackRequests.bundleIn(pack))
    }
}
