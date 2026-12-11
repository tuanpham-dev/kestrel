package app.kestrel.linux.session

import java.io.File
import java.util.UUID

/**
 * The running session's state files in the run directory (mounted into guests at `/run/kestrel`).
 *
 * `session-mode` is what the Flatpak launcher reads at every app start to follow the running
 * session: whether it started with the GPU, which backend runs it, and the system's host rootfs
 * path (bind sources the launcher cannot otherwise translate in root mode). `flatpak-gpu` is the
 * per-system GPU-for-Flatpak-apps switch's live value, rewritten the moment it is tapped.
 * Both are written by temp file + rename so a reader never sees half a file; a failed write
 * (rename refused, io error) returns false and is best-effort — the launcher degrades safely
 * on a missing file, so callers log and continue.
 */
object SessionMode {
    fun writeStart(run: File, gpu: Boolean, root: Boolean, rootfsPath: String): Boolean =
        write(run, "session-mode", "gpu=${if (gpu) "on" else "off"}\nbackend=${if (root) "root" else "trap"}\nrootfs=$rootfsPath\n")

    fun writeFlatpakGpu(run: File, on: Boolean): Boolean =
        write(run, "flatpak-gpu", if (on) "on\n" else "off\n")

    private fun write(run: File, name: String, text: String): Boolean {
        val tmp = File(run, "$name.${UUID.randomUUID()}.tmp")
        return try {
            run.mkdirs()
            tmp.writeText(text)
            tmp.renameTo(File(run, name))
        } catch (_: Exception) {
            false
        } finally {
            tmp.delete()
        }
    }
}
