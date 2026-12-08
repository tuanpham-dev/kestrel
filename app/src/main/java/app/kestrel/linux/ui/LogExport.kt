package app.kestrel.linux.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import app.kestrel.linux.session.Paths
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * "Export logs": one zip with the app's logcat, the session logs, the desktop window's
 * diagnostics (`files/diag/`), the guest's logs and crash dumps, and the app's own
 * tombstones/ANR traces Android keeps for it.
 */
object LogExport {
    private const val MAX_FILE = 64L shl 20

    fun export(ctx: Context, paths: Paths): File {
        val dir = File(ctx.cacheDir, "logs").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val zip = File(dir, "kestrel-logs-$stamp.zip")
        ZipOutputStream(zip.outputStream().buffered()).use { z ->
            fun add(name: String, bytes: ByteArray) { z.putNextEntry(ZipEntry(name)); z.write(bytes); z.closeEntry() }
            // never through a symlink (a guest could point one at shared storage): the file itself
            // must not be one, and its real path must stay where it was looked for (a symlinked
            // parent such as rootfs/var or rootfs/tmp leads elsewhere)
            fun link(f: File) = java.nio.file.Files.isSymbolicLink(f.toPath())
            val rootReal = paths.rootfs.canonicalPath + "/"
            val logsReal = paths.logs.canonicalPath + "/"
            fun inside(f: File) = f.canonicalPath.let { it.startsWith(rootReal) || it.startsWith(logsReal) }
            fun addFile(name: String, f: File) {
                if (!link(f) && inside(f) && f.isFile && f.length() <= MAX_FILE) add(name, f.readBytes())
            }
            // the app's own log buffer (Android shows an app only its own lines)
            val logcat = ProcessBuilder("/system/bin/logcat", "-d", "-v", "threadtime").redirectErrorStream(true).start()
            add("logcat.txt", logcat.inputStream.readBytes())
            logcat.waitFor()
            add("device.txt", deviceInfo().toByteArray())
            paths.logs.listFiles()?.forEach { addFile("session/${it.name}", it) }
            // the desktop window's size checks that found a disagreement (and dumps asked for)
            File(ctx.filesDir, "diag").listFiles()?.filter { it.isFile && !link(it) && it.length() <= MAX_FILE }?.forEach { add("diag/${it.name}", it.readBytes()) }
            // guest logs and crash dumps (apport/systemd-coredump style locations and core files)
            for (rel in listOf("var/log", "var/crash", "var/lib/systemd/coredump")) {
                File(paths.rootfs, rel).walkTopDown().onEnter { !link(it) }.maxDepth(3).filter { it.isFile }.forEach { addFile("guest/$rel/${it.relativeTo(File(paths.rootfs, rel)).path}", it) }
            }
            File(paths.rootfs, "tmp").listFiles()?.filter { it.isFile && it.name.startsWith("core") }?.forEach { addFile("guest/tmp/${it.name}", it) }
            File(paths.rootfs, "home").walkTopDown().onEnter { !link(it) }.maxDepth(3).filter { it.isFile && (it.name == "core" || it.name.startsWith("core.")) }
                .forEach { addFile("guest/home/${it.relativeTo(File(paths.rootfs, "home")).path}", it) }
            // the app's tombstones and ANRs as Android records them for it (API 30+)
            val am = ctx.getSystemService(android.app.ActivityManager::class.java)
            am.getHistoricalProcessExitReasons(null, 0, 10).forEachIndexed { i, r ->
                val text = "reason=${r.reason} status=${r.status} time=${Date(r.timestamp)} desc=${r.description}\n"
                val trace = try { r.traceInputStream?.readBytes() } catch (e: Exception) { null }
                add("exits/$i.txt", text.toByteArray() + (trace ?: ByteArray(0)))
            }
        }
        return zip
    }

    /** Copies the archive to Downloads/Kestrel (MediaStore: no permission needed); its content URI. */
    fun publish(ctx: Context, zip: File): Uri {
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.Downloads.DISPLAY_NAME, zip.name)
            put(android.provider.MediaStore.Downloads.MIME_TYPE, "application/zip")
            put(android.provider.MediaStore.Downloads.RELATIVE_PATH, "Download/Kestrel")
        }
        val uri = ctx.contentResolver.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw java.io.IOException("Downloads is not available")
        ctx.contentResolver.openOutputStream(uri)!!.use { out -> zip.inputStream().use { it.copyTo(out) } }
        zip.delete()
        return uri
    }

    fun shareIntent(uri: Uri): Intent =
        Intent(Intent.ACTION_SEND).setType("application/zip").putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

    private fun deviceInfo() = buildString {
        append("model=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
        append("android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT}\n")
        append("build=${android.os.Build.DISPLAY}\n")
    }
}
