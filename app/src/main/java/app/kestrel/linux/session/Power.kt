package app.kestrel.linux.session

import android.content.Context
import android.os.PowerManager
import android.os.Process
import android.system.Os
import android.util.Log
import java.io.File
import kotlin.concurrent.thread

/**
 * Keeps the CPU awake only while Linux works. With the screen off Android suspends
 * the CPU, which would stop a build in Linux; a partial wake lock prevents that, but
 * held all the time it would drain the battery while Linux idles. So every [PERIOD_MS] the CPU
 * time of the session's processes (this app's uid, the app itself excluded) is sampled, and the
 * lock is held while they used more than [BUSY_PERCENT] of one core.
 */
class Power(ctx: Context) {
    private val lock = ctx.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kestrel:linux-busy")
        .apply { setReferenceCounted(false) }
    @Volatile private var running = false
    private var sampler: Thread? = null
    private val ticks = Os.sysconf(android.system.OsConstants._SC_CLK_TCK).coerceAtLeast(1)

    fun start() {
        if (running) return
        running = true
        sampler = thread(name = "kestrel-power") {
            var last = guestCpuTicks()
            var lastAt = System.nanoTime()
            while (running) {
                try { Thread.sleep(PERIOD_MS) } catch (e: InterruptedException) { break }
                val now = guestCpuTicks()
                val at = System.nanoTime()
                // processes that exited take their time with them: never below zero
                val usedMs = (now - last).coerceAtLeast(0) * 1000 / ticks
                val percent = usedMs * 100.0 / ((at - lastAt) / 1_000_000.0)
                last = now; lastAt = at
                busy(percent > BUSY_PERCENT)
            }
            busy(false)
        }
    }

    fun stop() {
        running = false
        sampler?.interrupt()
        busy(false)
    }

    private fun busy(on: Boolean) {
        if (on && !lock.isHeld) { lock.acquire(PERIOD_MS * 3); Log.i(TAG, "Linux busy: CPU kept awake") }
        else if (on) lock.acquire(PERIOD_MS * 3) // renewed; lapses by itself if sampling stops
        else if (lock.isHeld) { lock.release(); Log.i(TAG, "Linux idle: CPU may sleep") }
    }

    /** CPU time of every process of this uid except the app itself (and of their reaped children), in clock ticks. */
    private fun guestCpuTicks(): Long {
        val me = Process.myPid()
        val uid = Process.myUid()
        var sum = 0L
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == me) return@forEach
            try {
                if (Os.stat(d.path).st_uid != uid) return@forEach
                val stat = File(d, "stat").readText()
                // fields after the command name (which can contain spaces) in parentheses
                val f = stat.substring(stat.lastIndexOf(')') + 2).split(' ')
                // utime, stime, and cutime, cstime: the time of children it reaped, so a build of
                // many short compiler processes counts too
                sum += f[11].toLong() + f[12].toLong() + f[13].toLong() + f[14].toLong()
            } catch (e: Exception) {}
        }
        return sum
    }

    companion object {
        private const val TAG = "kestrel-power"
        private const val PERIOD_MS = 5000L
        /** Linux idling (the compositor, PipeWire, the panel) stays well under this. */
        private const val BUSY_PERCENT = 3.0
    }
}
