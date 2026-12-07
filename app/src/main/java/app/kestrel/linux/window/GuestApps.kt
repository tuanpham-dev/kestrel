package app.kestrel.linux.window

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.kestrel.linux.session.Paths
import java.io.File

/**
 * The Linux system's applications, read from its `.desktop` files: names and icons for
 * the launcher window, task icons for per-app windows, and starting an app through the guest's
 * `kestrel-launchd` (a FIFO in the session's runtime directory).
 */
class GuestApps(private val paths: Paths, private val root: File = paths.rootfs) {
    data class App(val id: String, val name: String, val icon: String?, val wmClass: String?, val exec: String)

    private val home get() = paths.desktopHome(root.name)
    private val dirs get() = listOf(File(home, ".local/share/applications"), File(root, "usr/local/share/applications"), File(root, "usr/share/applications"),
        File(home, ".local/share/flatpak/exports/share/applications"), File(root, "var/lib/flatpak/exports/share/applications"), File(root, "var/lib/snapd/desktop/applications"))
    private val lookup by lazy { IconLookup(root, home) }

    /** The launcher [id] (a desktop id without `.desktop`), looked up in the same folders as [list]; null when there is none or it is hidden. */
    fun find(id: String): App? {
        if (!id.matches(Regex("[A-Za-z0-9._+-]+")) || id.startsWith(".")) return null
        for (d in dirs) {
            val f = File(d, "$id.desktop")
            if (f.exists()) return parse(id, f)
        }
        return null
    }

    /** Apps a menu shows: Type=Application, not NoDisplay/Hidden, sorted by name. */
    fun list(): List<App> {
        val seen = HashMap<String, App?>()
        for (d in dirs) {
            // the folder itself may be a link (Flatpak's exports): resolved inside the rootfs
            RootFs.resolve(root, d)?.listFiles { f -> f.name.endsWith(".desktop") }?.forEach { f ->
                val id = f.name.removeSuffix(".desktop")
                if (id !in seen) seen[id] = parse(id, f)
            }
        }
        return seen.values.filterNotNull().sortedBy { it.name.lowercase() }
    }

    /**
     * Reads a file of the Linux system, which the guest controls: its path is resolved inside the
     * rootfs (a link with an absolute target means the rootfs's own file), it must be a regular
     * file (not a FIFO or device) and at most [max] bytes.
     */
    private fun readGuestFile(f: File, max: Int): ByteArray? {
        return try {
            val real = RootFs.resolve(root, f)?.path ?: return null
            val fd = Os.open(real, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC or OsConstants.O_NONBLOCK, 0)
            try {
                val st = Os.fstat(fd)
                if (!OsConstants.S_ISREG(st.st_mode) || st.st_size > max) return null
                val b = ByteArray(st.st_size.toInt())
                var n = 0
                while (n < b.size) {
                    val r = Os.read(fd, b, n, b.size - n)
                    if (r <= 0) break
                    n += r
                }
                if (n == b.size) b else b.copyOf(n)
            } finally { Os.close(fd) }
        } catch (e: Exception) { null }
    }

    private fun parse(id: String, f: File): App? {
        val kv = HashMap<String, String>()
        var inEntry = false
        val text = readGuestFile(f, 64 * 1024)?.toString(Charsets.UTF_8) ?: return null
        for (line in text.lineSequence()) {
            when {
                line.startsWith("[") -> inEntry = line.trim() == "[Desktop Entry]"
                inEntry && '=' in line -> {
                    val k = line.substringBefore('=').trim()
                    if (k !in kv) kv[k] = line.substringAfter('=').trim()
                }
            }
        }
        if (kv["Type"] != "Application" || kv["NoDisplay"] == "true" || kv["Hidden"] == "true") return null
        // an app whose program is not installed (a bundle removed while the user's entries stay) is not offered
        if (!tryExecPresent(root, kv["TryExec"])) return null
        val name = kv["Name"] ?: return null
        val exec = kv["Exec"] ?: return null
        return App(id, name, kv["Icon"], kv["StartupWMClass"], exec)
    }

    /** The app a window's app_id (Wayland) or WM_CLASS (X11) belongs to. */
    fun forAppId(appId: String): App? {
        if (appId.isEmpty()) return null
        val a = appId.lowercase()
        val all = list()
        return all.firstOrNull { it.id.lowercase() == a }
            ?: all.firstOrNull { it.wmClass?.lowercase() == a }
            ?: all.firstOrNull { it.id.lowercase().endsWith(".$a") }
            ?: all.firstOrNull { it.exec.substringBefore(' ').substringAfterLast('/').lowercase() == a }
    }

    /**
     * The icon [name] (an `Icon=` value: a theme icon name or an absolute path in the system) as a [size] px bitmap:
     * PNG, SVG (drawn by [SvgRender]) or XPM; null when the system has no such file or it cannot be decoded.
     */
    fun icon(name: String?, size: Int = 96): Bitmap? {
        val f = lookup.find(name, size) ?: return null
        return when (f.kind) {
            IconLookup.Kind.PNG -> decode(f.file, size)
            IconLookup.Kind.SVG -> readGuestFile(f.file, 2 * 1024 * 1024)?.let { SvgRender.render(it, size) }
            IconLookup.Kind.XPM -> readGuestFile(f.file, 1024 * 1024)?.let { Xpm.decode(it) }?.let { x ->
                val b = Bitmap.createBitmap(x.argb, x.width, x.height, Bitmap.Config.ARGB_8888)
                if (x.width == size && x.height == size) b else Bitmap.createScaledBitmap(b, size, size, true)
            }
        }
    }

    /** [app]'s icon, never null: its `Icon=`, else a theme icon named like its id or window class, else a tile with its first letter. */
    fun iconFor(app: App, size: Int = 96): Bitmap =
        listOfNotNull(app.icon, app.id, app.wmClass).firstNotNullOfOrNull { n -> try { icon(n, size) } catch (_: Throwable) { null } }
            ?: LetterIcon.draw(app.name, app.id, size)

    /** Decodes an icon file of at most 4 MiB, subsampled to about [size] before allocating. */
    private fun decode(f: File, size: Int): Bitmap? {
        val data = readGuestFile(f, 4 * 1024 * 1024) ?: return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || bounds.outWidth > 8192 || bounds.outHeight > 8192) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= size && bounds.outHeight / (sample * 2) >= size) sample *= 2
        val b = BitmapFactory.decodeByteArray(data, 0, data.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        return if (b.width == size && b.height == size) b else Bitmap.createScaledBitmap(b, size, size, true)
    }

    /** Starts app [id] in the running session; false when the session (its launcher) is not up. */
    fun launch(id: String): Boolean {
        if (!id.matches(Regex("[A-Za-z0-9._+-]+")) || id.startsWith(".")) return false
        return send(id).also { if (it) recordUse(id) }
    }

    private companion object {
        val recentLock = Any()
    }

    private val recentFile get() = File(File(paths.files, "systems/${paths.system}"), "recent-apps")

    /** Apps started from Kestrel, the latest first (at most 20), for the phone quick menu's shortcut row. */
    fun recent(): List<String> = try { recentFile.readLines().filter { it.isNotBlank() } } catch (_: Exception) { emptyList() }

    /**
     * Read, change and replace under one lock (two quick launches keep both), through a temporary
     * file renamed over the list (a crash or a kill leaves the old list, never half of one).
     */
    private fun recordUse(id: String) {
        synchronized(recentLock) {
            try {
                val f = recentFile
                f.parentFile?.mkdirs()
                val tmp = File(f.parentFile, f.name + ".tmp")
                tmp.writeText((listOf(id) + recent().filter { it != id }).take(20).joinToString("\n") + "\n")
                if (!tmp.renameTo(f)) { tmp.delete() }
            } catch (_: Exception) {}
        }
    }

    /** Title-bar buttons for the window mode (kestrel-launchd's `!decorations`). */
    fun decorations(perApp: Boolean): Boolean = send(if (perApp) "!decorations per-app" else "!decorations desktop")

    /** Touch-friendly controls on or off (kestrel-launchd's `!touch`). */
    fun touchFriendly(on: Boolean): Boolean = send(if (on) "!touch on" else "!touch off")

    /** Linux's GTK theme dark or light (kestrel-launchd's `!theme`). */
    fun theme(dark: Boolean): Boolean = send(if (dark) "!theme dark" else "!theme light")

    /** Linux media players pause (Android audio focus lost) or play again (kestrel-launchd's `!media`). */
    fun media(play: Boolean): Boolean = send(if (play) "!media play" else "!media pause")

    /** Linux runs the guest tools' hook [name] (kestrel-launchd's `!hook NAME`: `libexec/hooks/NAME`, if there is one). */
    fun hook(name: String): Boolean {
        require(isHookName(name)) { "hook name must be [a-z0-9-]+: $name" }
        return send("!hook $name")
    }

    private fun send(line: String): Boolean {
        val id = line
        val fifo = File(paths.run, "launch")
        return try {
            // non-blocking: no reader (session not running) fails at once with ENXIO. The
            // directory is the guest's too: never through a symlink, and only into a FIFO
            val fd = Os.open(fifo.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            val bytes = "$id\n".toByteArray()
            try {
                if (!OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) return false
                Os.write(fd, bytes, 0, bytes.size)
            } finally { Os.close(fd) }
            true
        } catch (e: Exception) {
            Log.w("kestrel-apps", "send '$id': $e")
            false
        }
    }
}

/**
 * False when [tryExec] (a desktop file's `TryExec=` value) is an absolute path that is not a file inside the rootfs [root],
 * resolved there as every other path of the system is ([RootFs.resolve]: links stay inside the root). A program name
 * without a slash, an empty value or no value at all is not checked (true).
 */
internal fun tryExecPresent(root: File, tryExec: String?): Boolean {
    val t = tryExec?.trim().orEmpty()
    if (!t.startsWith("/")) return true
    val f = RootFs.resolve(root, File(root, t.trimStart('/'))) ?: return false
    return f.isFile
}

/** The names kestrel-launchd's `!hook NAME` accepts: lowercase letters, digits and dashes. */
internal fun isHookName(name: String): Boolean = Regex("[a-z0-9-]+").matches(name)
