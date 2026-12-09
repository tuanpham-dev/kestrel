package app.kestrel.linux.ui.settings

import app.kestrel.linux.BuildConfig
import android.content.Intent
import android.widget.TextView
import app.kestrel.linux.session.Maintenance
import app.kestrel.linux.session.RootMode
import app.kestrel.linux.session.Supervisor
import app.kestrel.linux.session.Systems
import app.kestrel.linux.install.Installer
import app.kestrel.linux.ui.DesktopInstall
import java.io.File
import kotlin.concurrent.thread

/**
 * Settings → Linux systems: systems are made, started, switched and removed on Home (a link here),
 * and this page keeps the edited system's storage use, Android's shared files, and backup
 * and restore.
 */
class SystemsPage(c: SettingsCtx) : Page(c) {
    override val title = "Linux systems"

    private lateinit var storage: TextView
    private lateinit var backupStatus: TextView
    private var filesAccess: android.widget.Button? = null
    private var filesNote: TextView? = null
    private val locked = mutableListOf<android.view.View>()
    private var destroyed = false

    private fun status(t: String) = c.onUi { backupStatus.text = t }
    /** Backup, restore and the cache wipe wait while a desktop installs: Linux must keep running, and apt uses the cache. */
    private fun installingNote(): String? = (DesktopInstall.state as? DesktopInstall.State.Running)?.let {
        "${DesktopNames.being(it)}${if (it.system != c.systemId && it.system.isNotEmpty()) " in ${c.paths.label(it.system)}" else ""}. Wait until it is done."
    }

    private fun buttonsEnabled(on: Boolean) = c.onUi { for (b in locked) b.isEnabled = on }

    override fun build() {
        val ui = c.ui
        val sec = ui.section("Linux systems")
        ui.note(sec, "Settings here are for ${c.name}. Add, start, switch and remove systems on Home.")
        ui.button(sec, "Open Home", null) { c.openHome() }

        val store = ui.section("Storage of ${c.name}")
        storage = ui.note(store, "Measuring…").apply { textSize = 15f; setTextColor(ui.primary) }
        val clear = ui.button(store, "Clear package cache", "Downloaded packages; apt fetches them again when needed") {
            installingNote()?.let { n -> c.onUi { storage.text = n }; thread { Thread.sleep(2500); measure() }; return@button }
            thread {
                val rootfs = c.paths.rootfsOf(c.systemId)
                // root mode: the cache is root's
                if (RootMode.enabled(c.host, c.systemId)) {
                    val p = File(rootfs, "var/cache/apt").path.replace("'", "'\\''")
                    RootMode.su("rm -f '$p'/archives/*.deb '$p'/archives/partial/* '$p'/*.bin", 120)
                }
                File(rootfs, "var/cache/apt/archives").listFiles()?.filter { it.name.endsWith(".deb") }?.forEach { it.delete() }
                File(rootfs, "var/cache/apt/archives/partial").listFiles()?.forEach { it.delete() }
                // like apt-get clean: the binary package caches are rebuilt when apt needs them
                for (f in listOf("pkgcache.bin", "srcpkgcache.bin")) File(rootfs, "var/cache/apt/$f").delete()
                // the installer's own downloads, unless a creation is using them
                if (Systems.of(c.host).list().none { it.create != null }) File(c.paths.files, "download").deleteRecursively()
                measure()
            }
        }

        installingNote()?.let { n -> clear.isEnabled = false; ui.note(store, "Clearing the cache is off: $n") }

        // Android's shared storage (Downloads, Pictures…) at /sdcard and ~/Android in Linux (not in the Google Play variant)
        if (!BuildConfig.PLAY) {
            filesAccess = ui.button(store, "Android files in Linux", null) {
                try {
                    c.host.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, android.net.Uri.parse("package:${c.host.packageName}")))
                } catch (_: android.content.ActivityNotFoundException) {
                    c.host.startActivity(Intent(android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            }
            filesNote = ui.note(store, "")
            updateFilesAccess()
        } else {
            filesNote = ui.note(store, "")
            updateFilesAccess()
        }

        val backup = ui.section("Backup of ${c.name}")
        backupStatus = ui.note(backup, "One archive in Downloads/Kestrel with the whole Linux system. Linux stops while it runs.")
        locked += ui.button(backup, "Back up Linux", null) { runBackup() }
        installingNote()?.let { status("Back up and restore are off: $it") }
        locked += ui.button(backup, "Restore from a backup…", "Makes a new Linux system from the backup; none is replaced") {
            c.host.startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zstd", "application/octet-stream")), RESTORE)
        }
        if (Maintenance.active) buttonsEnabled(false)
        thread { measure() }
    }

    override fun onResume() { if (::storage.isInitialized) updateFilesAccess() }
    override fun onDestroy() { destroyed = true }

    /** Shows whether Linux sees Android's shared storage (all-files access, bound at /sdcard). */
    private fun updateFilesAccess() {
        if (BuildConfig.PLAY) { filesNote?.text = sharedNote(); return }
        val b = filesAccess ?: return
        val on = android.os.Environment.isExternalStorageManager()
        // turning the access off makes Android stop the app, and Linux with it
        val summary = if (on) "On: Downloads, Pictures and the rest are in ~/Android (/sdcard). Turning it off stops Linux at once (Android restarts Kestrel)."
            else "Off: tap to let Linux apps open and save files in Downloads, Pictures and the rest (~/Android). Applies when Linux next starts."
        b.contentDescription = "Android files in Linux. $summary"
        filesNote?.text = summary
    }

    /** The Google Play variant's shared folder note: where it is, and when it is not available. */
    private fun sharedNote(): String {
        val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), Supervisor.SHARED_NAME)
        val ready = dir.isDirectory && dir.canWrite()
        val fixed = "A folder named Shared that you made yourself is left alone: use ${Supervisor.SHARED_MOUNT}."
        return if (ready) "Shared folder: files saved in ~/Shared (${Supervisor.SHARED_MOUNT}) appear in Downloads/${Supervisor.SHARED_NAME}. $fixed\n" +
            "To bring a file from Android, copy it into the Linux home in the Files app. " +
            "No links or file modes; names that differ only in capitals are the same. " +
            "A file left there by an earlier install cannot be saved over: use another name."
        else "Shared folder: not available now. Downloads/${Supervisor.SHARED_NAME} is made when Linux starts; until then ~/Shared does not work. $fixed"
    }

    /** Stops Linux, writes the backup, reports where. */
    private fun runBackup() {
        installingNote()?.let { status("Backup refused. $it"); return }
        buttonsEnabled(false)
        thread {
            try {
                status("Stopping Linux…")
                Maintenance.run(c.host, "Backing up Linux…") {
                    app.kestrel.linux.backup.Backup(c.host, c.paths).export(c.systemId) { n -> status("Backing up: %.0f MB written".format(n / 1e6)) }
                }
                status("Backup saved in Downloads/Kestrel. Open Kestrel to start Linux again.")
            } catch (e: Exception) {
                status("Backup failed: ${e.message}")
            }
            buttonsEnabled(true)
        }
    }

    override fun onResult(code: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (code != RESTORE || resultCode != android.app.Activity.RESULT_OK) return
        installingNote()?.let { status("Restore refused. $it"); return }
        buttonsEnabled(false)
        thread {
            try {
                status("Stopping Linux…")
                // a restore makes a new system next to the others; none is replaced
                val newId = Systems.of(c.host).newId()
                Maintenance.run(c.host, "Restoring Linux…") {
                    val size = c.host.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
                    val input = c.host.contentResolver.openInputStream(uri) ?: throw java.io.IOException("cannot read the backup")
                    Installer(c.host, c.paths) { p ->
                        if (p.stage == Installer.Stage.UNPACK) status("Restoring: %.0f MB".format(p.done / 1e6))
                    }.restore(input, size, newId)
                    // a backup made in root mode names the desktop user by its device's app uid;
                    // it unpacks with the trap backend's ownership, so the account is renumbered
                    RootMode.renumberRestored(c.paths, newId)
                }
                status("Restored as a new system. Find it on Home to start it.")
            } catch (e: Exception) {
                status("Restore failed: ${e.message}")
            }
            buttonsEnabled(true)
        }
    }

    /** The three storage figures: the Linux system, the package cache, user files. */
    private fun measure() {
        val rootfs = c.paths.rootfsOf(c.systemId)
        val home = du(File(rootfs, "home")) + du(File(rootfs, "root"))
        val cache = du(File(rootfs, "var/cache/apt")) + du(File(c.paths.files, "download"))
        val all = du(rootfs)
        val system = (all - home - du(File(rootfs, "var/cache/apt"))).coerceAtLeast(0)
        val free = c.paths.files.usableSpace
        c.onUi {
            if (!destroyed) storage.text = "Linux system: ${mb(system)}\nPackage cache: ${mb(cache)}\nUser files: ${mb(home)}\nFree on the device: ${mb(free)}"
        }
    }

    private fun du(f: File): Long {
        if (!f.exists()) return 0
        // root mode: root's directories are closed to the app
        val out = if (RootMode.enabled(c.host, c.systemId)) {
            RootMode.su("/system/bin/du -sk '" + f.path.replace("'", "'\\''") + "' 2>/dev/null", 120).second
        } else {
            val p = ProcessBuilder("/system/bin/du", "-sk", f.path).redirectErrorStream(false).start()
            p.inputStream.bufferedReader().readText().also { p.waitFor() }
        }
        return (out.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0) * 1024
    }

    private fun mb(b: Long) = if (b >= 1_000_000_000) "%.1f GB".format(b / 1e9) else "${b / 1_000_000} MB"

    companion object { const val RESTORE = 69 }
}
