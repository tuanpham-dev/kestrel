package app.kestrel.linux

import app.kestrel.linux.session.Driver
import app.kestrel.linux.session.Route
import app.kestrel.linux.session.SessionMode
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File
import java.nio.file.Files

class SessionModeTest {
    private fun tmp(): File = Files.createTempDirectory("sessionmode").toFile()

    @Test fun startFileExactContent() {
        val run = tmp()
        SessionMode.writeStart(run, driver = Driver.TURNIP, root = false, rootfsPath = "/data/user/0/app.kestrel.linux/files/s-x")
        assertEquals("gpu=on\ndriver=turnip\nbackend=trap\nrootfs=/data/user/0/app.kestrel.linux/files/s-x\n", File(run, "session-mode").readText())
    }

    @Test fun startFileGpuOffRoot() {
        val run = tmp()
        SessionMode.writeStart(run, driver = Driver.SOFTWARE, root = true, rootfsPath = "/data/x")
        assertEquals("gpu=off\nbackend=root\nrootfs=/data/x\n", File(run, "session-mode").readText())
    }

    @Test fun startFileGpuOnRoot() {
        val run = tmp()
        SessionMode.writeStart(run, driver = Driver.TURNIP, root = true, rootfsPath = "/data/x")
        assertEquals("gpu=on\ndriver=turnip\nbackend=root\nrootfs=/data/x\n", File(run, "session-mode").readText())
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
        SessionMode.writeStart(run, driver = Driver.TURNIP, root = true, rootfsPath = "/a")
        SessionMode.writeStart(run, driver = Driver.SOFTWARE, root = false, rootfsPath = "/b")
        assertEquals("gpu=off\nbackend=trap\nrootfs=/b\n", File(run, "session-mode").readText())
    }

    @Test fun startFileVenus() {
        val run = tmp()
        SessionMode.writeStart(run, Driver.VENUS, root = false, rootfsPath = "/data/x")
        assertEquals("gpu=on\ndriver=venus\nbackend=trap\nrootfs=/data/x\n", File(run, "session-mode").readText())
    }

    @Test fun startFileSoftwareHasNoDriverLine() {
        val run = tmp()
        SessionMode.writeStart(run, Driver.SOFTWARE, root = false, rootfsPath = "/data/x")
        assertEquals("gpu=off\nbackend=trap\nrootfs=/data/x\n", File(run, "session-mode").readText())
    }

    @Test fun sessionDriverFileExactContent() {
        val run = tmp()
        SessionMode.writeDriver(run, Driver.VENUS, Route.FALLBACK)
        assertEquals("driver=venus\nroute=fallback\n", File(run, "session-driver").readText())
        SessionMode.writeDriver(run, Driver.TURNIP, null)
        assertEquals("driver=turnip\nroute=none\n", File(run, "session-driver").readText())
        SessionMode.writeDriver(run, Driver.SOFTWARE, null)
        assertEquals("driver=software\nroute=none\n", File(run, "session-driver").readText())
    }

    @Test fun readDriverRoundTripsAndAbsentIsSoftware() {
        val run = tmp()
        assertEquals(Driver.SOFTWARE, SessionMode.readDriver(run))
        for (d in Driver.values()) {
            SessionMode.writeDriver(run, d, null)
            assertEquals(d, SessionMode.readDriver(run))
        }
        File(run, "session-driver").writeText("driver=bogus\n")
        assertEquals(Driver.SOFTWARE, SessionMode.readDriver(run))
    }
}
