package app.kestrel.linux.session

import android.content.Context
import java.io.File

/**
 * Where the app keeps the Linux systems and their runtime files. Several systems can be installed
 * side by side; one is active and is the one Linux starts next. A system's folder is its stable ID
 *: `s-` and 12 hex digits for systems made by the wizard, or the folder a system from before
 * IDs already had (`guest` for Debian, `sys-<distro>`), which keeps it. The name people see is in
 * the system's metadata ([Systems]). The active one is remembered in the "systems" preferences,
 * the one running now in [running].
 */
class Paths(ctx: Context) {
    /** Executables shipped as libraries: libkestrel_run.so, libburrow.so, libzstd_cli.so. */
    val lib = File(ctx.applicationInfo.nativeLibraryDir)
    val files: File = ctx.filesDir
    /** A debuggable (development) build: debug aids such as `debug-start-delay` work only here. */
    val debuggable = ctx.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private val prefs = ctx.getSharedPreferences("systems", Context.MODE_PRIVATE)

    /** The active system's directory name. */
    val system: String get() = prefs.getString("current", DEFAULT)?.takeIf { validName(it) } ?: DEFAULT
    /** The active Linux root filesystem (the installer puts it there; tools/install-image.sh in development). */
    val rootfs: File get() = rootfsOf(system)
    /** Burrow's state (hard-link and owner bookkeeping, path-cache counter), outside the rootfs. */
    val state: File get() = stateOf(system)
    /** Shared runtime directory: Wayland socket, allocator socket; /run/kestrel in the guest. */
    val run = File(files, "run")
    /** Where the Play variant hands the Windows bundle over: the app's own folder, bound read-only at /run/kestrel/packs. */
    val handover = File(files, "pack-handover")
    val logs = File(files, "logs")
    val launcher = File(lib, "libkestrel_run.so")

    fun rootfsOf(name: String) = File(files, name)
    fun stateOf(name: String) = File(files, "state-$name")

    fun isInstalled() = isSystem(rootfsOf(system))

    /** The installed systems' directory names, the active one included. A system still being created (`meta.create`) is not one: it is never selected or started. */
    fun installed(): List<String> =
        (files.listFiles() ?: emptyArray()).map { it.name }.filter { validName(it) && isSystem(rootfsOf(it)) && !creating(it) }.sorted()

    /** System [name] has an unfinished creation (its metadata says so). */
    fun creating(name: String): Boolean = Systems(files).load(name)?.create != null

    /**
     * A system's name for people: the name in its metadata (which holds the os-release name for a
     * system from before names), else PRETTY_NAME from its os-release, else its ID.
     */
    fun label(name: String): String {
        Systems(files).load(name)?.name?.takeIf { it.isNotBlank() }?.let { return it }
        val os = listOf("etc/os-release", "usr/lib/os-release").map { File(rootfsOf(name), it) }.firstOrNull { it.isFile && !isLink(it) }
        val pretty = try {
            os?.readLines()?.firstOrNull { it.startsWith("PRETTY_NAME=") }?.substringAfter('=')?.trim()?.trim('"')
        } catch (_: Exception) { null }
        return pretty?.takeIf { it.isNotBlank() && it.length < 80 } ?: name
    }

    /** The desktop user's name in system [id]: who has uid 70000, whatever the name is. */
    fun desktopUser(id: String): String = account(rootfsOf(id), android.os.Process.myUid()).first

    /**
     * The desktop user's home folder in system [id], as a path in the app's files: the home of the
     * passwd entry of uid 70000, `home/kestrel` when there is none.
     */
    fun desktopHome(id: String): File = File(rootfsOf(id), account(rootfsOf(id), android.os.Process.myUid()).second)

    /** Makes [name] the system Linux starts next. */
    fun select(name: String): Boolean = validName(name) && isSystem(rootfsOf(name)) && !creating(name) && prefs.edit().putString("current", name).commit()

    companion object {
        const val DEFAULT = "guest"

        /** The system a Linux session runs right now (set by the supervisor), null when none. */
        @Volatile var running: String? = null

        /** A system that must not be removed or replaced under a session: running or active. */
        fun inUse(p: Paths, name: String) = name == running || name == p.system

        private val ID = Regex("s-[0-9a-f]{12}")
        private val LEGACY = Regex("sys-[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

        /** A new ID (`s-` and 12 hex digits), or a legacy folder name: `guest`, or `sys-` and a distro id ([A-Za-z0-9._-]). Never a path. */
        fun validName(n: String) = n == DEFAULT || ID.matches(n) ||
            (LEGACY.matches(n) && !n.endsWith(".dead") && !n.endsWith("-new") && !n.endsWith("-old"))

        private const val FALLBACK_USER = "kestrel"
        private const val FALLBACK_HOME = "home/kestrel"
        private val USER_NAME = Regex("[A-Za-z_][A-Za-z0-9_.-]{0,31}")

        /**
         * The desktop user of the root filesystem [root] and the home folder (relative to it): the
         * passwd entry of uid 70000 (the trap backend, where every system keeps it); else the one with
         * [appUid], the app's own uid, which root mode gives the user; else the user
         * `etc/kestrel/desktop-user` names; else `kestrel`. A name or home that is not plain (the
         * guest's own file) is not used.
         */
        fun account(root: File, appUid: Int): Pair<String, String> {
            try {
                val entries = File(root, "etc/passwd").readLines().map { it.split(":") }.filter { it.size >= 6 }
                fun byUid(u: Int) = entries.firstOrNull { it[2].toIntOrNull() == u }
                val named = try { File(root, "etc/kestrel/desktop-user").readText().trim() } catch (_: Exception) { "" }
                val e = byUid(70000) ?: byUid(appUid) ?: entries.firstOrNull { it[0] == named }
                if (e != null && USER_NAME.matches(e[0])) {
                    val home = e[5].trim().trim('/')
                    // a folder inside the rootfs, never a way out of it
                    if (home.isNotEmpty() && home.length < 200 && home.split('/').none { it == ".." || it == "." || it.isEmpty() })
                        return e[0] to home
                }
            } catch (_: Exception) {}
            return FALLBACK_USER to FALLBACK_HOME
        }

        private fun isLink(f: File) = try { android.system.Os.lstat(f.path).st_mode and 0xF000 == 0xA000 } catch (_: Exception) { false }

        /**
         * A Kestrel Linux system: kestrel-init in /usr/sbin (a directory, or a link to bin), or, with the
         * `kestrel-session` package removed (the app's guest tools do its job), an os-release and
         * Kestrel's /etc/kestrel directory.
         */
        fun isSystem(root: File): Boolean {
            val sbin = File(root, "usr/sbin")
            val dir = if (isLink(sbin)) File(root, "usr/bin") else sbin
            return File(dir, "kestrel-init").let { it.exists() || isLink(it) } ||
                (File(root, "etc/os-release").exists() && File(root, "etc/kestrel").isDirectory)
        }
    }
}
