package app.kestrel.linux

import app.kestrel.linux.session.SessionMode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionModeTest {
    private fun tmp(): File = Files.createTempDirectory("sessionmode").toFile()

    @Test fun startFileExactContent() {
        val run = tmp()
        SessionMode.writeStart(run, gpu = true, root = false, rootfsPath = "/data/user/0/app.kestrel.linux/files/s-x")
        assertEquals("gpu=on\nbackend=trap\nrootfs=/data/user/0/app.kestrel.linux/files/s-x\n", File(run, "session-mode").readText())
    }

    @Test fun startFileGpuOffRoot() {
        val run = tmp()
        SessionMode.writeStart(run, gpu = false, root = true, rootfsPath = "/data/x")
        assertEquals("gpu=off\nbackend=root\nrootfs=/data/x\n", File(run, "session-mode").readText())
    }

    @Test fun startFileGpuOnRoot() {
        val run = tmp()
        SessionMode.writeStart(run, gpu = true, root = true, rootfsPath = "/data/x")
        assertEquals("gpu=on\nbackend=root\nrootfs=/data/x\n", File(run, "session-mode").readText())
    }

    @Test fun flatpakGpuOnOff() {
        val run = tmp()
        SessionMode.writeFlatpakGpu(run, true)
        assertEquals("on\n", File(run, "flatpak-gpu").readText())
        SessionMode.writeFlatpakGpu(run, false)
        assertEquals("off\n", File(run, "flatpak-gpu").readText())
    }

    @Test fun rewriteReplacesContent() {
        val run = tmp()
        SessionMode.writeStart(run, gpu = true, root = true, rootfsPath = "/a")
        SessionMode.writeStart(run, gpu = false, root = false, rootfsPath = "/b")
        assertEquals("gpu=off\nbackend=trap\nrootfs=/b\n", File(run, "session-mode").readText())
    }
}
