package app.kestrel.linux.session

import java.io.File
import java.util.UUID

/**
 * The running session's state files in the run directory (mounted into guests at `/run/kestrel`).
 *
 * `session-driver` is the one recorded choice every consumer reads (the overlay, the compositor's start); `session-mode` is what the Flatpak launcher reads at every app start to follow the running
 * session: whether it started with the GPU, which backend runs it, and the system's host rootfs
 * path (bind sources the launcher cannot otherwise translate in root mode). `flatpak-gpu` is the
 * per-system GPU-for-Flatpak-apps switch's live value, rewritten the moment it is tapped.
 * Both are written by temp file + rename so a reader never sees half a file; a failed write
 * (rename refused, io error) returns false and is best-effort — the launcher degrades safely
 * on a missing file, so callers log and continue.
 */
object SessionMode {
    /**
     * `gpu=on|off` stays as before (on for Turnip and Venus); `driver=turnip|venus` joins it when the
     * GPU draws (absent = software, and what an older app wrote = Turnip's legacy reading).
     */
    fun writeStart(run: File, driver: Driver, root: Boolean, rootfsPath: String): Boolean =
        write(run, "session-mode", "gpu=${if (driver == Driver.SOFTWARE) "off" else "on"}\n" + driverLine(driver) +
            "backend=${if (root) "root" else "trap"}\nrootfs=$rootfsPath\n")

    private fun driverLine(d: Driver) = when (d) { Driver.TURNIP -> "driver=turnip\n"; Driver.VENUS -> "driver=venus\n"; Driver.SOFTWARE -> "" }

    /** The recorded session driver, written once before the compositor starts: `driver=turnip|venus|software`, `route=direct|fallback|none`. */
    fun writeDriver(run: File, driver: Driver, route: Route?): Boolean =
        write(run, "session-driver", "driver=${driver.name.lowercase()}\nroute=${route?.name?.lowercase() ?: "none"}\n")

    /** What the session-driver file records; an absent or unreadable file (or an unknown value) is software. */
    fun readDriver(run: File): Driver {
        val v = try { File(run, "session-driver").readLines().firstOrNull { it.startsWith("driver=") }?.removePrefix("driver=")?.trim() } catch (_: Exception) { null }
        return Driver.values().firstOrNull { it.name.equals(v, ignoreCase = true) } ?: Driver.SOFTWARE
    }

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
