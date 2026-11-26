package app.kestrel.linux.session

import android.content.Context
import java.io.File
import java.nio.file.Files

/**
 * The list of installable apps (Settings → Install apps), read from the chosen catalog folder ([CatalogStore.chosenDir]; for a Linux
 * on older tools its own `share/apps`): `ORDER` (the ids, one per line) and one tab-separated `<id>.app` per app, the same files
 * `kestrel-app` reads inside Linux. An entry that `needs` an engine level above [level] is left out, as `kestrel-app` does. Pure
 * parsing, so the unit tests point it at a temporary folder. A missing or unreadable folder is an empty catalog ([apps] is empty).
 */
class AppCatalog(private val dir: File, private val level: Int = 1) {
    /** One app. [props] are the file's keys; most are read per distribution through [get]. */
    class App(val id: String, private val props: Map<String, String>) {
        val name: String get() = props["name"]?.takeIf { it.isNotBlank() } ?: id
        val line: String get() = props["line"] ?: ""
        /** `Google` or `Microsoft` (the row names the vendor's repository), else empty. */
        val source: String get() = props["source"] ?: ""
        /** The shipped icon's path inside the catalog (`icons/ID.png`), or null when the file names none. */
        val icon: String? get() = props["icon"]?.takeIf { ICON.matches(it) }
        /** One of [CATEGORIES] (the filter above the list), or empty. */
        val category: String get() = props["category"]?.takeIf { it in CATEGORIES.map { c -> c.first } } ?: ""
        val letter: String get() = props["letter"]?.takeIf { it.isNotBlank() } ?: name.take(1).uppercase()
        /** `retired 1` exactly (any other value is no retirement), read per distribution like the guest's `get`: listed only where installed; never offered for Install. */
        fun retired(distro: String): Boolean = get("retired", distro) == "1"

        /** The value of `KEY.<distro>`, else of `KEY`; null when neither is there (the guest's `get`). */
        fun get(key: String, distro: String): String? = props["$key.$distro"] ?: props[key]

        /** Desktop ids of the app's launchers, the first is the main one. */
        fun launchers(distro: String): List<String> = words(get("launchers", distro))

        /** The app has a Kestrel patch on this distribution (Patch is offered only then). */
        fun hasPatch(distro: String): Boolean = words(get("patched", distro)).isNotEmpty()

        /** The distribution packages it (a not installed app that has none is Not available). */
        fun available(distro: String): Boolean = words(get("pkgs", distro)).isNotEmpty()

        override fun toString() = "App($id)"
    }

    enum class State { NOT_INSTALLED, NEEDS_PATCH, INSTALLED, NOT_AVAILABLE }

    /** The apps in `ORDER`'s order; an id without a readable, valid file is left out. */
    val apps: List<App> by lazy { read() }

    /** The shipped icon file of [app] (a PNG the bundle carries), or null. */
    fun iconFile(app: App): File? = app.icon?.let { File(dir, it) }?.takeIf { it.isFile }

    fun find(id: String): App? = apps.firstOrNull { it.id == id }

    /** The display name of [id]; the id itself when it is not listed. */
    fun name(id: String): String = find(id)?.name ?: id

    private fun read(): List<App> {
        // ORDER's lines exactly (the guest's `grep -qxF`): an id with a space or a carriage return around it is not in the list
        val order = try { lines(File(dir, "ORDER")) } catch (_: Exception) { return emptyList() }
        val out = ArrayList<App>()
        for (id in order) {
            if (!ID.matches(id) || out.any { it.id == id }) continue
            val lines = try { lines(File(dir, "$id.app")) } catch (_: Exception) { continue }
            val props = parse(lines)
            // the engine level (the guest's valid_id): every `needs` line prints its second field, so a repeated key gives a value
            // with a line break in it and the entry is out; the output's trailing line breaks go (the shell's command substitution)
            val needs = needsOf(lines)
            if (needs.isNotEmpty() && (needs.any { it !in '0'..'9' } || (needs.toIntOrNull() ?: Int.MAX_VALUE) > level)) continue
            out.add(App(id, props))
            names[id] = out.last().name
        }
        return out
    }

    companion object {
        private val ID = Regex("[a-z0-9-]+")

        /**
         * The file's lines split at line feeds only, as the guest's grep and awk read them: a carriage return stays in its line (so `id\r`
         * is not `id`, as with `grep -qxF`), where `readLines` would drop it. The catalog's own check refuses CR bytes; this keeps a stray
         * one from being read differently here than in the guest.
         */
        internal fun lines(f: File): List<String> = f.readText().split('\n').let { if (it.last().isEmpty()) it.dropLast(1) else it }

        /** The filter's categories in order: key and the chip's label. */
        val CATEGORIES = listOf("internet" to "Internet", "office" to "Office", "graphics" to "Graphics", "media" to "Media", "development" to "Development")
        private val ICON = Regex("icons/[a-z0-9-]+\\.png")

        /** Names of the apps seen so far (the catalog is the same on every system), for screens that hold only an id. */
        private val names = java.util.concurrent.ConcurrentHashMap<String, String>()

        /** [id]'s display name when a catalog has been read in this process, else the id as a word. */
        fun nameOf(id: String): String = names[id] ?: id.replace('-', ' ').replaceFirstChar { it.uppercase() }

        private fun words(s: String?): List<String> = s?.split(' ', '\t')?.filter { it.isNotEmpty() } ?: emptyList()

        /**
         * `KEY<TAB>VALUE` lines as the guest's `get` reads them (awk, fields split at tabs): `#` lines are comments; the key is the
         * first field and the value the second, as it is (not trimmed, cut at a third tab, empty when the line has no tab); the last of
         * a key wins.
         */
        internal fun parse(lines: List<String>): Map<String, String> {
            val m = HashMap<String, String>()
            for (l in lines) {
                if (l.startsWith("#")) continue
                val f = l.split('\t')
                m[f[0]] = f.getOrElse(1) { "" }
            }
            return m
        }

        /** The text `awk -F '\t' '$1 == "needs" { print $2 }'` gives, as `$(...)` returns it: the second fields joined by line breaks, trailing line breaks removed. */
        internal fun needsOf(lines: List<String>): String =
            lines.map { it.split('\t') }.filter { it[0] == "needs" }.joinToString("\n") { it.getOrElse(1) { "" } }.trimEnd('\n')

        /** The distribution family of a system's distro text (`Debian 13`, `Arch Linux ARM`): debian, ubuntu, fedora or arch. */
        fun family(d: String) = d.lowercase().let { x -> listOf("debian", "ubuntu", "fedora", "arch").firstOrNull { x.startsWith(it) } ?: x }

        /** The family of the system at [rootfs]: its recorded distro ([recorded], an os-release ID) or, when none, the ID of its own os-release. */
        fun distroOf(rootfs: File, recorded: String): String {
            if (recorded.isNotBlank()) return family(recorded)
            val id = try { File(rootfs, "etc/os-release").readLines().firstOrNull { it.startsWith("ID=") }?.removePrefix("ID=")?.trim('"', '\'') } catch (_: Exception) { null }
            return family(id.orEmpty())
        }

        /** How a family is named in "Not available on …". */
        fun distroName(family: String) = when (family) { "debian" -> "Debian"; "ubuntu" -> "Ubuntu"; "fedora" -> "Fedora"; "arch" -> "Arch Linux"; else -> family }

        private const val MAX_LINKS = 16

        /**
         * Whether [path] (absolute in the guest) exists inside [rootfs] the way the guest sees it: walked one component at a time, and a
         * symlink continues from its target (an absolute one relative to [rootfs]; at most 16 links). A path that would leave
         * [rootfs] counts as absent.
         */
        internal fun existsIn(rootfs: File, path: String): Boolean {
            val todo = ArrayDeque(path.split('/').filter { it.isNotEmpty() })
            val at = ArrayList<String>()
            var links = 0
            while (todo.isNotEmpty()) {
                val c = todo.removeFirst()
                when (c) {
                    "." -> continue
                    ".." -> { if (at.isEmpty()) return false; at.removeAt(at.size - 1); continue }
                }
                val f = File(rootfs, (at + c).joinToString("/")).toPath()
                if (Files.isSymbolicLink(f)) {
                    if (++links > MAX_LINKS) return false
                    val target = try { Files.readSymbolicLink(f).toString() } catch (_: Exception) { return false }
                    if (target.startsWith("/")) at.clear()
                    todo.addAll(0, target.split('/').filter { it.isNotEmpty() })
                } else at.add(c)
            }
            return File(rootfs, at.joinToString("/")).exists()
        }

        /** [app]'s state in [rootfs] on [distro] (a family from [family]); the rules of `kestrel-app state`. Installed wins over not available. */
        fun state(app: App, rootfs: File, distro: String): State {
            val inst = words(app.get("installed", distro))
            val pat = words(app.get("patched", distro))
            return when {
                inst.any { existsIn(rootfs, it) } ->
                    if (pat.isNotEmpty() && pat.none { existsIn(rootfs, it) }) State.NEEDS_PATCH else State.INSTALLED
                !app.available(distro) -> State.NOT_AVAILABLE
                else -> State.NOT_INSTALLED
            }
        }

        /** The engine level of a tools bundle (`share/catalog-engine`, one number), 1 when absent or unreadable. */
        fun levelOf(tools: File?): Int = try {
            File(tools, "share/catalog-engine").readLines().first().trim().toInt().coerceAtLeast(1)
        } catch (_: Exception) { 1 }

        /**
         * The folder to read for a system on [tools]: the mounted bundle's own `share/apps` when [running] on tools that have no
         * `share/apps-builtin` (older tools: that Linux never reads the chosen catalog), else [chosen] (the store's choice).
         */
        internal fun folderFor(tools: File, running: Boolean, chosen: (File) -> File): File =
            if (running && !File(tools, "share/apps-builtin").isDirectory) File(tools, "share/apps") else chosen(tools)

        /**
         * The catalog [system] is shown with (call off the main thread): the folder the store has chosen, except for the system whose
         * session runs on older tools, which keeps the bundle it mounted (what its installer reads). The engine level is the one of the
         * tools the system runs (the mounted bundle when it runs, else this APK's). A bundle that cannot be unpacked gives an empty catalog.
         * The bundle a running session has mounted is never pruned.
         */
        fun forSystem(ctx: Context, paths: Paths, system: String): AppCatalog {
            val mounted = SessionService.toolsDir
            val running = mounted != null && SessionService.sessionActive && Paths.running == system
            val tools = try {
                if (running) mounted else GuestTools(ctx.applicationContext, paths).ensure(inUse = setOfNotNull(mounted?.name))
            } catch (_: Exception) { null }
                ?: return AppCatalog(File(paths.files, "guest-tools/none/share/apps")).also { it.apps }
            val dir = folderFor(tools, running) { CatalogStore.of(ctx, paths).chosenDir(it) }
            return AppCatalog(dir, levelOf(tools)).also { it.apps }
        }
    }
}
