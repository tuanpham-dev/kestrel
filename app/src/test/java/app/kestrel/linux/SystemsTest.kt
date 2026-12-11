package app.kestrel.linux

import app.kestrel.linux.session.Creating
import app.kestrel.linux.session.InstallFailure
import app.kestrel.linux.session.LegacyGlobals
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SystemInfo
import app.kestrel.linux.session.Systems
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The systems store on a temporary `files` directory (no Android): IDs, metadata, adoption, migration. */
class SystemsTest {
    private lateinit var files: File
    private fun systems() = Systems(files) { File(it, "usr/sbin/kestrel-init").exists() }

    @Before fun setUp() { files = Files.createTempDirectory("kestrel-systems").toFile() }
    @After fun tearDown() { files.deleteRecursively() }

    /** A fake installed system: kestrel-init, an os-release and the desktop value. */
    private fun fake(folder: String, pretty: String?, id: String = "debian", version: String = "13", desktop: String? = null) {
        val root = File(files, folder)
        File(root, "usr/sbin").mkdirs(); File(root, "usr/sbin/kestrel-init").writeText("")
        File(root, "etc/kestrel").mkdirs()
        val lines = listOfNotNull(pretty?.let { "PRETTY_NAME=\"$it\"" }, "ID=$id", "VERSION_ID=\"$version\"")
        File(root, "etc/os-release").writeText(lines.joinToString("\n") + "\n")
        if (desktop != null) File(root, "etc/kestrel/desktop").writeText("$desktop\n")
    }

    @Test fun listHidesButKeepsMetadataOfAFolderRemovedByHand() {
        val s = systems()
        fake("s-aaaaaaaaaaaa", "Kept")
        s.save(SystemInfo(id = "s-aaaaaaaaaaaa", name = "Kept"))
        s.save(SystemInfo(id = "s-bbbbbbbbbbbb", name = "Orphan"))
        s.save(SystemInfo(id = "s-cccccccccccc", name = "Creating", create = Creating(stage = "download")))
        assertEquals(listOf("s-aaaaaaaaaaaa", "s-cccccccccccc"), s.list().map { it.id }.sorted())
        // listing never deletes: that is pruneOrphans, at start-up
        assertNotNull(s.load("s-bbbbbbbbbbbb"))
    }

    @Test fun pruneOrphansDeletesOnlyWhatIsTrulyGone() {
        val s = systems()
        fake("s-aaaaaaaaaaaa", "Kept")
        s.save(SystemInfo(id = "s-aaaaaaaaaaaa", name = "Kept"))
        s.save(SystemInfo(id = "s-bbbbbbbbbbbb", name = "Orphan"))
        s.save(SystemInfo(id = "s-cccccccccccc", name = "Creating", create = Creating(stage = "download")))
        s.save(SystemInfo(id = "s-dddddddddddd", name = "Busy"))
        s.pruneOrphans { it == "s-dddddddddddd" }
        assertNull(s.load("s-bbbbbbbbbbbb"))
        assertFalse(File(files, "systems/s-bbbbbbbbbbbb").exists())
        for (id in listOf("s-aaaaaaaaaaaa", "s-cccccccccccc", "s-dddddddddddd")) assertNotNull(id, s.load(id))
    }

    @Test fun aFolderThatIsNotASystemKeepsItsMetadataAndItsCard() {
        val s = systems()
        // present but broken (no kestrel-init), or mid-swap, or only its state is left
        File(files, "s-aaaaaaaaaaaa").mkdirs()
        File(files, "s-bbbbbbbbbbbb-new").mkdirs()
        File(files, "state-s-cccccccccccc").mkdirs()
        File(files, "s-dddddddddddd-old").mkdirs()
        for (c in "abcd") s.save(SystemInfo(id = "s-${c.toString().repeat(12)}", name = "Sys $c"))
        assertEquals(4, s.list().size)
        s.pruneOrphans()
        assertEquals(4, s.list().size)
        for (c in "abcd") assertNotNull(s.load("s-${c.toString().repeat(12)}"))
    }

    @Test fun aFailedListingDeletesNothing() {
        // `files` is not a directory, so listFiles() is null
        val plain = File.createTempFile("kestrel-not-a-dir", "")
        try {
            val s = Systems(plain) { false }
            val meta = File(plain, "systems/s-aaaaaaaaaaaa/meta.json")
            assertFalse(meta.exists())
            s.pruneOrphans()
            assertTrue(s.list().isEmpty())
            // and a failing `systems` listing: metadata exists in files/systems but it cannot be listed
            val ok = systems()
            ok.save(SystemInfo(id = "s-bbbbbbbbbbbb", name = "x"))
            val dir = File(files, "systems")
            dir.setReadable(false)
            try {
                if (dir.listFiles() == null) { ok.pruneOrphans(); dir.setReadable(true); assertNotNull(ok.load("s-bbbbbbbbbbbb")) }
            } finally { dir.setReadable(true) }
        } finally { plain.delete() }
    }

    @Test fun idValidity() {
        assertTrue(Paths.validName("s-0123456789ab"))
        assertTrue(Paths.validName("guest"))
        assertTrue(Paths.validName("sys-fedora-45"))
        for (bad in listOf("s-0123456789a", "s-0123456789abc", "s-0123456789AB", "s-0123456789ag", "s-../etc/pass", "../guest", "", "systems", "s-0123456789ab-new", "sys-x.dead"))
            assertFalse("'$bad' must be refused", Paths.validName(bad))
    }

    @Test fun newIdsAreValidAndDistinct() {
        val s = systems()
        val ids = (0 until 200).map { s.newId() }
        assertEquals(200, ids.toSet().size)
        assertTrue(ids.all { Paths.validName(it) && it.startsWith("s-") && it.length == 14 })
    }

    @Test fun metadataRoundTrip() {
        val s = systems()
        val id = s.newId()
        val info = SystemInfo(
            id, "Debian \"work\"\né", "debian", "13", 1.75f, false, "apps", true, "plasma", true, 1700000000000L,
            Creating("unpack", 12, 99, "https://x/", "debian13", "plasma", true, true, "ana", false, "no space"),
        )
        s.save(info)
        assertEquals(info, s.load(id))
        // a creation without a rootfs is listed, with its progress
        assertEquals(listOf(info), s.list())
        val plain = info.copy(scale = null, create = null, pendingDesktop = null)
        s.save(plain)
        assertEquals(plain, s.load(id))
        // metadata without a rootfs and without a creation is a leftover, not a system
        assertTrue(s.list().isEmpty())
    }

    @Test fun keyboardModeRoundTripsAndDefaultsToLift() {
        val s = systems()
        val id = s.newId()
        val info = SystemInfo(id, "K")
        assertEquals("lift", info.keyboardMode)
        for (m in listOf("zoom", "lift", "resize")) { s.save(info.copy(keyboardMode = m)); assertEquals(m, s.load(id)!!.keyboardMode) }
        // an unknown value from a newer version reads as the default
        s.save(info.copy(keyboardMode = "float")); assertEquals("lift", s.load(id)!!.keyboardMode)
    }

    @Test fun touchFriendlyDefaultsOffAndRoundTrips() {
        val s = systems()
        val id = s.newId()
        val info = SystemInfo(id, "T")
        assertEquals(false, info.touchFriendly)
        s.save(info); assertEquals(false, s.load(id)!!.touchFriendly)
        s.save(info.copy(touchFriendly = true)); assertEquals(true, s.load(id)!!.touchFriendly)
    }

    @Test fun touchFriendlyMissingFromMetadataReadsOff() {
        val s = systems()
        val id = s.newId()
        val f = s.metaFile(id)
        f.parentFile!!.mkdirs()
        // metadata written before the key existed
        f.writeText("""{"v":1,"id":"$id","name":"Old","distro":"debian","version":"13","gpu":true,"keyboardMode":"zoom"}""")
        val info = s.load(id)!!
        assertEquals(false, info.touchFriendly)
        assertEquals("zoom", info.keyboardMode)
        // a wrong type reads as off too
        f.writeText("""{"v":1,"id":"$id","name":"Old","touchFriendly":"yes"}""")
        assertEquals(false, s.load(id)!!.touchFriendly)
    }

    @Test fun flatpakGpuDefaultsOnAndRoundTrips() {
        val s = systems()
        val id = s.newId()
        val info = SystemInfo(id, "F")
        assertEquals(true, info.flatpakGpu)
        s.save(info); assertEquals(true, s.load(id)!!.flatpakGpu)
        s.save(info.copy(flatpakGpu = false)); assertEquals(false, s.load(id)!!.flatpakGpu)
    }

    @Test fun flatpakGpuMissingFromMetadataReadsOn() {
        val s = systems()
        val id = s.newId()
        val f = s.metaFile(id)
        f.parentFile!!.mkdirs()
        // metadata written before the key existed
        f.writeText("""{"v":1,"id":"$id","name":"Old","distro":"debian","version":"13","gpu":true}""")
        assertEquals(true, s.load(id)!!.flatpakGpu)
        // a wrong type reads as on too
        f.writeText("""{"v":1,"id":"$id","name":"Old","flatpakGpu":"no"}""")
        assertEquals(true, s.load(id)!!.flatpakGpu)
    }

    @Test fun touchFriendlyOfACreatedSystemSurvivesTheCreation() {
        val s = systems()
        val id = s.newId()
        // the wizard's SystemInfo (WizardActivity): touchFriendly on, creation under way
        s.save(SystemInfo(id = id, name = "New", distro = "debian", created = 1L, touchFriendly = true, create = Creating(stage = "manifest")))
        assertEquals(true, s.load(id)!!.touchFriendly)
        // the stages and the end of the creation copy the record
        s.update(id) { it.copy(create = it.create!!.copy(stage = "download", done = 5)) }
        assertEquals(true, s.load(id)!!.touchFriendly)
        fake(id, "New")
        s.update(id) { it.copy(create = null, version = "13") }
        assertEquals(true, s.load(id)!!.touchFriendly)
        // a system adopted from a folder, or made by the installer's older path, starts off
        fake("guest", "Debian GNU/Linux 13 (trixie)")
        assertEquals(false, s.get("guest")!!.touchFriendly)
        assertEquals(false, SystemInfo("s-aaaaaaaaaaaa", "Fedora", "fedora", created = 2L).touchFriendly)
    }

    @Test fun installFailureRoundTrip() {
        val s = systems()
        val id = s.newId()
        val info = SystemInfo(id, "Fedora", "fedora", "45", installFailure = InstallFailure("plasma", "No internet connection: the download stopped at 12 MB.", 12_000_000L))
        s.save(info)
        assertEquals(info, s.load(id))
        s.save(info.copy(installFailure = null))
        assertNull(s.load(id)!!.installFailure)
    }

    @Test fun updateChangesOnlyThatSystem() {
        fake("guest", "Debian GNU/Linux 13 (trixie)"); fake("sys-fedora-45", "Fedora Linux 45", "fedora", "45")
        val s = systems()
        s.list()
        s.update("guest") { it.copy(scale = 2f, gpu = false) }
        assertEquals(2f, s.load("guest")!!.scale)
        assertNull(s.load("sys-fedora-45")!!.scale)
        assertTrue(s.load("sys-fedora-45")!!.gpu)
        assertNull(s.update("sys-nothere") { it })
    }

    @Test fun unreadableMetadataIsNull() {
        val f = systems().metaFile("guest"); f.parentFile!!.mkdirs(); f.writeText("{\"v\":1,")
        assertNull(systems().load("guest"))
    }

    @Test fun legacyAdoptionNaming() {
        fake("guest", "Debian GNU/Linux 13 (trixie)")
        fake("sys-fedora-45", "Fedora Linux 45 (Forty Five)", "fedora", "45")
        fake("sys-noname", null, "arch", "")
        File(files, "sys-noname/etc/os-release").delete()           // no os-release at all: the folder name stays
        val list = systems().list()
        assertEquals(listOf("guest", "sys-fedora-45", "sys-noname").sorted(), list.map { it.id }.sorted())
        val byId = list.associateBy { it.id }
        assertEquals("Debian GNU/Linux 13 (trixie)", byId["guest"]!!.name)
        assertEquals("debian", byId["guest"]!!.distro); assertEquals("13", byId["guest"]!!.version)
        assertEquals("Fedora Linux 45 (Forty Five)", byId["sys-fedora-45"]!!.name)
        assertEquals("sys-noname", byId["sys-noname"]!!.name)
        // adopted once: its metadata is on disk now, and a changed os-release does not rename it
        assertNotNull(systems().load("guest"))
        File(files, "guest/etc/os-release").writeText("PRETTY_NAME=\"Other\"\n")
        assertEquals("Debian GNU/Linux 13 (trixie)", systems().list().first { it.id == "guest" }.name)
        // folders that are not systems are ignored
        File(files, "download/x").mkdirs(); File(files, "logs").mkdirs(); File(files, "state-guest").mkdirs()
        assertEquals(3, systems().list().size)
    }

    @Test fun parseDesktopReadsLegacyValues() {
        assertEquals("plasma" to true, Systems.parseDesktop("plasma-apps\n"))
        assertEquals("gnome" to true, Systems.parseDesktop("gnome-apps"))
        assertEquals("xfce" to true, Systems.parseDesktop("touch"))
        assertEquals("plasma" to false, Systems.parseDesktop("plasma"))
        assertEquals("xfce" to false, Systems.parseDesktop("xfce"))
        assertEquals("xfce" to false, Systems.parseDesktop("whatever"))
    }

    @Test fun migrationCopiesGlobalsAndReadsDesktopValues() {
        fake("guest", "Debian GNU/Linux 13", desktop = "plasma-apps")
        fake("sys-ubuntu", "Ubuntu 26.04", "ubuntu", "26.04", desktop = "xfce")
        val globals = LegacyGlobals(1.5f, false, "per_app")
        systems().migrate(globals)
        val s = systems()
        val deb = s.load("guest")!!; val ubu = s.load("sys-ubuntu")!!
        assertEquals(1.5f, deb.scale); assertEquals(1.5f, ubu.scale)
        assertFalse(deb.gpu); assertFalse(ubu.gpu)
        assertEquals("apps", deb.windows); assertEquals("apps", ubu.windows)
        assertTrue(deb.shell); assertFalse(ubu.shell)
        // a downgrade: the desktop files are untouched
        assertEquals("plasma-apps\n", File(files, "guest/etc/kestrel/desktop").readText())
        assertEquals("xfce\n", File(files, "sys-ubuntu/etc/kestrel/desktop").readText())
        // a run that repeats (interrupted before it was marked done) gives the same result
        val before = listOf(deb, ubu)
        systems().migrate(globals)
        assertEquals(before, listOf(s.load("guest")!!, s.load("sys-ubuntu")!!))
        // no scale set (0): follow Android
        systems().migrate(LegacyGlobals(0f, true, "auto"))
        assertNull(s.load("guest")!!.scale); assertEquals("auto", s.load("guest")!!.windows)
    }

    @Test fun migrationKeepsNames() {
        fake("guest", "Debian GNU/Linux 13")
        val s = systems()
        s.list()
        s.update("guest") { it.copy(name = "My Debian") }
        s.migrate(LegacyGlobals(1f, true, "auto"))
        assertEquals("My Debian", s.load("guest")!!.name)
    }

    private fun passwd(vararg lines: String) {
        File(files, "guest/etc").mkdirs(); File(files, "guest/etc/passwd").writeText(lines.joinToString("\n") + "\n")
    }

    @Test fun desktopAccountIsFoundByUid() {
        val root = File(files, "guest")
        // renamed: the user is whoever has uid 70000
        passwd("root:x:0:0:root:/root:/bin/bash", "ana:x:70000:70000::/home/ana:/bin/bash")
        assertEquals("ana" to "home/ana", Paths.account(root, 10348))
        // root mode keeps the account at the app's own uid
        passwd("root:x:0:0:root:/root:/bin/bash", "ana:x:10348:10348::/home/ana:/bin/bash")
        assertEquals("ana" to "home/ana", Paths.account(root, 10348))
        // a restored backup from another device: the name the account setup wrote
        passwd("root:x:0:0:root:/root:/bin/bash", "ana:x:10222:10222::/home/ana:/bin/bash")
        File(root, "etc/kestrel").mkdirs(); File(root, "etc/kestrel/desktop-user").writeText("ana\n")
        assertEquals("ana" to "home/ana", Paths.account(root, 10348))
        // no account of uid 70000 and no marker: the old name
        File(root, "etc/kestrel/desktop-user").delete()
        assertEquals("kestrel" to "home/kestrel", Paths.account(root, 10348))
        // a home or name that is not plain is not used
        passwd("x:x:70000:70000::/home/../../etc:/bin/sh")
        assertEquals("kestrel" to "home/kestrel", Paths.account(root, 10348))
        passwd("a b:x:70000:70000::/home/ab:/bin/sh")
        assertEquals("kestrel" to "home/kestrel", Paths.account(root, 10348))
        File(root, "etc/passwd").delete()
        assertEquals("kestrel" to "home/kestrel", Paths.account(root, 10348))
    }

    @Test fun spaceNeededCountsDownloadLeftAndUnpacked() {
        // what is still to download plus the unpacked system
        assertEquals(1_700_000_000L, app.kestrel.linux.install.Installer.spaceNeeded(300_000_000, 0, 1_400_000_000))
        assertEquals(1_500_000_000L, app.kestrel.linux.install.Installer.spaceNeeded(300_000_000, 200_000_000, 1_400_000_000))
        assertEquals(1_400_000_000L, app.kestrel.linux.install.Installer.spaceNeeded(300_000_000, 400_000_000, 1_400_000_000))
    }

    @Test fun linksRoundTripAndDefaultToAndroid() {
        val s = systems()
        val id = s.newId()
        val info = SystemInfo(id, "L")
        assertEquals("android", info.links)
        for (m in listOf("linux", "android")) { s.save(info.copy(links = m)); assertEquals(m, s.load(id)!!.links) }
        s.save(info.copy(links = "other")); assertEquals("android", s.load(id)!!.links)
    }

    @Test fun writeLinksPutsTheChoiceInTheRunDirectory() {
        val run = File(files, "run")
        assertTrue(Systems.writeLinks(run, "linux")); assertEquals("linux\n", File(run, "links").readText())
        assertTrue(Systems.writeLinks(run, "android")); assertEquals("android\n", File(run, "links").readText())
        assertFalse(File(run, "links.tmp").exists())
    }

    private fun entry(root: File, name: String, vararg lines: String) {
        val f = File(root, "usr/share/applications/$name"); f.parentFile.mkdirs(); f.writeText(lines.joinToString("\n") + "\n")
    }

    @Test fun linuxBrowserIsAnyOtherHttpsHandler() {
        val root = File(files, "rootfs"); root.mkdirs()
        assertFalse(Systems.hasLinuxBrowser(root))
        entry(root, "kestrel-open.desktop", "Exec=/usr/bin/kestrel-open %u", "MimeType=x-scheme-handler/http;x-scheme-handler/https;x-scheme-handler/mailto;")
        entry(root, "mail.desktop", "Exec=mail %u", "MimeType=x-scheme-handler/mailto;")
        assertFalse(Systems.hasLinuxBrowser(root))
        entry(root, "firefox.desktop", "Name=Firefox", "Exec=firefox %u", "MimeType=text/html;x-scheme-handler/http;x-scheme-handler/https;")
        assertTrue(Systems.hasLinuxBrowser(root))
    }

    @Test fun handlesHttpsRules() {
        assertTrue(Systems.handlesHttps(listOf("Exec=firefox %u", "MimeType=x-scheme-handler/https")))
        assertFalse(Systems.handlesHttps(listOf("Exec=x", "MimeType=x-scheme-handler/http;")))
        assertFalse(Systems.handlesHttps(listOf("Exec=x")))
        assertFalse(Systems.handlesHttps(listOf("Hidden=true", "MimeType=x-scheme-handler/https;")))
        assertFalse(Systems.handlesHttps(listOf("Exec=/usr/bin/kestrel-open %u", "MimeType=x-scheme-handler/https;")))
    }

    @Test fun theTouchShellGetsAppWindowsAsXfceDoes() {
        // Automatic: app windows in DeX, one desktop otherwise; the Touch shell on any desktop like XFCE
        for (d in listOf("xfce", "touch", "plasma-apps", "gnome-apps")) {
            assertTrue(d, Systems.appWindows(d, "auto", dex = true))
            assertFalse(d, Systems.appWindows(d, "auto", dex = false))
            assertTrue(d, Systems.appWindows(d, null, dex = true))
            assertTrue(d, Systems.appWindows(d, "apps", dex = false))
            assertFalse(d, Systems.appWindows(d, "one", dex = true))
        }
        // KDE Plasma and GNOME run their own compositor inside Kestrel's window: never
        for (d in listOf("plasma", "gnome")) {
            assertFalse(d, Systems.appWindows(d, "auto", dex = true))
            assertFalse(d, Systems.appWindows(d, "apps", dex = true))
        }
    }
}
