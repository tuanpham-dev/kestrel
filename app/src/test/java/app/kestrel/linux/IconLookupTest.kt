package app.kestrel.linux

import app.kestrel.linux.window.IconLookup
import app.kestrel.linux.window.RootFs
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The icon search over a fake rootfs: themes, sizes, SVG, pixmaps, absolute paths, links, Flatpak and snap folders. */
class IconLookupTest {
    private val root: File = Files.createTempDirectory("rootfs").toFile().also { it.deleteOnExit() }
    private val home = File(root, "home/kestrel")

    private fun put(rel: String, text: String = "x") { File(root, rel).also { it.parentFile.mkdirs() }.writeText(text) }
    private fun theme(name: String, dirs: List<Triple<String, Int, String>>, inherits: String = "", base: String = "usr/share/icons") {
        val sb = StringBuilder("[Icon Theme]\nName=$name\nDirectories=${dirs.joinToString(",") { it.first }}\n")
        if (inherits.isNotEmpty()) sb.append("Inherits=$inherits\n")
        for ((p, size, type) in dirs) sb.append("\n[$p]\nSize=$size\nType=$type\n").also { if (type == "Scalable") sb.append("MinSize=1\nMaxSize=512\n") }
        put("$base/$name/index.theme", sb.toString())
    }
    private fun hicolor() = theme("hicolor", listOf(Triple("48x48/apps", 48, "Fixed"), Triple("128x128/apps", 128, "Fixed"), Triple("scalable/apps", 128, "Scalable")))
    private fun find(icon: String?, size: Int = 96) = IconLookup(root, home).find(icon, size)
    private fun rel(f: IconLookup.Found?) = f?.file?.path?.removePrefix(root.path + "/")

    @Test fun pngNearTheSize() {
        hicolor()
        put("usr/share/icons/hicolor/48x48/apps/app.png"); put("usr/share/icons/hicolor/128x128/apps/app.png")
        assertEquals("usr/share/icons/hicolor/128x128/apps/app.png", rel(find("app", 96)))
        assertEquals("usr/share/icons/hicolor/48x48/apps/app.png", rel(find("app", 48)))
    }

    @Test fun svgOnlyIconIsFound() {
        hicolor()
        put("usr/share/icons/hicolor/scalable/apps/blender.svg")
        val f = find("blender")!!
        assertEquals(IconLookup.Kind.SVG, f.kind)
    }

    @Test fun svgzIsSvg() {
        hicolor()
        put("usr/share/icons/hicolor/scalable/apps/ark.svgz")
        assertEquals(IconLookup.Kind.SVG, find("ark")!!.kind)
    }

    @Test fun aSmallPngLosesToAnSvgButABigOneWins() {
        hicolor()
        put("usr/share/icons/hicolor/48x48/apps/a.png"); put("usr/share/icons/hicolor/scalable/apps/a.svg")
        assertEquals(IconLookup.Kind.SVG, find("a", 96)!!.kind)
        put("usr/share/icons/hicolor/128x128/apps/a.png")
        assertEquals(IconLookup.Kind.PNG, find("a", 96)!!.kind)
    }

    @Test fun pixmapsPngAndXpm() {
        hicolor()
        put("usr/share/pixmaps/vscode.png"); put("usr/share/pixmaps/old.xpm")
        assertEquals("usr/share/pixmaps/vscode.png", rel(find("vscode")))
        val x = find("old")!!
        assertEquals(IconLookup.Kind.XPM, x.kind)
    }

    @Test fun anIconNameWithItsExtension() {
        hicolor()
        put("usr/share/icons/hicolor/48x48/apps/foo.png")
        assertNotNull(find("foo.png"))
        put("usr/share/pixmaps/bar.xpm")
        assertNotNull(find("bar.xpm"))
    }

    @Test fun absolutePath() {
        put("opt/App/icon.png"); put("opt/App/icon.svg"); put("opt/App/readme.txt")
        assertEquals(IconLookup.Kind.PNG, find("/opt/App/icon.png")!!.kind)
        assertEquals(IconLookup.Kind.SVG, find("/opt/App/icon.svg")!!.kind)
        assertNull(find("/opt/App/readme.txt"))
        assertNull(find("/opt/App/missing.png"))
    }

    @Test fun absolutePathThroughAnAbsoluteLinkInTheRootfs() {
        put("opt/real/i.png")
        Files.createSymbolicLink(File(root, "opt/link").toPath(), File("/opt/real").toPath())
        // /opt/real is the rootfs's own, not the host's
        assertNotNull(find("/opt/link/i.png"))
    }

    @Test fun aLinkedIconFileAndAThemeFolderThatIsALink() {
        hicolor()
        put("usr/share/pixmaps/real.png")
        File(root, "usr/share/icons/hicolor/48x48/apps").mkdirs()
        Files.createSymbolicLink(File(root, "usr/share/icons/hicolor/48x48/apps/lnk.png").toPath(), File("/usr/share/pixmaps/real.png").toPath())
        assertNotNull(find("lnk"))
        put("opt/themes/Fancy/48/apps/x.png")
        theme("Fancy", listOf(Triple("48/apps", 48, "Fixed")), base = "opt/themes")
        Files.createSymbolicLink(File(root, "usr/share/icons/Fancy").toPath(), File("/opt/themes/Fancy").toPath())
        assertNotNull(find("x"))
    }

    @Test fun aLinkOutOfTheRootfsIsRefused() {
        hicolor()
        val outside = Files.createTempDirectory("outside").toFile().also { it.deleteOnExit() }
        File(outside, "secret.png").writeText("x")
        // a relative link climbing out of the rootfs (an absolute one means the rootfs's own path)
        val up = root.toPath().relativize(outside.toPath())
        File(root, "usr/share/icons/hicolor/48x48").mkdirs()
        Files.createSymbolicLink(File(root, "usr/share/icons/hicolor/48x48/apps").toPath(), up)
        assertNull(find("secret"))
        Files.createSymbolicLink(File(root, "esc").toPath(), up)
        assertNull(find("/esc/secret.png"))
        assertNull(RootFs.resolve(root, File(root, "esc/secret.png")))
    }

    @Test fun anAbsoluteLinkMeansTheRootfsOwnFile() {
        val outside = Files.createTempDirectory("outside").toFile().also { it.deleteOnExit() }
        File(outside, "secret.png").writeText("x")
        Files.createSymbolicLink(File(root, "esc").toPath(), outside.toPath())
        assertNull(find("/esc/secret.png"))
    }

    @Test fun theRootReachedThroughALink() {
        hicolor()
        put("usr/share/icons/hicolor/48x48/apps/z.png")
        val via = File(Files.createTempDirectory("via").toFile().also { it.deleteOnExit() }, "r")
        Files.createSymbolicLink(via.toPath(), root.toPath())
        // /data/user/0 versus /data/data: the same files under another name
        assertNotNull(IconLookup(via, File(via, "home/kestrel")).find("z"))
        assertNotNull(IconLookup(root.canonicalFile, null).find("z"))
    }

    @Test fun configuredThemeAndItsParents() {
        hicolor()
        theme("breeze", listOf(Triple("apps/48", 48, "Scalable")), inherits = "hicolor")
        theme("Mine", listOf(Triple("16x16/apps", 16, "Fixed")), inherits = "breeze")
        put("usr/share/icons/breeze/apps/48/kcalc.svg")
        put("usr/share/icons/Mine/16x16/apps/tiny.png"); put("usr/share/icons/hicolor/48x48/apps/tiny.png")
        put("home/kestrel/.config/gtk-3.0/settings.ini", "[Settings]\ngtk-icon-theme-name=Mine\n")
        assertEquals("usr/share/icons/breeze/apps/48/kcalc.svg", rel(find("kcalc")))
        // the configured theme's own icon, even small, beats hicolor's (the theme order of the specification)
        assertEquals("usr/share/icons/Mine/16x16/apps/tiny.png", rel(find("tiny")))
    }

    @Test fun kdeAndXfceSettingsNameTheTheme() {
        hicolor()
        theme("Papirus", listOf(Triple("48x48/apps", 48, "Fixed")))
        put("usr/share/icons/Papirus/48x48/apps/p.png"); put("usr/share/icons/hicolor/48x48/apps/p.png")
        put("home/kestrel/.config/kdeglobals", "[Icons]\nTheme=Papirus\n")
        assertEquals("usr/share/icons/Papirus/48x48/apps/p.png", rel(find("p", 48)))
        File(home, ".config/kdeglobals").delete()
        put("home/kestrel/.config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml", "<property name=\"IconThemeName\" type=\"string\" value=\"Papirus\"/>")
        assertEquals("usr/share/icons/Papirus/48x48/apps/p.png", rel(find("p", 48)))
    }

    @Test fun anotherInstalledThemeHasTheIconWhenTheConfiguredOneDoesNot() {
        hicolor()
        theme("Adwaita", listOf(Triple("scalable/apps", 128, "Scalable")))
        theme("breeze", listOf(Triple("apps/48", 48, "Scalable")))
        put("usr/share/icons/breeze/apps/48/preferences-system.svg")
        put("usr/share/icons/Adwaita/scalable/apps/org.gnome.Nautilus.svg")
        put("home/kestrel/.config/gtk-3.0/settings.ini", "[Settings]\ngtk-icon-theme-name=Adwaita\n")
        assertEquals(IconLookup.Kind.SVG, find("preferences-system")!!.kind)
        assertNotNull(find("org.gnome.Nautilus"))
    }

    @Test fun anIconInTheIconsFolderItself() {
        hicolor()
        put("usr/share/icons/loose.png")
        assertEquals("usr/share/icons/loose.png", rel(find("loose")))
    }

    @Test fun flatpakAndSnapFolders() {
        put("var/lib/flatpak/exports/share/icons/hicolor/128x128/apps/org.x.App.png")
        theme("hicolor", listOf(Triple("128x128/apps", 128, "Fixed")), base = "var/lib/flatpak/exports/share/icons")
        assertNotNull(find("org.x.App"))
        put("var/lib/snapd/desktop/icons/hicolor/scalable/apps/snapapp.svg")
        theme("hicolor", listOf(Triple("scalable/apps", 128, "Scalable")), base = "var/lib/snapd/desktop/icons")
        assertNotNull(find("snapapp"))
        put("home/kestrel/.local/share/flatpak/exports/share/icons/hicolor/48x48/apps/user.png")
        theme("hicolor", listOf(Triple("48x48/apps", 48, "Fixed")), base = "home/kestrel/.local/share/flatpak/exports/share/icons")
        assertNotNull(find("user"))
    }

    @Test fun aThemeWithoutAnIndexIsSkipped() {
        hicolor()
        put("usr/share/icons/Broken/48x48/apps/b.png")
        assertNull(find("b"))
    }

    @Test fun scaledFoldersComeLast() {
        put("usr/share/icons/hicolor/index.theme", "[Icon Theme]\nDirectories=48x48@2/apps,48x48/apps\n\n[48x48@2/apps]\nSize=48\nScale=2\nType=Fixed\n\n[48x48/apps]\nSize=48\nType=Fixed\n")
        put("usr/share/icons/hicolor/48x48@2/apps/s.png"); put("usr/share/icons/hicolor/48x48/apps/s.png")
        assertEquals("usr/share/icons/hicolor/48x48/apps/s.png", rel(find("s", 48)))
    }

    @Test fun badNamesAndMissingIcons() {
        hicolor()
        put("usr/share/icons/hicolor/48x48/apps/ok.png")
        assertNull(find(null)); assertNull(find("")); assertNull(find("../../etc/passwd")); assertNull(find("sub/ok")); assertNull(find("nothing"))
    }
}
