package app.kestrel.linux.session

import android.content.Context
import java.io.File
import java.nio.file.Files

/**
 * What the app knows about one Linux system besides its files: the name people
 * gave it, the values that belong to that system alone, and, while it is being made, the
 * progress and every wizard choice except the password (so Try again can repeat any step).
 * Stored as `files/systems/<id>/meta.json`; the ID never changes and is never shown.
 *
 * The desktop and root mode are not here: they stay inside the rootfs (`etc/kestrel/desktop`,
 * `.kestrel-backend`), where kestrel-init and the launcher read them. [shell] is the only store
 * of the Touch shell switch; it is passed to the guest at start.
 */
data class SystemInfo(
    val id: String,
    val name: String,
    val distro: String = "",
    val version: String = "",
    /** The display scale, or null to follow Android's own. */
    val scale: Float? = null,
    val gpu: Boolean = true,
    /** `auto`, `apps` or `one` (the legacy preference values `per_app` and `desktop` are read as the first two). */
    val windows: String = "auto",
    val shell: Boolean = false,
    /** A desktop (`plasma`, `gnome`) the first start still has to install. */
    val pendingDesktop: String? = null,
    val pendingShell: Boolean = false,
    val created: Long = 0,
    val create: Creating? = null,
    /** Root mode was chosen in the wizard and Android refused it: the system was made in normal mode. */
    val rootRefused: Boolean = false,
    /** The first-start install of a desktop failed (the package manager's failure, not a stop): Settings → Desktop shows it until Try again or another choice. */
    val installFailure: InstallFailure? = null,
    /**
     * The app set the system's desktop was installed with, `minimal` or `full`: Finish install installs the
     * chosen desktop with it, Settings → Desktop installs another desktop with it and offers Add the Full apps on a
     * `minimal` one. A system from before the sets is `minimal`.
     */
    val apps: String = "minimal",
    /**
     * What the desktop does when Android's keyboard opens: `lift` (the picture slides up; the default, and what a
     * system with no key reads as), `resize` (the Linux area ends above the keyboard and key row) or `zoom` (the whole picture is scaled
     * down to fit above them).
     */
    val keyboardMode: String = "lift",
    /** Where web and mail links open: `android` (Kestrel's link handler, the default) or `linux` (the system's own browser and mail app). */
    val links: String = "android",
    /** Wide scrollbars and larger header-bar buttons in GTK apps: on for a created system, off for one from before. */
    val touchFriendly: Boolean = false,
    /** Flatpak apps draw and decode video on the GPU (Settings → Display → Graphics): on by default, including for systems from before the switch existed. */
    val flatpakGpu: Boolean = true,
)

/** A failed first-start install: the desktop, the sentence for the person, the MB reached (bytes). */
data class InstallFailure(val desktop: String, val reason: String, val done: Long = 0)

/** The unfinished creation of a system: where it stands and the choices to repeat it. */
data class Creating(
    val stage: String = "",
    val done: Long = 0,
    val total: Long = 0,
    /** The image source (the index's address) and the entry chosen from it. */
    val base: String = "",
    val entry: String = "",
    val desktop: String = "xfce",
    val shell: Boolean = false,
    val root: Boolean = false,
    val user: String = "",
    val setupDone: Boolean = false,
    val error: String? = null,
    /** The wizard's password field was not empty (the password itself is never stored: Try again asks for it again). */
    val passwordSet: Boolean = false,
    /** The app set chosen in the wizard, `minimal` or `full`. */
    val apps: String = "minimal",
    /** The image's signed manifest says its desktop and apps are in it (the Play images): Finish install has nothing to do. */
    val complete: Boolean = false,
)

/** The values the app kept for all systems before systems had their own (migration). */
data class LegacyGlobals(val scale: Float, val gpu: Boolean, val windows: String)

/**
 * The systems' store: IDs, metadata, the list and the one-time migration. Works on the app's
 * `files` directory and nothing else of Android, so JVM tests can run it on a temporary one.
 * [isSystem] tells whether a folder is an installed Kestrel Linux root.
 */
class Systems(private val files: File, private val isSystem: (File) -> Boolean = { Paths.isSystem(it) }) {
    private val dir = File(files, "systems")

    fun metaFile(id: String) = File(File(dir, id), "meta.json")

    /** The system's metadata, or null when it has none (or an unreadable file). */
    fun load(id: String): SystemInfo? = if (Paths.validName(id)) read(metaFile(id), id) else null

    /** Writes [info] whole: a temporary file renamed over the old one, so a kill never leaves half a file. */
    fun save(info: SystemInfo) = synchronized(LOCK) {
        require(Paths.validName(info.id)) { "bad system id" }
        val f = metaFile(info.id)
        f.parentFile!!.mkdirs()
        val tmp = File(f.parentFile, "meta.json.${java.util.UUID.randomUUID()}.tmp")
        try {
            tmp.writeText(Json.write(toJson(info)))
            if (!tmp.renameTo(f)) throw java.io.IOException("cannot write ${f.path}")
        } finally { tmp.delete() }
    }

    /** Changes one system's metadata (adopting it first when it has none); null when there is no such system. */
    fun update(id: String, change: (SystemInfo) -> SystemInfo): SystemInfo? = synchronized(LOCK) {
        val cur = get(id) ?: return@synchronized null
        change(cur).copy(id = id).also { save(it) }
    }

    /** The system's metadata; an installed system without any gets one from its os-release. */
    fun get(id: String): SystemInfo? = synchronized(LOCK) {
        load(id) ?: if (Paths.validName(id) && isSystem(File(files, id))) adopt(id) else null
    }

    /**
     * Installed systems and those being created, oldest first. A rootfs folder without metadata
     * (a system from before systems had IDs) is adopted here: it keeps its folder and gets its
     * os-release name as its name. A folder that is there but not (or no longer) an
     * installed system keeps its card, so Remove still works; metadata whose folders are all gone
     * is not listed (and not deleted here: [pruneOrphans] does that at start-up). Read-only apart
     * from adoption, so it is safe to run every second.
     */
    fun list(): List<SystemInfo> = synchronized(LOCK) {
        val installed = (files.listFiles() ?: emptyArray()).filter { it.isDirectory && Paths.validName(it.name) && isSystem(it) }.map { it.name }
        val withMeta = (dir.listFiles() ?: emptyArray()).filter { Paths.validName(it.name) && File(it, "meta.json").isFile }.map { it.name }
        (installed + withMeta).distinct().mapNotNull { id ->
            val info = load(id) ?: if (id in installed) adopt(id) else null
            // metadata without an installed rootfs: a creation under way, or a folder still there
            // (broken, or mid-swap); otherwise a leftover of a removal or of a folder taken away by hand
            if (info != null && id !in installed && info.create == null && !present(id)) null else info
        }.sortedWith(compareBy({ it.created }, { it.id }))
    }

    /** Whether anything of system [id] is on disk: its folder, a swap's `-new` or `-old`, or its state. */
    private fun present(id: String) = listOf(id, "$id-new", "$id-old", "state-$id", "state-$id-new", "state-$id-old").any { File(files, it).exists() }

    /**
     * Deletes the metadata of systems whose files are all gone (a folder removed by hand), run at
     * start-up after recovery. Nothing is deleted when either listing fails, for a system with a
     * creation under way, one [skip] names (an install or restore is working on it), or one with
     * any folder or state left, whatever it holds.
     */
    fun pruneOrphans(skip: (String) -> Boolean = { false }) = synchronized(LOCK) {
        files.listFiles() ?: return@synchronized
        val metas = dir.listFiles() ?: return@synchronized
        for (m in metas) {
            val id = m.name
            if (!Paths.validName(id) || !File(m, "meta.json").isFile || skip(id)) continue
            val info = load(id) ?: continue
            if (info.create == null && !present(id)) m.deleteRecursively()
        }
    }

    private fun adopt(id: String): SystemInfo {
        val root = File(files, id)
        val os = osRelease(root)
        val info = SystemInfo(
            id = id,
            name = os["PRETTY_NAME"]?.takeIf { it.isNotBlank() && it.length < 80 } ?: id,
            distro = os["ID"].orEmpty(),
            version = os["VERSION_ID"].orEmpty(),
            created = root.lastModified(),
            shell = parseDesktop(try { File(root, "etc/kestrel/desktop").readText() } catch (_: Exception) { "" }).second,
        )
        save(info)
        return info
    }

    /** A fresh ID, `s-` and 12 hex digits, not used by any folder or metadata here. */
    fun newId(): String {
        val rnd = java.security.SecureRandom()
        while (true) {
            val id = "s-" + (0 until 12).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
            if (!File(files, id).exists() && !File(dir, id).exists() && !File(files, "state-$id").exists()) return id
        }
    }

    /**
     * The system is unfinished while its chosen desktop's start program is missing. Derived from the files, not
     * from a flag, so a system whose desktop was removed (or whose install never ran) is unfinished too, and one from
     * before this round (its desktop installed) is finished. A system still being created is not unfinished yet.
     */
    fun unfinished(info: SystemInfo): Boolean {
        if (info.create != null) return false
        val root = File(files, info.id)
        return isSystem(root) && !desktopPresent(root, chosenDesktop(root), info.shell)
    }

    /** Removes the system's metadata only (its files go through [app.kestrel.linux.install.Installer.remove]). */
    fun deleteMeta(id: String) = synchronized(LOCK) {
        if (Paths.validName(id)) File(dir, id).deleteRecursively()
    }

    /**
     * The one-time migration: every installed system takes the global scale, graphics and
     * windows values, and its Touch shell switch from its own desktop value. Nothing in a rootfs is
     * rewritten, so the previous release still reads what it always did. Repeating it gives the
     * same result, which is what an interrupted run needs.
     */
    fun migrate(legacy: LegacyGlobals) = synchronized(LOCK) {
        val installed = (files.listFiles() ?: emptyArray()).filter { it.isDirectory && Paths.validName(it.name) && isSystem(it) }
        for (root in installed.sortedBy { it.name }) {
            val info = load(root.name) ?: adopt(root.name)
            val desktop = try { File(root, "etc/kestrel/desktop").readText().trim() } catch (_: Exception) { "" }
            save(info.copy(
                scale = legacy.scale.takeIf { it > 0f },
                gpu = legacy.gpu,
                windows = windowsOf(legacy.windows),
                shell = parseDesktop(desktop).second,
            ))
        }
    }

    companion object {
        /** One lock for every Systems object of the process: load-modify-save is atomic whoever holds it. */
        private val LOCK = Any()

        fun of(ctx: Context) = Systems(ctx.filesDir)

        /** The metadata in [file] as system [id]'s (a backup's copy becomes a new system's), or null when unreadable. */
        fun read(file: File, id: String): SystemInfo? =
            try { fromJson(Json.parse(file.readText()), id) } catch (_: Exception) { null }

        /** Runs the migration once per install ("systems" preference `migrated`, set last). Safe from any process entry point. */
        fun migrate(ctx: Context) {
            val prefs = ctx.getSharedPreferences("systems", Context.MODE_PRIVATE)
            if (prefs.getInt("migrated", 0) == 1) return
            val d = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)
            of(ctx).migrate(LegacyGlobals(d.getFloat("scale", 0f), d.getBoolean("gpu", true), d.getString("windows", "auto") ?: "auto"))
            prefs.edit().putInt("migrated", 1).commit()
        }

        /**
         * A desktop value from `etc/kestrel/desktop` as the desktop and whether the Touch shell
         * goes with it: `plasma-apps` and `gnome-apps` are Plasma and GNOME with the shell, `touch`
         * is XFCE with the shell. Anything unknown is XFCE without it.
         */
        fun parseDesktop(value: String): Pair<String, Boolean> = when (value.trim()) {
            "plasma" -> "plasma" to false
            "gnome" -> "gnome" to false
            "plasma-apps" -> "plasma" to true
            "gnome-apps" -> "gnome" to true
            "touch" -> "xfce" to true
            else -> "xfce" to false
        }

        /** The desktop the system's `etc/kestrel/desktop` chooses (xfce, plasma or gnome; xfce without the file), whether or not it is installed. */
        fun chosenDesktop(root: File): String =
            parseDesktop(try { File(root, "etc/kestrel/desktop").readText() } catch (_: Exception) { "" }).first

        /** The install request that finishes system [root]: its chosen desktop, with `:full` for the Full app set. */
        fun finishTarget(root: File, apps: String): String = chosenDesktop(root) + if (apps == "full") ":full" else ""

        /**
         * Whether desktop [d] (xfce, plasma, gnome) has what its session starts in the root: the same files as
         * `kestrel-desktopd check` and so kestrel-init ask. XFCE: the settings daemon, and the panel and the
         * desktop only with the Touch shell off ([shell]: the system's shell switch); Plasma: its session
         * program; GNOME: gnome-shell and a viewer window for it (Mutter's development kit, or a gnome-shell
         * that still has --nested). A link counts even when its target is not valid on this side.
         */
        fun desktopPresent(root: File, d: String, shell: Boolean = false): Boolean {
            fun has(rel: String) = File(root, rel).let { it.exists() || Files.isSymbolicLink(it.toPath()) }
            return when (d.removeSuffix("-apps")) {
                "xfce" -> has("usr/bin/xfsettingsd") && (shell || (has("usr/bin/xfce4-panel") && has("usr/bin/xfdesktop")))
                "plasma" -> has("usr/bin/startplasma-wayland")
                "gnome" -> has("usr/bin/gnome-shell") && (devkitViewer(root) || gnomeShellMajor(root).let { it == null || it < 51 })
                else -> true
            }
        }

        /**
         * Whether GNOME in [root] runs in Mutter's viewer window (Shell 50 and newer with the viewer, or 51 and newer),
         * not nested as an X11 window (an older Shell, Debian's 48): what `kestrel-gnome` decides when it starts.
         */
        fun gnomeViewer(root: File): Boolean {
            val major = gnomeShellMajor(root)
            if (major != null && major < 49) return false
            return devkitViewer(root) || (major ?: 0) >= 51
        }

        /** Mutter's development kit window program, in the paths `kestrel-desktopd` looks in. */
        private fun devkitViewer(root: File): Boolean {
            if (listOf("usr/libexec/mutter-devkit", "usr/lib/mutter-devkit", "usr/lib64/mutter-devkit").any { File(root, it).exists() }) return true
            return File(root, "usr/lib").listFiles { f -> f.name.endsWith("-linux-gnu") }.orEmpty().any { File(it, "mutter-devkit").exists() }
        }

        /**
         * The major version of the installed gnome-shell from dpkg's status (null: not a dpkg system, or not found).
         * GNOME Shell 51 dropped --nested; the guest asks the program itself, which the app cannot run.
         */
        fun gnomeShellMajor(root: File): Int? = try {
            val f = File(root, "var/lib/dpkg/status")
            if (!f.isFile) null else gnomeShellMajorOf(f.useLines { it.toList() })
        } catch (_: Exception) { null }

        /** [gnomeShellMajor] from the lines of a dpkg status file. */
        fun gnomeShellMajorOf(lines: List<String>): Int? {
            var inShell = false
            for (l in lines) {
                if (l.startsWith("Package:")) inShell = l.substring(8).trim() == "gnome-shell"
                else if (inShell && l.startsWith("Version:")) {
                    // "1:50.2-1" or "51~beta-1": an epoch, then the major number
                    return l.substring(8).trim().substringAfter(':').takeWhile { it.isDigit() }.toIntOrNull()
                }
            }
            return null
        }

        /**
         * Whether the root has a web browser other than Kestrel's link handler: a desktop entry in the
         * usual folders that handles `x-scheme-handler/https` and is not `kestrel-open.desktop`.
         */
        fun hasLinuxBrowser(root: File): Boolean =
            listOf("usr/share/applications", "usr/local/share/applications").any { rel ->
                File(root, rel).listFiles { f -> f.name.endsWith(".desktop") && f.name != "kestrel-open.desktop" && f.isFile }.orEmpty().any { f ->
                    try { handlesHttps(f.readLines()) } catch (_: Exception) { false }
                }
            }

        /** Whether the lines of a desktop entry make it a handler of https links that is not Kestrel's (Hidden entries are not). */
        fun handlesHttps(lines: List<String>): Boolean {
            val mime = lines.firstOrNull { it.startsWith("MimeType=") }?.substringAfter('=')?.split(';') ?: return false
            if ("x-scheme-handler/https" !in mime) return false
            if (lines.any { it.trim() == "Hidden=true" }) return false
            return lines.none { it.startsWith("Exec=") && it.contains("kestrel-open") }
        }

        /**
         * Writes where links open (`android` or `linux`) to `links` in the shared run directory, which is
         * /run/kestrel in the guest: kestrel-open reads it at each link. Atomic, and readable by the guest user.
         */
        fun writeLinks(run: File, mode: String): Boolean = try {
            run.mkdirs()
            val tmp = File(run, "links.tmp")
            tmp.writeText(if (mode == "linux") "linux\n" else "android\n")
            tmp.setReadable(true, false)
            tmp.renameTo(File(run, "links"))
        } catch (_: Exception) { false }

        /**
         * Whether Linux apps get their own Android windows: on a [desktop] (as `Compositor.desktopChoice` names it)
         * whose own compositor fills Kestrel's window, KDE Plasma's or GNOME's ("plasma", "gnome"), never; else by the
         * system's [windows] mode ("apps", "one", "auto": Samsung DeX, [dex]). The Touch shell ("touch", and with KDE
         * Plasma or GNOME "plasma-apps", "gnome-apps") is Kestrel's own desktop: its apps get their windows as XFCE's do.
         */
        fun appWindows(desktop: String?, windows: String?, dex: Boolean): Boolean = when {
            desktop == "plasma" || desktop == "gnome" -> false
            windows == "apps" -> true
            windows == "one" -> false
            else -> dex
        }

        /** The windows mode as metadata spells it, from the preference's older spelling. */
        fun windowsOf(pref: String) = when (pref) {
            "per_app", "apps" -> "apps"
            "desktop", "one" -> "one"
            else -> "auto"
        }

        /** The `KEY=value` lines of the rootfs's os-release (not followed through a symbolic link out of the root). */
        fun osRelease(root: File): Map<String, String> {
            val f = listOf("etc/os-release", "usr/lib/os-release").map { File(root, it) }
                .firstOrNull { it.isFile && !Files.isSymbolicLink(it.toPath()) } ?: return emptyMap()
            return try {
                f.readLines().mapNotNull { l ->
                    val i = l.indexOf('=')
                    if (i <= 0 || l.startsWith("#")) null else l.substring(0, i) to l.substring(i + 1).trim().trim('"')
                }.toMap()
            } catch (_: Exception) { emptyMap() }
        }

        private fun toJson(i: SystemInfo): Map<String, Any?> = linkedMapOf(
            "v" to 1, "id" to i.id, "name" to i.name, "distro" to i.distro, "version" to i.version,
            "scale" to i.scale, "gpu" to i.gpu, "windows" to i.windows, "shell" to i.shell,
            "pendingDesktop" to i.pendingDesktop, "pendingShell" to i.pendingShell, "rootRefused" to i.rootRefused, "created" to i.created,
            "apps" to i.apps, "keyboardMode" to i.keyboardMode, "links" to i.links, "touchFriendly" to i.touchFriendly, "flatpakGpu" to i.flatpakGpu,
            "installFailure" to i.installFailure?.let { f -> linkedMapOf<String, Any?>("desktop" to f.desktop, "reason" to f.reason, "done" to f.done) },
            "create" to i.create?.let { c -> linkedMapOf<String, Any?>(
                "stage" to c.stage, "done" to c.done, "total" to c.total, "base" to c.base, "entry" to c.entry,
                "desktop" to c.desktop, "shell" to c.shell, "apps" to c.apps, "root" to c.root, "user" to c.user,
                "setupDone" to c.setupDone, "passwordSet" to c.passwordSet, "error" to c.error, "complete" to c.complete,
            ) },
        )

        /** Reads every field tolerantly: a file from a newer version with more fields still loads. */
        @Suppress("UNCHECKED_CAST")
        private fun fromJson(j: Any?, id: String): SystemInfo {
            val m = j as Map<String, Any?>
            fun s(o: Map<String, Any?>, k: String, d: String = "") = o[k] as? String ?: d
            fun b(o: Map<String, Any?>, k: String, d: Boolean) = o[k] as? Boolean ?: d
            fun n(o: Map<String, Any?>, k: String) = (o[k] as? Number)?.toLong() ?: 0L
            val c = m["create"] as? Map<String, Any?>
            val fail = m["installFailure"] as? Map<String, Any?>
            return SystemInfo(
                id = id, name = s(m, "name", id), distro = s(m, "distro"), version = s(m, "version"),
                scale = (m["scale"] as? Number)?.toFloat(), gpu = b(m, "gpu", true), windows = windowsOf(s(m, "windows", "auto")),
                shell = b(m, "shell", false), pendingDesktop = m["pendingDesktop"] as? String, pendingShell = b(m, "pendingShell", false),
                rootRefused = b(m, "rootRefused", false), created = n(m, "created"),
                apps = s(m, "apps", "minimal").let { a -> if (a == "full") a else "minimal" },
                keyboardMode = s(m, "keyboardMode", "lift").let { k -> if (k == "zoom" || k == "resize") k else "lift" },
                links = if (s(m, "links") == "linux") "linux" else "android",
                touchFriendly = b(m, "touchFriendly", false),
                flatpakGpu = b(m, "flatpakGpu", true),
                installFailure = fail?.let { f -> s(f, "desktop").takeIf { it.isNotEmpty() }?.let { InstallFailure(it, s(f, "reason"), n(f, "done")) } },
                create = c?.let { Creating(
                    stage = s(it, "stage"), done = n(it, "done"), total = n(it, "total"), base = s(it, "base"), entry = s(it, "entry"),
                    desktop = s(it, "desktop", "xfce"), shell = b(it, "shell", false), apps = s(it, "apps", "minimal").let { a -> if (a == "full") a else "minimal" }, root = b(it, "root", false), user = s(it, "user"),
                    setupDone = b(it, "setupDone", false), passwordSet = b(it, "passwordSet", false), error = it["error"] as? String, complete = b(it, "complete", false),
                ) },
            )
        }
    }

    /** A small JSON reader and writer (objects, arrays, strings, numbers, booleans, null), so the store runs on a plain JVM in tests. */
    internal object Json {
        fun write(v: Any?): String = StringBuilder().also { put(it, v) }.toString()

        private fun put(o: StringBuilder, v: Any?) {
            when (v) {
                null -> o.append("null")
                is Boolean, is Int, is Long -> o.append(v.toString())
                is Float -> o.append(v.toString())
                is Double -> o.append(v.toString())
                is String -> str(o, v)
                is Map<*, *> -> { o.append('{'); var first = true
                    for ((k, x) in v) { if (!first) o.append(','); first = false; str(o, k as String); o.append(':'); put(o, x) }
                    o.append('}') }
                is List<*> -> { o.append('['); v.forEachIndexed { i, x -> if (i > 0) o.append(','); put(o, x) }; o.append(']') }
                else -> throw IllegalArgumentException("not JSON: ${v.javaClass}")
            }
        }

        private fun str(o: StringBuilder, s: String) {
            o.append('"')
            for (c in s) when {
                c == '"' -> o.append("\\\""); c == '\\' -> o.append("\\\\")
                c == '\n' -> o.append("\\n"); c == '\r' -> o.append("\\r"); c == '\t' -> o.append("\\t")
                c < ' ' -> o.append("\\u%04x".format(c.code))
                else -> o.append(c)
            }
            o.append('"')
        }

        fun parse(s: String): Any? {
            val p = Reader(s)
            val v = p.value()
            p.ws()
            if (p.i != s.length) throw IllegalArgumentException("trailing text")
            return v
        }

        private class Reader(val s: String) {
            var i = 0
            fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
            fun value(): Any? {
                ws()
                if (i >= s.length) throw IllegalArgumentException("unexpected end")
                return when (val c = s[i]) {
                    '{' -> { i++; val m = linkedMapOf<String, Any?>(); ws()
                        if (s[i] == '}') { i++ } else while (true) {
                            ws(); val k = string(); ws(); expect(':'); m[k] = value(); ws()
                            if (s[i] == ',') i++ else { expect('}'); break }
                        }; m }
                    '[' -> { i++; val l = ArrayList<Any?>(); ws()
                        if (s[i] == ']') { i++ } else while (true) {
                            l.add(value()); ws(); if (s[i] == ',') i++ else { expect(']'); break }
                        }; l }
                    '"' -> string()
                    't' -> lit("true", true); 'f' -> lit("false", false); 'n' -> lit("null", null)
                    else -> if (c == '-' || c.isDigit()) number() else throw IllegalArgumentException("unexpected '$c' at $i")
                }
            }
            fun expect(c: Char) { if (i >= s.length || s[i] != c) throw IllegalArgumentException("expected '$c' at $i"); i++ }
            fun lit(w: String, v: Any?): Any? { if (!s.startsWith(w, i)) throw IllegalArgumentException("bad literal at $i"); i += w.length; return v }
            fun number(): Number {
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
                val t = s.substring(st, i)
                return t.toLongOrNull() ?: t.toDouble()
            }
            fun string(): String {
                expect('"')
                val o = StringBuilder()
                while (true) {
                    if (i >= s.length) throw IllegalArgumentException("unterminated string")
                    val c = s[i++]
                    if (c == '"') return o.toString()
                    if (c != '\\') { o.append(c); continue }
                    when (val e = s[i++]) {
                        'n' -> o.append('\n'); 'r' -> o.append('\r'); 't' -> o.append('\t'); 'b' -> o.append('\b')
                        'f' -> o.append('\u000c'); 'u' -> { o.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                        else -> o.append(e)
                    }
                }
            }
        }
    }
}

/**
 * What kestrel-init says about the desktop of the running session, in `run/session-state` (one line):
 * `desktop NAME`, `none` (no startable desktop) or `failed REASON` (for example the desktop user is missing).
 * Missing, empty or unknown text is no answer (an older bundle): the callers keep their own check.
 */
sealed class GuestDesktop {
    data class Started(val name: String) : GuestDesktop()
    data object None : GuestDesktop()
    data class Failed(val reason: String) : GuestDesktop()

    companion object {
        fun parse(text: String?): GuestDesktop? {
            val line = text?.lineSequence()?.firstOrNull()?.trim().orEmpty()
            val word = line.substringBefore(' ')
            val rest = line.substringAfter(' ', "").trim()
            return when (word) {
                "desktop" -> if (rest.isNotEmpty()) Started(rest) else null
                "none" -> if (rest.isEmpty()) None else null
                "failed" -> Failed(rest.ifEmpty { "The desktop could not be started." })
                else -> null
            }
        }

        fun read(paths: Paths): GuestDesktop? = try {
            File(paths.run, "session-state").takeIf { it.isFile && it.length() < 4096 }?.readText()?.let(::parse)
        } catch (_: Exception) { null }

        /** The file belongs to one session: gone before the next starts, so an old answer is never read. */
        fun clear(paths: Paths) { try { File(paths.run, "session-state").delete() } catch (_: Exception) {} }
    }
}
