package app.kestrel.linux

import app.kestrel.linux.session.GuestDesktop
import app.kestrel.linux.session.Systems
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** `desktopPresent` follows what the session starts (as kestrel-desktopd does), and the session-state line parses. */
class DesktopPresentTest {
    private lateinit var root: File
    @Before fun setUp() { root = Files.createTempDirectory("kestrel-present").toFile() }
    @After fun tearDown() { root.deleteRecursively() }
    private fun touch(vararg rel: String) = rel.forEach { File(root, it).apply { parentFile.mkdirs(); writeText("") } }

    @Test fun xfceNeedsOnlyTheSettingsDaemonWithTheShellOn() {
        touch("usr/bin/xfsettingsd")
        assertFalse(Systems.desktopPresent(root, "xfce"))
        assertTrue(Systems.desktopPresent(root, "xfce", shell = true))
        touch("usr/bin/xfce4-panel")
        assertFalse(Systems.desktopPresent(root, "xfce"))
        touch("usr/bin/xfdesktop")
        assertTrue(Systems.desktopPresent(root, "xfce"))
    }

    @Test fun xfceWithoutTheSettingsDaemonIsAbsent() {
        touch("usr/bin/xfce4-panel", "usr/bin/xfdesktop")
        assertFalse(Systems.desktopPresent(root, "xfce"))
        assertFalse(Systems.desktopPresent(root, "xfce", shell = true))
    }

    @Test fun gnomeNeedsAViewer() {
        touch("usr/bin/gnome-shell")
        // not a dpkg system: the version is unknown, the shell counts
        assertTrue(Systems.desktopPresent(root, "gnome"))
        touch("var/lib/dpkg/status")
        File(root, "var/lib/dpkg/status").writeText("Package: gnome-shell\nVersion: 1:51.1-2\n\nPackage: x\nVersion: 3\n")
        assertFalse(Systems.desktopPresent(root, "gnome"))
        touch("usr/libexec/mutter-devkit")
        assertTrue(Systems.desktopPresent(root, "gnome"))
    }

    @Test fun gnomeBefore51KeepsNested() {
        touch("usr/bin/gnome-shell")
        File(root, "var/lib/dpkg/status").apply { parentFile.mkdirs(); writeText("Package: gnome-shell\nStatus: install ok installed\nVersion: 47.2-1\n") }
        assertTrue(Systems.desktopPresent(root, "gnome"))
        val arch = File(root, "usr/lib/aarch64-linux-gnu/mutter-devkit").apply { parentFile.mkdirs(); writeText("") }
        assertTrue(arch.exists()); assertTrue(Systems.desktopPresent(root, "gnome"))
        assertEquals(51, Systems.gnomeShellMajorOf(listOf("Package: gnome-shell", "Version: 51~beta-1")))
        assertNull(Systems.gnomeShellMajorOf(listOf("Package: other", "Version: 5")))
    }

    @Test fun plasmaNeedsItsSession() {
        assertFalse(Systems.desktopPresent(root, "plasma"))
        touch("usr/bin/startplasma-wayland")
        assertTrue(Systems.desktopPresent(root, "plasma-apps"))
    }

    @Test fun sessionStateParses() {
        assertEquals(GuestDesktop.Started("xfce"), GuestDesktop.parse("desktop xfce\n"))
        assertEquals(GuestDesktop.None, GuestDesktop.parse("none\n"))
        assertEquals(GuestDesktop.Failed("user kestrel is missing from /etc/passwd"), GuestDesktop.parse("failed user kestrel is missing from /etc/passwd\n"))
        assertEquals(GuestDesktop.Failed("The desktop could not be started."), GuestDesktop.parse("failed"))
        assertNull(GuestDesktop.parse(null))
        assertNull(GuestDesktop.parse(""))
        assertNull(GuestDesktop.parse("desktop"))
        assertNull(GuestDesktop.parse("something else"))
    }
}
