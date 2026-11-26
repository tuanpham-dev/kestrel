package app.kestrel.linux.session

import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Starts the guest's first process (`kestrel-init`) through the runtime launcher and stops it.
 *
 * Stop is graceful: SIGTERM to the launcher, which forwards it to kestrel-init; kestrel-init stops
 * its services in reverse order. The launcher kills the whole guest tree itself 5 s after the first
 * request; after [STOP_TIMEOUT_S] the supervisor kills the launcher, then the session's own
 * processes that are left, and nothing else (see [sweep]): other work of this app's uid, such as
 * a system being created, survives a stop.
 */
class Supervisor(private val paths: Paths, private val tools: GuestTools? = null, private val mesa: GuestMesa? = null, private val catalog: CatalogStore? = null, private val listener: (State) -> Unit) {
    sealed class State {
        object Stopped : State()
        object Starting : State()
        object Running : State()
        object Stopping : State()
        /** The session ended badly: [reason] in words and the [log] file to look at. */
        data class Failed(val reason: String, val log: String, val exitCode: Int = -1, val detail: String = "") : State()
    }

    @Volatile private var proc: java.lang.Process? = null
    @Volatile private var stopping = false

    /**
     * Marks every process of this session: it goes into the guest's environment (the launcher and
     * kestrel-init carry it, and what they start from it), so [sweep] can tell the session's
     * processes from other work of the same uid when the process tree no longer shows it.
     */
    @Volatile private var token = ""
    @Volatile private var launcherPid = -1
    /** The launcher's start time (clock ticks since boot), so a pid reused after it ended is not taken for it. */
    @Volatile private var launcherStart = -1L

    /** Processes seen in the launcher's tree (pid → start time, so a reused pid is not mistaken for them). */
    private val seen = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** Guards the start's and stop's changes of state; never held while a process is started or waited for. */
    private val lock = Any()
    /** Counts start attempts: a stop that gave up on a stuck start bumps it, and that start then ends itself. */
    @Volatile private var attempt = 0
    /** The token of the latest start's catalog window (see [CatalogCheck.startBegan]). */
    @Volatile private var windowToken = 0L
    /** A start is under way (preparing, or inside the process launch) and has not published its process yet. */
    @Volatile private var starting = false
    /** What the latest start attempt registered in the catalog store's in-use registry (see [CatalogStore.use]); [stop] gives it back. */
    @Volatile private var catalogHolder: Any? = null

    val running get() = proc?.isAlive == true || starting

    /** The system the session runs (its root and state, fixed at start: the active one may change). */
    @Volatile private var runRoot: File = paths.rootfs
    @Volatile private var runState: File = paths.state

    /** Present while a session runs; still there at the next start = the last stop was unclean. */
    private val marker get() = File(runState, "session-running")

    /** True when the session about to start (or just started) follows an unclean stop. */
    var recovering = false
        private set

    /** GPU rendering: the user's setting, and only when the KGSL device exists. */
    var gpuEnabled = true
        private set

    /** Root mode: the session runs through kestrel-run's root backend. */
    var root = false

    /**
     * Images from before the GitHub apt source listed the build machine's (their apt update
     * failed to fetch http://127.0.0.1:8090): that source becomes the GitHub one, or goes when the
     * image has no key for it.
     */
    private fun moveAptSource(rootfs: File) {
        try {
            val f = File(rootfs, "etc/apt/sources.list.d/kestrel.sources")
            if (!f.isFile || !f.readText().contains("127.0.0.1:8090")) return
            if (File(rootfs, "usr/share/keyrings/kestrel-archive.asc").isFile) f.writeText(APT_SOURCE)
            else f.delete()
            Log.i(TAG, "apt: moved the old local Kestrel source")
        } catch (e: Exception) {
            Log.w(TAG, "apt: old Kestrel source not moved: $e") // root mode's root-owned file: apt only warns
        }
    }

    /** [guestEnv]: `NAME=value` entries for kestrel-init's environment (the system's look, theme, name, shell switch). */
    /** Unpacks/verifies the guest tools now, before the compositor starts processes of its own. */
    fun prepareTools() {
        try { tools?.ensure() } catch (e: Exception) { Log.w(TAG, "guest tools not available: $e") }
        try { mesa?.ensure() } catch (e: Exception) { Log.w(TAG, "guest mesa not available: $e") }
    }

    fun start(dnsPort: Int, wantGpu: Boolean = true, guestEnv: List<String> = emptyList()) {
        val mine: Int
        synchronized(lock) {
            if (running) return
            stopping = false
            starting = true
            mine = ++attempt
            token = java.security.SecureRandom().let { r -> (0 until 16).joinToString("") { "%x".format(r.nextInt(16)) } }
            seen.clear()
            runRoot = paths.rootfs; runState = paths.state
            Paths.running = paths.system
        }
        listener(State.Starting)
        paths.run.mkdirs(); runState.mkdirs(); paths.logs.mkdirs()
        // the start window of the catalog switch opens here and ends at guest-ready, a stop or a failure
        // (its token tells this attempt's window from the next one's: a late event of an old attempt must not end a newer window)
        val win = CatalogCheck.startBegan(paths.run)
        synchronized(lock) { windowToken = win }
        val log = File(paths.logs, "session.log")
        if (log.exists()) log.renameTo(File(paths.logs, "session.log.1"))
        gpuEnabled = wantGpu && File("/dev/kgsl-3d0").exists()
        if (!gpuEnabled) Log.w(TAG, "GPU off (setting: $wantGpu): software rendering")
        moveAptSource(runRoot)
        recovering = marker.exists()
        marker.writeText("${System.currentTimeMillis()}\n")
        // after an unclean stop (app killed during apt/dpkg), finish interrupted package work first
        // Kestrel's guest tools from the APK, verified (and unpacked again when damaged), mounted
        // read-only at /opt/kestrel/tools; a failure leaves the system on the tools of its own packages
        val toolsDir = try { tools?.ensure() } catch (e: Exception) { Log.w(TAG, "guest tools not available: $e"); null }
        mountedTools = toolsDir
        if (toolsDir == null) CatalogCheck.startWithoutCatalog(win) // no tools of ours: no catalog bind, no guest-ready signal
        // The catalog (Install apps): Linux's share/apps is a link to /opt/kestrel/catalog/current, so the catalog folder is bound
        // beside the tools. The guest signals "read the catalog" itself with catalog-setup-done; the last session's file goes first.
        File(paths.run, "catalog-setup-done").delete()
        val catalogDir = File(paths.files, "catalog")
        CatalogStore.mkdirs(catalogDir)
        // what this attempt holds is kept while it runs (prune): keyed by the attempt, so an abandoned start can never hold or release another's
        val holder = "session-$mine"
        synchronized(lock) { catalogHolder = holder }
        var bindCatalog = toolsDir != null
        if (toolsDir != null && catalog != null) {
            // one step under the store's lock; a start that was stopped meanwhile (attempt moved on) changes and registers nothing
            when (catalog.prepareAndUse(holder, toolsDir) { attempt == mine && !stopping }) {
                CatalogStore.Prepared.Abandoned -> {
                    Log.w(TAG, "start was stopped before the catalog step: ending it")
                    // starting ends here, so the Stop waiting for it does not burn its whole abort window
                    endAbandoned(mine, holder, win); return
                }
                CatalogStore.Prepared.Unsafe -> { Log.w(TAG, "catalog: no safe current: the catalog folder is not bound"); bindCatalog = false }
                CatalogStore.Prepared.Ready -> {}
            }
            try { CatalogCheck.applyForStart() } catch (e: Exception) { Log.w(TAG, "catalog: apply before the start failed: $e") }
            // a check at each start, in the background: it never delays the start
            try { CatalogCheck.maybeCheck() } catch (e: Exception) { Log.w(TAG, "catalog: check at the start failed: $e") }
            // a Stop that came during the step above: this attempt ends here and gives back what it held
            val gone = synchronized(lock) { attempt != mine || stopping }
            if (gone) { endAbandoned(mine, holder, win); return }
        }
        // Kestrel's Mesa likewise, at /opt/kestrel/mesa (the environment names its ICD and EGL files there); without it
        // a system runs the kestrel-mesa package it has, if any
        val mesaDir = try { mesa?.ensure() } catch (e: Exception) { Log.w(TAG, "guest mesa not available: $e"); null }
        if (mesaDir != null) Log.i(TAG, "Kestrel's Mesa ${GuestMesa.versionOf(mesaDir) ?: "(unknown version)"} at $MESA_MOUNT (GPU ${if (gpuEnabled) "on" else "off"})")
        val init = if (toolsDir != null) "$TOOLS_MOUNT/sbin/kestrel-init" else "/usr/sbin/kestrel-init"
        val first = if (recovering) listOf(
            "/bin/sh", "-c",
            // (dpkg skips the app's read-only Mesa first: kestrel-app __mesa-dpkg, so a kestrel-mesa upgrade can be repaired too)
            "if command -v dpkg >/dev/null; then echo 'kestrel: unclean stop: repairing packages'; " +
                "[ -x $TOOLS_MOUNT/bin/kestrel-app ] && $TOOLS_MOUNT/bin/kestrel-app __mesa-dpkg; " +
                "DEBIAN_FRONTEND=noninteractive dpkg --configure -a; " +
                "DEBIAN_FRONTEND=noninteractive apt-get -f install -y -q -o Dpkg::Options::=--force-confold; " +
                "echo 'kestrel: repair finished ('\$?')'; fi; exec $init",
        ) else listOf(init)
        if (recovering) Log.w(TAG, "previous session did not stop cleanly: repairing packages first")
        // Android's shared storage at /sdcard, when the user gave Kestrel all-files access
        val shared = android.os.Environment.getExternalStorageDirectory()
        val bindShared = android.os.Environment.isExternalStorageManager() && shared.isDirectory
        // (root mode: the root stage makes binding targets itself; the app cannot write there)
        if (bindShared && !root) File(runRoot, "sdcard").mkdirs()
        val cmd = listOf(
            paths.launcher.path, "--backend", if (root) "root" else "trap",
            "--rootfs", runRoot.path, "--state", runState.path,
            "--run", paths.run.path, "--dns", dnsPort.toString(),
        ) + (if (bindShared) listOf("--bind", "${shared.path}:/sdcard") else emptyList()) +
            (if (toolsDir != null) listOf("--bind-ro-guest", "${toolsDir.path}:$TOOLS_MOUNT") else emptyList()) +
            (if (bindCatalog) listOf("--bind-ro-guest", "${catalogDir.path}:$CATALOG_MOUNT") else emptyList()) +
            (if (mesaDir != null) listOf("--bind-ro", "${mesaDir.path}:$MESA_MOUNT") else emptyList()) +
            (if (gpuEnabled) listOf("--gpu") else emptyList()) + listOf(
            "--",
            "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "KESTREL_GPU=" + (if (gpuEnabled) "on" else "off"),
            "KESTREL_BACKEND=" + (if (root) "root" else "trap"),
            "KESTREL_SESSION=$token",
            // Android's language (kestrel-init passes LANG on); the time zone is
            // /etc/localtime, kept by HostRequests
            "LANG=" + app.kestrel.linux.integration.HostRequests.guestLang(paths),
        ) + guestEnv + first
        // Debug aid: a file `debug-start-delay` in the app's files holds seconds to stall here, to prove Stop works on a stuck start
        // (debuggable builds only)
        if (paths.debuggable) try { File(paths.files, "debug-start-delay").takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()?.let { Thread.sleep(it * 1000) } } catch (_: Exception) {}
        val pb = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(log).directory(paths.files)
        pb.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("TMPDIR", paths.files.path)
            put("KESTREL_SESSION", token)
        }
        // not under the lock: forking can block for long, and a Stop must still get through
        val p = try { pb.start() } catch (e: Exception) {
            synchronized(lock) { if (attempt == mine) { starting = false; Paths.running = null } }
            catalog?.release(holder)
            if (attempt == mine) CatalogCheck.startEnded(win)
            if (attempt == mine && !stopping) listener(State.Failed("could not start Linux: ${e.message}", log.path))
            return
        }
        synchronized(lock) {
            if (attempt != mine || stopping) {
                // a Stop came while this was starting: the launcher is ended at once
                Log.w(TAG, "start was stopped before it finished: ending the launcher")
                try { Os.kill(pidOf(p), OsConstants.SIGKILL) } catch (_: Exception) {}
                p.destroyForcibly()
                if (attempt == mine) starting = false
                catalog?.release(holder)
                CatalogCheck.startEnded(win)
                return
            }
            proc = p
            starting = false
        }
        p.outputStream.close()
        launcherPid = pidOf(p)
        launcherStart = scan()[launcherPid]?.second ?: -1L
        Log.i(TAG, "started kestrel-init (launcher pid $launcherPid)")
        if (attempt == mine) CatalogCheck.startRunning(win, toolsDir != null && File(toolsDir, "share/apps-builtin").isDirectory)
        listener(State.Running)
        // what runs under the launcher is remembered while it lives: once the launcher is gone,
        // its orphans no longer show whose they were
        thread(name = "kestrel-session-track") {
            while (proc === p && p.isAlive) { remember(); Thread.sleep(TRACK_MS) }
        }
        thread(name = "kestrel-session-wait") {
            val code = p.waitFor()
            Log.i(TAG, "launcher exited $code")
            // the guest shut down cleanly by itself (kestrel-init exits 0 after an ordered stop)
            if (!stopping && code == 0) marker.delete()
            if (proc === p) { proc = null; Paths.running = null; launcherPid = -1; launcherStart = -1L }
            // this attempt's own holder goes with its launcher, whoever cleared proc (a Stop does, and releases it too: release is idempotent)
            catalog?.release(holder)
            if (attempt == mine) CatalogCheck.startEnded(win)
            listener(if (stopping || code == 0) State.Stopped else State.Failed("Linux exited with code $code", log.path, code, logTail(log)))
        }
    }

    /** A start that a Stop ended before the launcher: gives back what it held and ends its window; `starting` clears only for this attempt. */
    private fun endAbandoned(mine: Int, holder: Any, win: Long) {
        synchronized(lock) { if (attempt == mine) { starting = false; if (proc == null) Paths.running = null } }
        catalog?.release(holder)
        CatalogCheck.startEnded(win)
    }

    private fun logTail(f: File): String = tailOf(f)

    /** Blocks until every guest process is gone (at most about [STOP_TIMEOUT_S] + 1 s). */
    fun stop() {
        // the attempt this Stop ends: a start racing the sweep below sets its own holder and window, which this Stop must not release or end
        val stopHolder: Any?
        val stopWindow: Long
        synchronized(lock) { stopping = true; stopHolder = catalogHolder; stopWindow = windowToken }
        // a start still preparing or launching: it ends itself when it sees the stop; one stuck for
        // more than a few seconds is given up on (it ends the launcher if it ever gets one)
        var abandoned = false
        val hadStart = starting && proc == null
        if (hadStart) {
            val until = System.currentTimeMillis() + START_ABORT_MS
            while (starting && System.currentTimeMillis() < until) Thread.sleep(50)
            synchronized(lock) { if (starting) { attempt++; starting = false; abandoned = true } }
        }
        val p = proc
        var clean = true
        if (p != null && p.isAlive) {
            listener(State.Stopping)
            val pid = pidOf(p)
            remember()
            if (pid > 0) Os.kill(pid, OsConstants.SIGTERM) else p.destroy()
            // root mode: the packages' services stop in turn (up to 25 s in the root stage)
            if (!p.waitFor(if (root) ROOT_STOP_TIMEOUT_S else STOP_TIMEOUT_S, TimeUnit.SECONDS)) {
                Log.w(TAG, "launcher did not stop in ${STOP_TIMEOUT_S}s: killing it")
                // root mode: the guest's processes are root's and other uids', beyond the sweep
                if (root) RootMode.killGuest(paths, runRoot)
                remember()
                p.destroyForcibly()
                p.waitFor(1, TimeUnit.SECONDS)
                clean = false
            } else if (p.exitValue() != 0) {
                clean = false
            }
        }
        if (p == null) {
            // no launcher ever ran: nothing to repair at the next start (the marker goes with a clean stop below)
            if (hadStart) listener(State.Stopped)
        }
        val left = sweep()
        if (left > 0) { Log.w(TAG, "killed $left leftover guest process(es)"); clean = false }
        proc = null
        Paths.running = null
        stopHolder?.let { catalog?.release(it) }
        CatalogCheck.startEnded(stopWindow)
        // only an ordered stop counts as clean; otherwise the next start repairs packages
        if (clean) marker.delete()
    }

    /** pid → (parent pid, start time) of every process /proc shows. */
    private fun scan(): Map<Int, Pair<Int, Long>> {
        val out = HashMap<Int, Pair<Int, Long>>()
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            try {
                val t = File(d, "stat").readText()
                // "pid (comm) state ppid ... starttime": comm may hold spaces and parentheses, so count from the last ')'
                val f = t.substring(t.lastIndexOf(')') + 2).split(' ')
                out[pid] = f[1].toInt() to f[19].toLong()
            } catch (_: Exception) {}
        }
        return out
    }

    /** The launcher and everything below it in [all]. */
    private fun tree(all: Map<Int, Pair<Int, Long>>): Set<Int> {
        val root = launcherPid
        if (root <= 0 || launcherStart < 0 || all[root]?.second != launcherStart) return emptySet()
        val kids = HashMap<Int, MutableList<Int>>()
        for ((pid, v) in all) kids.getOrPut(v.first) { ArrayList() }.add(pid)
        val out = HashSet<Int>()
        val todo = ArrayDeque<Int>().apply { add(root) }
        while (todo.isNotEmpty()) { val n = todo.removeFirst(); if (out.add(n)) kids[n]?.let { todo.addAll(it) } }
        return out
    }

    private fun remember() {
        val all = scan()
        for (pid in tree(all)) all[pid]?.let { seen[pid] = it.second }
    }

    /**
     * SIGKILLs the processes left from this session; returns how many there were. They are:
     * - what ran under the launcher (seen while it lived, or still under it);
     * - processes whose root directory is inside the running system's rootfs (root-mode stages;
     *   in the trap backend every root is `/`, so it never matches there);
     * - processes whose environment carries this session's token (kestrel-init and what it passes
     *   its environment to), which finds guest processes whose parent chain is gone.
     * Any other process of the app's uid stays: the installer's unpack, account setup, the
     * root conversion's `su`, the guest-tools unpack and tree removal must survive a stop.
     */
    private fun sweep(): Int {
        val me = Process.myPid()
        val uid = Process.myUid()
        val all = scan()
        val under = tree(all)
        val rootPath = try { runRoot.canonicalPath } catch (_: Exception) { runRoot.path }
        var n = 0
        for ((pid, v) in all) {
            if (pid == me) continue
            val owner = try {
                File("/proc/$pid/status").readLines().firstOrNull { it.startsWith("Uid:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toInt()
            } catch (e: Exception) { null }
            if (owner != uid) continue
            val ours = pid in under || seen[pid] == v.second || inRootfs(pid, rootPath) || hasToken(pid)
            if (!ours) continue
            try { Os.kill(pid, OsConstants.SIGKILL); n++ } catch (e: Exception) {}
        }
        seen.clear()
        return n
    }

    private fun inRootfs(pid: Int, rootPath: String): Boolean = try {
        val r = Os.readlink("/proc/$pid/root")
        r != "/" && (r == rootPath || r.startsWith("$rootPath/"))
    } catch (_: Exception) { false }

    private fun hasToken(pid: Int): Boolean = token.isNotEmpty() && try {
        File("/proc/$pid/environ").readBytes().toString(Charsets.ISO_8859_1).split('\u0000').contains("KESTREL_SESSION=$token")
    } catch (_: Exception) { false }

    companion object {
        const val TAG = "kestrel-session"
        /** The bundle folder the latest session mounted at [TOOLS_MOUNT] (the one in use, never pruned); null without one. */
        @Volatile var mountedTools: File? = null
            private set
        /** Where the guest tools bundle is mounted in every system (read-only). */
        const val TOOLS_MOUNT = "/opt/kestrel/tools"
        /** Where the catalog folder (`files/catalog`) is mounted in every system (read-only); `current` inside it is the chosen catalog. */
        const val CATALOG_MOUNT = "/opt/kestrel/catalog"
        /** Where Kestrel's Mesa is mounted in every system (read-only). */
        const val MESA_MOUNT = "/opt/kestrel/mesa"
        const val STOP_TIMEOUT_S = 10L
        /** How long a Stop waits for a start under way to end by itself before giving up on it. */
        const val START_ABORT_MS = 3000L
        const val ROOT_STOP_TIMEOUT_S = 30L
        private const val TRACK_MS = 2000L
        /** guest/session/apt/kestrel.sources, as kestrel-session installs it */
        const val APT_SOURCE = "Types: deb\nURIs: https://github.com/tuanpham-dev/kestrel-images/releases/download/apt/\nSuites: ./\nSigned-By: /usr/share/keyrings/kestrel-archive.asc\n"

        /**
         * A command for the launcher in a system that is not running (account Set up, desktop checks):
         * the trap backend, offline, the guest tools bundle [tools] and the [catalog] folder (`files/catalog`, left out when null: no safe `current`) bound read-only at
         * [TOOLS_MOUNT] and [CATALOG_MOUNT] as a session has them (links below them are guest paths), and `env -i` with the
         * same PATH. [guest] is the program and its arguments.
         */
        fun offlineCommand(paths: Paths, rootfs: File, state: File, tools: File, catalog: File?, guest: List<String>): List<String> =
            listOf(
                paths.launcher.path, "--backend", "trap", "--rootfs", rootfs.path, "--state", state.path,
                "--bind-ro-guest", "${tools.path}:$TOOLS_MOUNT",
            ) + (if (catalog != null) listOf("--bind-ro-guest", "${catalog.path}:$CATALOG_MOUNT") else emptyList()) + listOf(
                "--",
                "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            ) + guest

        /** The host environment of a launcher process, as a session's. */
        fun launcherEnvironment(pb: ProcessBuilder, paths: Paths) = pb.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("TMPDIR", paths.files.path)
        }

        fun pidOf(p: java.lang.Process): Int {
            try { return (p.javaClass.getMethod("pid").invoke(p) as Number).toInt() } catch (e: Exception) {}
            var c: Class<*>? = p.javaClass
            while (c != null) {
                try { return c.getDeclaredField("pid").apply { isAccessible = true }.getInt(p) } catch (e: Exception) {}
                c = c.superclass
            }
            return -1
        }
    }
}

/** The last lines the guest printed (the cause of a start that failed at once), for the desktop window. Reads only the file's last [maxBytes]: a huge log never fills the heap. */
internal fun tailOf(f: File, maxBytes: Int = 64 * 1024): String = try {
    java.io.RandomAccessFile(f, "r").use { r ->
        val n = minOf(r.length(), maxBytes.toLong()).toInt()
        r.seek(r.length() - n)
        val b = ByteArray(n); r.readFully(b)
        var text = String(b, Charsets.UTF_8)
        // a cut start leaves half a line (or half a character): the first line goes when the read did not begin at the top
        if (r.length() > n) text = text.substringAfter('\n', "")
        text.lines().map { it.trim() }.filter { it.isNotEmpty() }.takeLast(4).joinToString("\n").take(600)
    }
} catch (_: Exception) { "" }
