package app.kestrel.linux.window

import java.io.File

/**
 * Paths inside a Linux system's root filesystem. The guest controls its files, so a path is never
 * followed by the host's own rules: every symbolic link is resolved against the root (an absolute
 * target is taken relative to it, a link that leaves it is refused), the way XCursorTheme does.
 */
object RootFs {
    /**
     * [f] (a path under [root], named by its own path or its canonical one: on Android the files
     * directory is reached through the link /data/user/0) with every link resolved inside the root,
     * or null when it leaves the root or loops. The result may not exist.
     */
    fun resolve(root: File, f: File): File? {
        val canon = try { root.canonicalFile } catch (_: Exception) { return null }
        val abs = f.absoluteFile
        val prefix = listOf(root.absolutePath, canon.path).firstOrNull { abs.path == it || abs.path.startsWith("$it/") } ?: return null
        var todo = ArrayDeque(abs.path.removePrefix(prefix).split('/').filter { it.isNotEmpty() })
        var cur = canon
        var links = 0
        while (todo.isNotEmpty()) {
            val part = todo.removeFirst()
            if (part == ".") continue
            if (part == "..") { if (cur == canon) return null; cur = cur.parentFile ?: return null; continue }
            val next = File(cur, part)
            val target = try { java.nio.file.Files.readSymbolicLink(next.toPath()).toString() } catch (_: Exception) { null }
            if (target == null) { cur = next; continue }
            if (++links > 40) return null
            if (target.startsWith("/")) cur = canon
            todo = ArrayDeque(target.split('/').filter { it.isNotEmpty() } + todo)
        }
        return cur
    }
}

/**
 * Finds the icon file of an application in a Linux system, following the freedesktop icon theme
 * rules: the configured theme and what it `Inherits`, then hicolor, then any other installed theme
 * (a KDE app's `breeze` icon on a system whose theme is Adwaita); `index.theme` says which size
 * folders there are; PNG, SVG (also `.svgz`) and XPM; the loose files of `pixmaps`; Flatpak and
 * snap export folders; absolute `Icon=` paths. Only reads file names and a few small text files;
 * [root] is the rootfs and [home] the desktop user's home inside it (null: unknown).
 */
class IconLookup(private val root: File, private val home: File? = null) {
    enum class Kind { PNG, SVG, XPM }
    data class Found(val file: File, val kind: Kind)

    private class Dir(val path: String, val size: Int, val min: Int, val max: Int, val type: String, val threshold: Int, val scale: Int)
    private class Theme(val inherits: List<String>, val dirs: List<Dir>)

    private val listings = HashMap<String, Set<String>>()
    private val themes = HashMap<String, Theme?>()
    private var chain: List<String>? = null

    private fun under(vararg rel: String) = File(root, rel.joinToString("/"))
    private fun homeRel(rel: String): File? = home?.let { File(it, rel) }

    /** Where icon themes live, the user's before the system's. */
    private val bases: List<File> by lazy {
        listOfNotNull(homeRel(".local/share/icons"), homeRel(".icons"), homeRel(".local/share/flatpak/exports/share/icons"),
            under("usr/local/share/icons"), under("usr/share/icons"),
            under("var/lib/flatpak/exports/share/icons"), under("var/lib/snapd/desktop/icons"))
    }

    private val pixmaps: List<File> by lazy {
        listOfNotNull(homeRel(".local/share/pixmaps"), under("usr/local/share/pixmaps"), under("usr/share/pixmaps"))
    }

    /** The names in [dir] (resolved inside the root), empty when it is not a directory. Cached. */
    private fun names(dir: File): Set<String> = listings.getOrPut(dir.path) {
        val real = RootFs.resolve(root, dir)
        if (real == null || !real.isDirectory) emptySet() else real.list()?.toSet() ?: emptySet()
    }

    private fun readText(f: File, max: Long = 256 * 1024): String? {
        val real = RootFs.resolve(root, f) ?: return null
        return try { if (real.isFile && real.length() <= max) real.readText() else null } catch (_: Exception) { null }
    }

    /** `[section]` -> key -> value of an ini file. */
    private fun ini(text: String): Map<String, Map<String, String>> {
        val out = LinkedHashMap<String, MutableMap<String, String>>()
        var cur: MutableMap<String, String>? = null
        for (raw in text.lineSequence()) {
            val l = raw.trim()
            if (l.startsWith("[") && l.endsWith("]")) cur = out.getOrPut(l.substring(1, l.length - 1)) { LinkedHashMap() }
            else if (cur != null && '=' in l && !l.startsWith("#")) cur.putIfAbsent(l.substringBefore('=').trim(), l.substringAfter('=').trim())
        }
        return out
    }

    /** A theme from the `index.theme` of every folder that has it (the user's, the system's, Flatpak's...): their size folders together. */
    private fun theme(name: String): Theme? = themes.getOrPut(name) {
        val dirs = ArrayList<Dir>()
        var inherits: List<String>? = null
        for (b in bases) {
            val t = readText(File(b, "$name/index.theme")) ?: continue
            val s = ini(t)
            val main = s["Icon Theme"] ?: continue
            for (p in ((main["Directories"] ?: "") + "," + (main["ScaledDirectories"] ?: "")).split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct()) {
                val d = s[p] ?: continue
                val size = d["Size"]?.toIntOrNull() ?: continue
                if (dirs.any { it.path == p }) continue
                dirs.add(Dir(p, size, d["MinSize"]?.toIntOrNull() ?: size, d["MaxSize"]?.toIntOrNull() ?: size, d["Type"] ?: "Threshold",
                    d["Threshold"]?.toIntOrNull() ?: 2, d["Scale"]?.toIntOrNull() ?: 1))
            }
            if (inherits == null) inherits = (main["Inherits"] ?: "").split(',').map { it.trim() }.filter { it.isNotEmpty() }
        }
        if (inherits == null) null else Theme(inherits, dirs)
    }

    /** The theme names the desktop and its toolkits are set to (GTK, KDE, Xfce), most likely first. */
    private fun configured(): List<String> {
        val out = ArrayList<String>()
        fun add(n: String?) { val v = n?.trim()?.trim('"', '\'') ?: return; if (v.isNotEmpty() && v !in out && '/' !in v) out.add(v) }
        val h = home
        if (h != null) {
            for (v in listOf("gtk-4.0", "gtk-3.0")) readText(File(h, ".config/$v/settings.ini"))?.let { add(ini(it)["Settings"]?.get("gtk-icon-theme-name")) }
            readText(File(h, ".config/kdeglobals"))?.let { add(ini(it)["Icons"]?.get("Theme")) }
            readText(File(h, ".config/xfce4/xfconf/xfce-perchannel-xml/xsettings.xml"))?.let { x ->
                Regex("name=\"IconThemeName\"[^>]*value=\"([^\"]+)\"").find(x)?.let { add(it.groupValues[1]) }
            }
            for (f in listOf(".gtkrc-2.0", ".config/gtkrc-2.0")) readText(File(h, f))?.let { x ->
                Regex("gtk-icon-theme-name\\s*=\\s*\"?([^\"\\n]+)").find(x)?.let { add(it.groupValues[1]) }
            }
        }
        readText(under("etc/gtk-3.0/settings.ini"))?.let { add(ini(it)["Settings"]?.get("gtk-icon-theme-name")) }
        readText(under("etc/xdg/kdeglobals"))?.let { add(ini(it)["Icons"]?.get("Theme")) }
        return out
    }

    /** Themes to search in order: the configured ones and their `Inherits`, hicolor, then every other theme installed. */
    private fun themeChain(): List<String> = chain ?: run {
        val out = ArrayList<String>()
        fun addWithParents(n: String, depth: Int) {
            if (n in out || depth > 6) return
            out.add(n)
            theme(n)?.inherits?.forEach { addWithParents(it, depth + 1) }
        }
        configured().forEach { addWithParents(it, 0) }
        addWithParents("hicolor", 0)
        for (n in listOf("Adwaita", "breeze", "elementary-xfce", "elementary", "Papirus", "oxygen", "gnome", "Bluecurve")) addWithParents(n, 0)
        val installed = bases.flatMap { names(it) }.distinct().sorted()
        for (n in installed) if (n !in out && theme(n) != null) out.add(n)
        out.also { chain = it }
    }

    private val EXTS = listOf("png" to Kind.PNG, "svg" to Kind.SVG, "svgz" to Kind.SVG, "xpm" to Kind.XPM)

    private fun kindOf(fileName: String): Kind? = EXTS.firstOrNull { fileName.lowercase().endsWith("." + it.first) }?.second

    /** Lower is better: a PNG up to about 40 px bigger than [want], then an SVG, then a smaller PNG, then an XPM. */
    private fun cost(d: Dir?, kind: Kind, want: Int): Int {
        val size = d?.size ?: want
        val dist = when {
            d == null -> 0
            d.type == "Scalable" ->if (want < d.min) d.min - want else if (want > d.max) want - d.max else 0
            d.type == "Fixed" -> kotlin.math.abs(size - want)
            else -> if (want < size - d.threshold) size - d.threshold - want else if (want > size + d.threshold) want - size - d.threshold else 0
        }
        val scalePenalty = if (d != null && d.scale > 1) 1000 else 0
        return scalePenalty + when (kind) {
            Kind.SVG -> 6 + dist / 8
            Kind.PNG -> if (size >= want) (size - want) / 8 else (want - size) * 2
            Kind.XPM -> 200 + kotlin.math.abs(size - want)
        }
    }

    /** The best file of theme [t] for [name] near [want] px, or null. */
    private fun inTheme(t: String, name: String, want: Int): Pair<Found, Int>? {
        val info = theme(t) ?: return null
        var best: Pair<Found, Int>? = null
        for (d in info.dirs) for (b in bases) {
            val dir = File(b, "$t/${d.path}")
            val have = names(dir)
            if (have.isEmpty()) continue
            for ((ext, kind) in EXTS) {
                val n = "$name.$ext"
                if (n !in have) continue
                val c = cost(d, kind, want)
                if (best == null || c < best.second) best = Found(File(dir, n), kind) to c
            }
        }
        return best
    }

    /** An icon the desktop file names: an absolute path inside the rootfs, or a theme icon name. */
    fun find(icon: String?, want: Int = 96): Found? {
        if (icon.isNullOrBlank() || icon.contains("..") || icon.length > 300) return null
        if (icon.startsWith("/")) {
            val f = File(root, icon.removePrefix("/"))
            val k = kindOf(f.name) ?: return null
            val real = RootFs.resolve(root, f) ?: return null
            return if (real.isFile) Found(f, k) else null
        }
        if ('/' in icon) return null
        var name: String = icon
        for ((ext, _) in EXTS) if (name.lowercase().endsWith(".$ext")) { name = name.dropLast(ext.length + 1); break }
        if (name.isEmpty()) return null
        for (t in themeChain()) inTheme(t, name, want)?.let { return it.first }
        // loose files: <icons>/name.png, then pixmaps
        for (dir in bases.map { it } + pixmaps) {
            val have = names(dir)
            if (have.isEmpty()) continue
            val hit = EXTS.firstOrNull { "$name.${it.first}" in have } ?: continue
            return Found(File(dir, "$name.${hit.first}"), hit.second)
        }
        return null
    }
}
