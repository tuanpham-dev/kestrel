package app.kestrel.linux.backup

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import app.kestrel.linux.BuildConfig
import app.kestrel.linux.install.Installer
import app.kestrel.linux.session.Paths
import java.io.File
import kotlin.concurrent.thread

/**
 * Backs the Linux system up into one archive in Downloads/Kestrel: `tar` running as
 * guest root under the runtime, so the archive holds the system as Linux sees it — owners from
 * the runtime's owner records, hard links as hard links, symlinks as symlinks — compressed with
 * zstd. [app.kestrel.linux.install.Installer.restore] unpacks it the same way an image is
 * unpacked. The session must be stopped (a consistent package database).
 *
 * The system's metadata (`files/systems/<id>/meta.json`: its name and its own values) is outside
 * the root filesystem, so it is bound into the guest at `/`[META_DIR] while tar runs and travels in
 * the archive; a restore reads it back and gives it to the new system.
 */
class Backup(private val ctx: Context, private val paths: Paths) {
    /** Backs up system [system]. Progress: bytes of archive written so far. */
    fun export(system: String, progress: (Long) -> Unit): Uri {
        require(Paths.validName(system) && Paths.isSystem(paths.rootfsOf(system))) { "no such system" }
        val rootfs = paths.rootfsOf(system)
        val rootMode = app.kestrel.linux.session.RootMode.enabled(ctx, system)
        // its metadata is made now for a system that has none (a legacy folder), so the archive always carries it
        app.kestrel.linux.session.Systems.of(ctx).get(system)
        val meta = File(paths.files, "systems/$system")
        // the mount point (root mode's root stage makes its own); the bound folder shows through it
        val mountPoint = File(rootfs, META_DIR)
        if (!rootMode) mountPoint.mkdirs()
        // the empty mount-point directories whose entries the archive gets (see the tar command)
        val mounts = File(paths.files, "backup-mounts-$system")
        Installer.removeTree(mounts)
        // (modes: 0555, 0555, 0755, 0755 and 1777)
        for ((d, mode) in listOf("proc" to 0b101101101, "sys" to 0b101101101, "dev" to 0b111101101, "run" to 0b111101101, "tmp" to 0b1111111111)) {
            File(mounts, d).mkdirs()
            android.system.Os.chmod(File(mounts, d).path, mode)
        }
        val mountsPoint = File(rootfs, MOUNTS_DIR)
        if (!rootMode) mountsPoint.mkdirs()
        val name = "kestrel-backup-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.ROOT).format(java.util.Date()) + ".tar.zst"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "application/zstd")
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Kestrel")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: throw java.io.IOException("cannot create $name")
        try {
            val tar = ProcessBuilder(
                // root mode: real owners, which only root reads (the trap backend sees the app's own files)
                paths.launcher.path, "--backend", if (rootMode) "root" else "trap",
                "--rootfs", rootfs.path, "--state", paths.stateOf(system).path,
                "--bind", "${meta.path}:/$META_DIR", "--bind", "${mounts.path}:/$MOUNTS_DIR",
                "--", "/usr/bin/env", "-i", "PATH=/usr/sbin:/usr/bin:/sbin:/bin", "LC_ALL=C.UTF-8",
                "/bin/tar", "-C", "/", "-cpf", "-", "--numeric-owner",
                // (no --sparse: its entries are a GNU extension the restore does not read; zstd
                // shrinks the zeros anyway)
                // The mount-point directories stay in, with their modes (/tmp 1777), but tar must not open
                // them (`./sys` refuses that here, "Cannot open: Permission denied", even with
                // --no-recursion): their entries come from empty folders of the same modes, bound at
                // /$MOUNTS_DIR. The recursive pass leaves the real ones out with what is in them, and the
                // runtime's own files, shared storage and caches. (--exclude applies to the names after it.)
                "-C", "/$MOUNTS_DIR", "--no-recursion", "./proc", "./sys", "./dev", "./run", "./tmp", "--recursion", "-C", "/",
                "--exclude=./proc", "--exclude=./sys", "--exclude=./dev", "--exclude=./run", "--exclude=./tmp", "--exclude=./$MOUNTS_DIR",
                "--exclude=./sdcard", *playExcludes(), "--exclude=./.l2s", "--exclude=./.kestrel-*",
                // the metadata is carried, the list of recently started apps (and its temporary file) is not
                "--exclude=./$META_DIR/recent-apps*",
                "--exclude=./var/cache/apt/archives/*.deb", "--exclude=./var/cache/apt/*.bin",
                ".",
            ).redirectError(ProcessBuilder.Redirect.PIPE).start()
            val zstd = ProcessBuilder(File(paths.lib, "libzstd_cli.so").path, "-c", "-q", "-3", "-T0").start()
            val errors = StringBuilder()
            val errThread = thread(name = "kestrel-backup-err") {
                tar.errorStream.bufferedReader().forEachLine { if (errors.length < 4000) errors.append(it).append('\n') }
            }
            val pump = thread(name = "kestrel-backup-pump") {
                try { tar.inputStream.use { i -> zstd.outputStream.use { o -> i.copyTo(o, 1 shl 20) } } }
                catch (e: java.io.IOException) { Log.w(TAG, "tar → zstd: $e") }
            }
            var written = 0L
            resolver.openOutputStream(uri)!!.use { out ->
                val buf = ByteArray(1 shl 20)
                zstd.inputStream.use { i ->
                    while (true) {
                        val n = i.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        written += n
                        progress(written)
                    }
                }
            }
            pump.join(); errThread.join()
            val tc = tar.waitFor(); val zc = zstd.waitFor()
            // tar's 1 means "some files changed while being read" (still a usable archive), but
            // the launcher also exits 1 when it cannot run tar at all: only the former is accepted
            val changedOnly = tc == 1 && errors.lines().filter { it.isNotBlank() }.all { "file changed as we read it" in it || "socket ignored" in it }
            if ((tc != 0 && !changedOnly) || zc != 0) throw java.io.IOException("backup failed (tar $tc, zstd $zc): ${errors.lines().filter { it.isNotBlank() }.take(3).joinToString("; ")}")
            // a Linux system is hundreds of MB even compressed: a tiny archive means tar saw nothing
            if (written < MIN_BYTES) throw java.io.IOException("backup failed: only $written bytes written")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            Log.i(TAG, "backup $name: $written bytes")
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        } finally {
            if (!rootMode) { mountPoint.delete(); mountsPoint.delete() }
            Installer.removeTree(mounts)
        }
    }

    /** The Google Play variant's shared folder is Android's, bound from outside: never in a backup. The standard build's arguments are unchanged. */
    private fun playExcludes(): Array<String> = if (BuildConfig.PLAY) arrayOf("--exclude=./media/kestrel-shared") else emptyArray()

    companion object {
        const val TAG = "kestrel-backup"
        /** Where the system's metadata is in an archive (not `.kestrel-*`, which a backup leaves out). */
        const val META_DIR = ".meta.kestrel"
        /** Where the folders holding the mount points' own entries are bound while tar runs (left out of the archive). */
        private const val MOUNTS_DIR = ".mounts.kestrel"
        private const val MIN_BYTES = 4L shl 20
    }
}
