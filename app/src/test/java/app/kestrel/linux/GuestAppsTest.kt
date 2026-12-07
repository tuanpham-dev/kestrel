package app.kestrel.linux

import app.kestrel.linux.window.tryExecPresent
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A desktop file's TryExec: an entry whose absolute TryExec is not a file inside the rootfs is not offered. */
class GuestAppsTest {
    private val root: File = Files.createTempDirectory("rootfs").toFile().also { it.deleteOnExit() }

    private fun put(rel: String) { File(root, rel).also { it.parentFile.mkdirs() }.writeText("#!/bin/sh\n") }

    @Test fun noTryExecOrAProgramNameIsNotChecked() {
        assertTrue(tryExecPresent(root, null))
        assertTrue(tryExecPresent(root, ""))
        assertTrue(tryExecPresent(root, "  "))
        assertTrue(tryExecPresent(root, "kestrel-wine"))
    }

    @Test fun anAbsolutePathInsideTheRootfs() {
        assertFalse(tryExecPresent(root, "/opt/kestrel-windows/bin/kestrel-wine"))
        put("opt/kestrel-windows/bin/kestrel-wine")
        assertTrue(tryExecPresent(root, "/opt/kestrel-windows/bin/kestrel-wine"))
        assertTrue(tryExecPresent(root, " /opt/kestrel-windows/bin/kestrel-wine "))
    }

    @Test fun theHostsOwnFileDoesNotCount() {
        // /bin/sh exists on the computer running the test, never inside the empty rootfs
        assertFalse(tryExecPresent(root, "/bin/sh"))
    }

    @Test fun aFolderIsNotAProgram() {
        File(root, "opt/kestrel-windows/bin").mkdirs()
        assertFalse(tryExecPresent(root, "/opt/kestrel-windows/bin"))
    }

    @Test fun linksAreResolvedInsideTheRootfs() {
        put("opt/kestrel-windows/bin/kestrel-wine")
        File(root, "usr/local/bin").mkdirs()
        // an absolute link target means the rootfs's own file
        Files.createSymbolicLink(File(root, "usr/local/bin/kw").toPath(), File("/opt/kestrel-windows/bin/kestrel-wine").toPath())
        assertTrue(tryExecPresent(root, "/usr/local/bin/kw"))
        // a link to the host's file of a name the rootfs lacks
        Files.createSymbolicLink(File(root, "usr/local/bin/sh").toPath(), File("/bin/sh").toPath())
        assertFalse(tryExecPresent(root, "/usr/local/bin/sh"))
        // a link that climbs out of the rootfs is refused
        Files.createSymbolicLink(File(root, "usr/local/bin/out").toPath(), File("../../../../bin/sh").toPath())
        assertFalse(tryExecPresent(root, "/usr/local/bin/out"))
    }

    @Test fun aMovedBundleHidesTheEntryAndItsReturnShowsIt() {
        put("opt/kestrel-windows/bin/kestrel-wine")
        val t = "/opt/kestrel-windows/bin/kestrel-wine"
        assertTrue(tryExecPresent(root, t))
        assertTrue(File(root, "opt/kestrel-windows").renameTo(File(root, "opt/kestrel-windows.away")))
        assertFalse(tryExecPresent(root, t))
        assertTrue(File(root, "opt/kestrel-windows.away").renameTo(File(root, "opt/kestrel-windows")))
        assertTrue(tryExecPresent(root, t))
    }
}
