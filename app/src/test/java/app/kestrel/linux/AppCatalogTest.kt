package app.kestrel.linux

import app.kestrel.linux.session.AppCatalog
import app.kestrel.linux.session.AppCatalog.State
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The app catalog's parsing and the state rules of `kestrel-app state`, against temporary folders and the repository's own files. */
class AppCatalogTest {
    private lateinit var tmp: File
    private lateinit var cat: File
    private lateinit var root: File

    @Before fun setUp() {
        tmp = Files.createTempDirectory("kestrel-apps").toFile()
        cat = File(tmp, "cat").apply { mkdirs() }
        root = File(tmp, "root").apply { mkdirs() }
    }
    @After fun tearDown() { tmp.deleteRecursively() }

    private fun app(id: String, vararg lines: String) { File(cat, "$id.app").writeText(lines.joinToString("\n") + "\n") }
    private fun order(vararg ids: String) { File(cat, "ORDER").writeText(ids.joinToString("\n") + "\n") }
    private fun touch(rel: String) { File(root, rel).apply { parentFile.mkdirs(); writeText("x") } }
    private fun link(rel: String, target: String) { File(root, rel).apply { parentFile.mkdirs() }; Files.createSymbolicLink(File(root, rel).toPath(), java.nio.file.Paths.get(target)) }

    @Test fun orderIsKeptAndUnknownKeysIgnored() {
        app("b", "name\tBee", "line\tOne", "letter\tB", "future-key\twhatever", "# comment", "pkgs.debian\tbee")
        app("a", "name\tAye", "pkgs.debian\taye")
        order("b", "a", "missing-file", "../evil")
        val c = AppCatalog(cat)
        assertEquals(listOf("b", "a"), c.apps.map { it.id })
        assertEquals("Bee", c.name("b"))
        assertEquals("B", c.find("b")?.letter)
        assertEquals("A", c.find("a")?.letter)
        assertEquals("zzz", c.name("zzz"))
    }

    @Test fun approxKeysDoNotBreakParsing() {
        app("c", "name\tChrome", "pkgs.debian\tc", "approx.debian\t105", "approx.ubuntu\t105", "repo.debian\tgoogle", "installed\t/opt/c")
        order("c")
        val c = AppCatalog(cat).find("c")!!
        assertEquals("Chrome", c.name)
        assertEquals("105", c.get("approx", "debian"))
        assertEquals(null, c.get("approx", "arch"))
        assertEquals(State.NOT_INSTALLED, AppCatalog.state(c, root, "debian"))
        // the repository's own catalog still reads in full with its approx lines
        assertEquals(15, AppCatalog(repoFile("guest/tools/share/apps")).apps.size)
    }

    @Test fun emptyCatalogWhenTheFolderIsMissing() {
        assertTrue(AppCatalog(File(tmp, "none")).apps.isEmpty())
    }

    @Test fun fourStates() {
        app("x", "name\tX", "pkgs.debian\tx", "pkgs.fedora\tx", "installed\t/usr/bin/x", "patched\t/var/lib/kestrel/apps/x.patched")
        app("y", "name\tY", "pkgs.debian\ty", "installed\t/usr/bin/y")
        app("z", "name\tZ", "pkgs.debian\tz", "installed\t/usr/bin/z")
        order("x", "y", "z")
        val c = AppCatalog(cat)
        val (x, y, z) = c.apps
        touch("usr/bin/x")
        assertEquals(State.NEEDS_PATCH, AppCatalog.state(x, root, "debian"))
        touch("var/lib/kestrel/apps/x.patched")
        assertEquals(State.INSTALLED, AppCatalog.state(x, root, "debian"))
        assertEquals(State.NOT_INSTALLED, AppCatalog.state(z, root, "debian"))
        assertEquals(State.NOT_AVAILABLE, AppCatalog.state(z, root, "arch"))
        // no patch key: installed is installed
        touch("usr/bin/y")
        assertEquals(State.INSTALLED, AppCatalog.state(y, root, "debian"))
        assertFalse(y.hasPatch("debian"))
        assertTrue(x.hasPatch("debian"))
    }

    @Test fun installedWinsOverNotAvailable() {
        app("g", "name\tG", "pkgs.debian\tg", "installed\t/opt/g/g")
        order("g")
        touch("opt/g/g")
        assertEquals(State.INSTALLED, AppCatalog.state(AppCatalog(cat).apps[0], root, "arch"))
    }

    @Test fun perDistributionKeyWins() {
        app("p", "name\tP", "pkgs.debian\tp", "installed\t/a", "installed.fedora\t/b", "launchers\tone", "launchers.fedora\ttwo three")
        order("p")
        val p = AppCatalog(cat).apps[0]
        touch("a")
        assertEquals(State.INSTALLED, AppCatalog.state(p, root, "debian"))
        assertEquals(State.NOT_AVAILABLE, AppCatalog.state(p, root, "fedora"))
        assertEquals(listOf("one"), p.launchers("debian"))
        assertEquals(listOf("two", "three"), p.launchers("fedora"))
    }

    @Test fun absoluteSymlinkInsideTheRootCounts() {
        app("s", "name\tS", "pkgs.debian\ts", "installed\t/usr/share/applications/s.desktop")
        order("s")
        touch("usr/share/s-real.desktop")
        link("usr/share/applications/s.desktop", "/usr/share/s-real.desktop")
        assertEquals(State.INSTALLED, AppCatalog.state(AppCatalog(cat).apps[0], root, "debian"))
        // through a directory link and a relative link as well
        link("bin", "usr/bin")
        touch("usr/bin/t")
        app("t", "name\tT", "pkgs.debian\tt", "installed\t/bin/t")
        order("s", "t")
        assertEquals(State.INSTALLED, AppCatalog.state(AppCatalog(cat).apps[1], root, "debian"))
    }

    @Test fun danglingAndEscapingSymlinksAreAbsent() {
        app("d", "name\tD", "pkgs.debian\td", "installed\t/usr/bin/d")
        app("e", "name\tE", "pkgs.debian\te", "installed\t/usr/bin/e")
        app("l", "name\tL", "pkgs.debian\tl", "installed\t/usr/bin/l1")
        order("d", "e", "l")
        link("usr/bin/d", "/usr/bin/d-gone")
        // a file exists outside the root: a relative link out of the root is not followed
        File(tmp, "outside").writeText("x")
        link("usr/bin/e", "../../../outside")
        // a chain longer than 16 links
        for (i in 1..20) link("usr/bin/l$i", "/usr/bin/l${i + 1}")
        touch("usr/bin/l21")
        val c = AppCatalog(cat).apps
        assertEquals(State.NOT_INSTALLED, AppCatalog.state(c[0], root, "debian"))
        assertEquals(State.NOT_INSTALLED, AppCatalog.state(c[1], root, "debian"))
        assertEquals(State.NOT_INSTALLED, AppCatalog.state(c[2], root, "debian"))
    }

    @Test fun familyMapping() {
        assertEquals("debian", AppCatalog.family("Debian 13"))
        assertEquals("arch", AppCatalog.family("Arch Linux ARM"))
        assertEquals("fedora", AppCatalog.family("Fedora Linux 45"))
        assertEquals("ubuntu", AppCatalog.family("Ubuntu 26.04"))
    }

    private fun repoFile(rel: String): File {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, rel).exists()) d = d.parentFile
        return File(d ?: error("repository root not found"), rel)
    }

    @Test fun fixtureStatesEqualExpected() {
        val fx = repoFile("tests/fixtures/apps/state")
        val c = AppCatalog(repoFile("guest/tools/share/apps"))
        val want = File(fx, "expected.tsv").readLines().filter { it.isNotBlank() }.associate { it.substringBefore('\t') to it.substringAfter('\t') }
        val map = mapOf("missing" to State.NOT_INSTALLED, "unavailable" to State.NOT_AVAILABLE, "unpatched" to State.NEEDS_PATCH, "installed" to State.INSTALLED)
        assertEquals(want.size, c.apps.size)
        for (a in c.apps) assertEquals(a.id, map[want[a.id]], AppCatalog.state(a, File(fx, "root"), "debian"))
    }

    @Test fun repositoryCatalogHasFifteenApps() {
        val c = AppCatalog(repoFile("guest/tools/share/apps"))
        assertEquals(15, c.apps.size)
        assertEquals("firefox", c.apps.first().id)
        assertEquals("vscode", c.apps.last().id) // ORDER groups the categories (Place by category), development last
        assertNotNull(c.find("vscode"))
        for (a in c.apps) assertNotNull("${a.id} has a shipped icon", c.iconFile(a))
        for (a in c.apps) assertTrue("${a.id} has a valid category", a.category.isNotEmpty())
        assertEquals(listOf("firefox", "chromium", "google-chrome", "thunderbird", "qbittorrent"), c.apps.filter { it.category == "internet" }.map { it.id })
        assertEquals(listOf("vscode"), c.apps.filter { it.category == "development" }.map { it.id })
        assertEquals(listOf("com.microsoft.VSCode", "code", "com.microsoft.VSCode.UrlHandler", "code-url-handler"), c.find("vscode")!!.launchers("debian"))
        assertFalse(c.find("vscode")!!.available("arch"))
        assertTrue(c.find("gimp")!!.available("arch"))
    }

    // ---- engine level, retired, unknown category, older tools ----

    @Test fun needsAboveTheLevelLeavesTheEntryOut() {
        app("a", "name\tA", "pkgs.debian\ta")
        app("b", "name\tB", "pkgs.debian\tb", "needs\t2")
        app("c", "name\tC", "pkgs.debian\tc", "needs\t1")
        app("d", "name\tD", "pkgs.debian\td", "needs\tx")
        app("e", "name\tE", "pkgs.debian\te", "needs\t99")
        order("a", "b", "c", "d", "e")
        assertEquals(listOf("a", "c"), AppCatalog(cat).apps.map { it.id })
        assertEquals(listOf("a", "b", "c"), AppCatalog(cat, 2).apps.map { it.id })
        assertEquals(listOf("a", "b", "c", "e"), AppCatalog(cat, 99).apps.map { it.id })
    }

    @Test fun retiredIsExactlyOne() {
        app("a", "name\tA", "pkgs.debian\ta", "retired\t1")
        app("b", "name\tB", "pkgs.debian\tb", "retired\t0")
        app("c", "name\tC", "pkgs.debian\tc", "retired\tyes")
        app("d", "name\tD", "pkgs.debian\td")
        order("a", "b", "c", "d")
        val c = AppCatalog(cat)
        assertEquals(listOf(true, false, false, false), c.apps.map { it.retired("debian") })
        // retired apps are still read: Remove and Patch of an installed one need them
        assertEquals(4, c.apps.size)
    }

    @Test fun retiredIsReadPerDistributionLikeTheGuest() {
        app("a", "name\tA", "retired\t1", "retired.debian\t0")
        app("b", "name\tB", "retired.fedora\t1")
        app("c", "name\tC", "retired\t1 ")
        order("a", "b", "c")
        val c = AppCatalog(cat)
        assertEquals(listOf(false, false, false), c.apps.map { it.retired("debian") })
        assertEquals(listOf(true, true, false), c.apps.map { it.retired("fedora") })
    }

    @Test fun needsRepeatedOrPaddedLeavesTheEntryOutAndOrderLinesAreExact() {
        app("a", "name\tA", "needs\t1", "needs\t1")
        app("b", "name\tB", "needs\t1", "needs")
        app("c", "name\tC", "needs\t 1")
        app("d", "name\tD\tjunk", "x\ty ")
        app("e", "name\tE")
        File(cat, "ORDER").writeText("a\nb\nc\nd\n e\ne \n")
        val c = AppCatalog(cat)
        assertEquals(listOf("b", "d"), c.apps.map { it.id })
        assertEquals("D", c.find("d")!!.name)
        assertEquals("y ", AppCatalog.parse(listOf("x\ty ", "# z\tq", "lone"))["x"])
        assertEquals("", AppCatalog.parse(listOf("lone"))["lone"])
    }

    /** The guest's grep/awk keep a carriage return in the line: the app reads CRLF files the same way (the entry is out, not read as clean). */
    @Test fun carriageReturnsStayInTheirLinesLikeInTheGuest() {
        File(cat, "a.app").writeText("name\tA\r\nneeds\t1\r\n")
        File(cat, "b.app").writeText("name\tB\r\n")
        File(cat, "c.app").writeText("name\tC\n")
        File(cat, "ORDER").writeText("a\r\nb\nc\r\n")
        val c = AppCatalog(cat)
        // a: not in ORDER's lines (CR); b: listed, its name keeps the CR; c: ORDER line has CR
        assertEquals(listOf("b"), c.apps.map { it.id })
        assertEquals("B\r", c.find("b")!!.name)
        assertEquals(listOf("x", "y"), AppCatalog.lines(File(cat, "ORDER").also { it.writeText("x\ny\n") }))
        assertEquals(listOf("x\r"), AppCatalog.lines(File(cat, "ORDER").also { it.writeText("x\r\n") }))
    }

    /** The files `tools/test-kestrel-app.sh` checks `kestrel-app list` against: both programs must list the same entries. */
    @Test fun listsTheSameAsTheGuestOnTheSharedFixture() {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "tests/fixtures/catalog-parity/ORDER".replace("ORDER", "README")).isFile) d = d.parentFile
        assertNotNull("tests/fixtures/catalog-parity", d)
        val fx = File(d, "tests/fixtures/catalog-parity")
        for (distro in listOf("debian", "fedora")) {
            val want = File(fx, "expected.$distro").readLines().filter { it.isNotEmpty() }
            val got = AppCatalog(File(fx, "catalog"), 1).apps.filter { !it.retired(distro) }.map { "${it.id}\t${it.name}" }
            assertEquals(distro, want, got)
        }
    }

    @Test fun unknownCategoryShowsUnderAllOnly() {
        app("a", "name\tA", "category\tgames", "pkgs.debian\ta")
        app("b", "name\tB", "category\tinternet", "pkgs.debian\tb")
        order("a", "b")
        val c = AppCatalog(cat)
        assertEquals("", c.find("a")!!.category)
        assertEquals("internet", c.find("b")!!.category)
        assertEquals(listOf("b"), c.apps.filter { it.category == "internet" }.map { it.id })
        assertEquals(2, c.apps.size)
    }

    @Test fun levelComesFromTheToolsOrIsOne() {
        val t = File(tmp, "tools").apply { mkdirs() }
        assertEquals(1, AppCatalog.levelOf(t))
        File(t, "share").mkdirs()
        File(t, "share/catalog-engine").writeText("3\n")
        assertEquals(3, AppCatalog.levelOf(t))
        File(t, "share/catalog-engine").writeText("junk\n")
        assertEquals(1, AppCatalog.levelOf(t))
        assertEquals(1, AppCatalog.levelOf(null))
    }

    @Test fun olderToolsKeepTheirOwnListWhileRunning() {
        val t = File(tmp, "oldtools").apply { File(this, "share/apps").mkdirs() }
        val chosen = File(tmp, "chosen")
        // no share/apps-builtin: a running system reads the bundle's own share/apps, the store is not asked
        assertEquals(File(t, "share/apps"), AppCatalog.folderFor(t, true) { chosen })
        // not running, the store's choice applies
        assertEquals(chosen, AppCatalog.folderFor(t, false) { chosen })
        // tools with share/apps-builtin: the store's choice, running or not
        File(t, "share/apps-builtin").mkdirs()
        assertEquals(chosen, AppCatalog.folderFor(t, true) { chosen })
    }
}
