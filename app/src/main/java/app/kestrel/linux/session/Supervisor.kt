package app.kestrel.linux.session

import app.kestrel.linux.BuildConfig
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import app.kestrel.linux.Sources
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
class Supervisor(private val paths: Paths, private val tools: GuestTools? = null, private val mesa: GuestMesa? = null, private val catalog: CatalogStore? = null, private val prefs: android.content.SharedPreferences? = null, private val listener: (State) -> Unit) {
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
    /** The last launcher ended by itself with a non-zero code (a crash or kill): the Stop that follows is not a clean end. */
    @Volatile private var endedUnclean = false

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

    /** What draws this session, as [beginStart] recorded it. */
    @Volatile var driver = Driver.SOFTWARE
        private set

    /**
     * What [beginStart] hands to [start]: the attempt and token it generated, the ensured tools and Mesa
     * folders (null where not available), and the one-time driver choice (already recorded in the run folder).
     */
    class Begun internal constructor(
        val attempt: Int, val token: String, val toolsDir: File?, val mesaDir: File?, val choice: Choice,
        /** Session-log lines about the choice, written at the top of the log by [start]. */
        val notes: List<String>,
    ) { val driver get() = choice.driver }

    /**
     * One Venus render server, owned by the attempt that spawned it ([ending] is that server's own "deliberate end"
     * flag, so a late event of an old attempt never decides about a newer one).
     */
    private class ServerRef(val attempt: Int, val process: java.lang.Process, val pid: Int, val token: String) {
        @Volatile var ending = false
        /** Its socket has appeared: an exit before that is a probe failure, never a breaker trip. */
        @Volatile var ready = false
    }

    /** The latest Venus render server (spawned by [beginStart]). */
    @Volatile private var server: ServerRef? = null
    @Volatile private var breaker: GpuBreaker? = null

    /** Root mode: the session runs through kestrel-run's root backend. */
    var root = false

    /**
     * Images from before the GitHub apt source listed the build machine's (their apt update
     * failed to fetch http://127.0.0.1:8090): that source becomes the GitHub one, or goes when the
     * image has no key for it.
     */
    private fun moveAptSource(rootfs: File) {
        if (Sources.APT_SOURCE.isEmpty()) return // the Google Play variant has no source of its own
        try {
            val f = File(rootfs, "etc/apt/sources.list.d/kestrel.sources")
            if (!f.isFile || !f.readText().contains("127.0.0.1:8090")) return
            if (File(rootfs, "usr/share/keyrings/kestrel-archive.asc").isFile) f.writeText(Sources.APT_SOURCE)
            else f.delete()
            Log.i(TAG, "apt: moved the old local Kestrel source")
        } catch (e: Exception) {
            Log.w(TAG, "apt: old Kestrel source not moved: $e") // root mode's root-owned file: apt only warns
        }
    }

    /**
     * The Google Play variant has no package source of its own: a system that came from the other build
     * (a restored backup) loses its Kestrel source file, so apt has nothing from Kestrel's servers to fetch.
     */
    private fun dropKestrelSource(rootfs: File) {
        if (!BuildConfig.PLAY) return
        try {
            val f = File(rootfs, "etc/apt/sources.list.d/kestrel.sources")
            if (!f.exists()) return
            if (f.delete()) Log.i(TAG, "apt: removed the Kestrel package source (this build has none)")
            else Log.w(TAG, "apt: the Kestrel package source could not be removed")
        } catch (e: Exception) {
            Log.w(TAG, "apt: the Kestrel package source was not removed: $e")
        }
    }

    /** A system restored before the unpack folder was retargeted has hard-link records naming `<id>-new`: repaired once. */
    private fun repairLinkRecords(rootfs: File) {
        try {
            val n = app.kestrel.linux.install.LinkRecords.repair(rootfs)
            if (n > 0) Log.i(TAG, "hard links: $n records pointed at the unpack folder repaired")
        } catch (e: Exception) { Log.w(TAG, "hard links: records not repaired: $e") }
    }

    /** Walks [guest] (a guest path) below [root] without following links; null when a component is a link or not a folder. */
    private fun walkTarget(root: File, guest: String, make: Boolean): File? {
        var cur = root
        for (part in guest.split('/').filter { it.isNotEmpty() }) {
            cur = File(cur, part)
            val st = try { Os.lstat(cur.path) } catch (e: android.system.ErrnoException) {
                if (e.errno != OsConstants.ENOENT || !make) return null
                try { Os.mkdir(cur.path, 493 /* 0755 */) } catch (e2: android.system.ErrnoException) { if (e2.errno != OsConstants.EEXIST) return null }
                try { Os.lstat(cur.path) } catch (_: android.system.ErrnoException) { return null }
            }
            if (!OsConstants.S_ISDIR(st.st_mode)) return null
        }
        return cur
    }

    /** The mount point [guest] below [root], made when absent without following links (and writable again); false when a link or file is in the way. */
    private fun makeTarget(root: File, guest: String): Boolean {
        val d = walkTarget(root, guest, true) ?: return false
        try { Os.chmod(d.path, 493) } catch (_: android.system.ErrnoException) {}
        return true
    }

    /** An unbound mount point: an empty folder is removed, a folder with files is made unwritable; a link or file is left alone. */
    private fun closeTarget(root: File, guest: String) {
        val d = walkTarget(root, guest, false) ?: return
        if (d.delete()) { Log.i(TAG, "shared folder: the empty mount point of an earlier start was removed"); return }
        try { Os.chmod(d.path, 365 /* 0555 */) } catch (e: android.system.ErrnoException) { Log.w(TAG, "shared folder: mount point not made read-only: $e") }
    }

    /** Download/Kestrel Shared, made if absent; null (with the reason logged) when it cannot be had. */
    private fun playSharedFolder(): File? {
        return try {
            val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS), SHARED_NAME)
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) { Log.w(TAG, "shared folder: ${dir.path} could not be made: not bound"); null }
            else if (!dir.canWrite()) { Log.w(TAG, "shared folder: ${dir.path} is not writable: not bound"); null }
            else dir
        } catch (e: Exception) {
            Log.w(TAG, "shared folder: not bound: $e")
            null
        }
    }

    /**
     * The start's first, synchronous part (the service runs it before the compositor starts): the attempt number
     * and session token are made here, the guest tools and Mesa are ensured and returned (their folders, so the
     * Venus manifest check reads the tree that will be mounted), and the driver is chosen once: switch, detection,
     * and for Venus the render server spawned and probed. The result is recorded in the run folder
     * (`session-driver`) before this returns. Null when a Stop ended the start meanwhile (the server is gone too).
     */
    fun beginStart(wantGpu: Boolean): Begun? {
        val mine: Int
        synchronized(lock) {
            if (running) return null
            stopping = false
            starting = true
            mine = ++attempt
            token = java.security.SecureRandom().let { r -> (0 until 16).joinToString("") { "%x".format(r.nextInt(16)) } }
            seen.clear()
            runRoot = paths.rootfs; runState = paths.state
            Paths.running = paths.system
        }
        fun gone() = synchronized(lock) { attempt != mine || stopping }
        fun giveUp(): Begun? {
            killServer(mine)
            synchronized(lock) { if (attempt == mine) { starting = false; if (proc == null) Paths.running = null } }
            return null
        }
        paths.run.mkdirs(); runState.mkdirs(); paths.logs.mkdirs()
        val toolsDir = try { tools?.ensure() } catch (e: Exception) { Log.w(TAG, "guest tools not available: $e"); null }
        val mesaDir = try { mesa?.ensure() } catch (e: Exception) { Log.w(TAG, "guest mesa not available: $e"); null }
        if (gone()) return giveUp()
        val brk = GpuBreaker.forState(runState)
        breaker = brk
        val notes = ArrayList<String>()
        val c = chooseDriver(mine, wantGpu, mesaDir, brk, notes)
        if (gone()) return giveUp()
        driver = c.driver
        if (!SessionMode.writeDriver(paths.run, c.driver, c.route)) Log.w(TAG, "session-driver not written")
        val line = "gpu driver: ${c.driver.name.lowercase()}" + (c.route?.let { " (route ${it.name.lowercase()})" } ?: "") + " [${c.reason.name.lowercase()}]"
        Log.i(TAG, line)
        notes.add(0, line)
        return Begun(mine, token, toolsDir, mesaDir, c, notes)
    }

    /** The Mesa tree holds the Venus ICD manifest (the virtio driver's `share/vulkan/icd.d/virtio_icd.*.json`). */
    private fun venusManifest(mesaDir: File?): Boolean =
        mesaDir != null && (File(mesaDir, "share/vulkan/icd.d").listFiles()?.any { it.name.startsWith("virtio_icd") && it.name.endsWith(".json") } == true)

    /**
     * The one-time choice. Detection signals feed [GpuDriver.shouldProbe]; when a probe is worth it, a stale
     * render server is reaped, the server is spawned (it starts while the probe runs) and the two probe phases run.
     * The cache is written only from a successful enumeration. A non-Venus result leaves no server behind.
     */
    private fun chooseDriver(mine: Int, wantGpu: Boolean, mesaDir: File?, brk: GpuBreaker, notes: MutableList<String>): Choice {
        val hidden = prefs?.getBoolean(GpuDriver.PREF_HIDDEN, false) ?: false
        val cached = GpuDriver.decodeCache(prefs?.getString(GpuDriver.PREF_CACHE, null))
        val manifest = venusManifest(mesaDir)
        val sig = GpuSignals(
            adrenoNode = File("/dev/kgsl-3d0").exists(), familyNode = File("/dev/mali0").exists(), cached = cached,
            gpuSwitch = wantGpu, hiddenSwitch = hidden, playBuild = BuildConfig.PLAY, breakerSet = brk.isSet, venusManifest = manifest,
        )
        if (!GpuDriver.shouldProbe(sig) || !manifest) return GpuDriver.choose(sig)
        // a Venus start from here: reap what an earlier run left, mark the attempt, spawn the server, probe
        File(paths.run, GpuDriver.SELFTEST_MARKER).delete() // the guest self-test's verdict is this session's only
        reapStale()
        brk.markAttempted()
        val spawned = spawnServer(mine)
        var enumeration: Enumeration = Enumeration.Failed
        var routeTest: RouteTest? = null
        if (spawned) {
            val lines1 = runProbe("enum", ENUM_DEADLINE_MS) { it == "ANSWER" }
            enumeration = parseEnumeration(lines1)
            Log.i(TAG, "probe: enumeration ${enumeration}")
            if (enumeration is Enumeration.Answered) notes.add("gpu devices: " + GpuDriver.describeDevices(enumeration.devices))
            if (enumeration is Enumeration.Answered) {
                val fam = GpuDriver.cacheAfter(cached, enumeration)
                if (fam != cached) prefs?.edit()?.putString(GpuDriver.PREF_CACHE, GpuDriver.encodeCache(fam))?.apply()
                if (GpuDriver.matchesFamily(enumeration.devices) != null) {
                    val lines2 = runProbe("ahb", ROUTE_DEADLINE_MS) { it.startsWith("ROUTE ") }
                    routeTest = parseRoute(lines2)
                    Log.i(TAG, "probe: route test ${routeTest} ${lines2.lastOrNull() ?: "(no answer)"}")
                    // the direct route stays off until the compositor's frame path can use it: the test is advisory, logged, and the session takes the fallback
                    routeTest = GpuDriver.effectiveRouteTest(routeTest, DIRECT_ENABLED)
                }
            }
        } else notes.add("render server did not start")
        val c = GpuDriver.choose(sig.copy(enumeration = enumeration, routeTest = routeTest))
        if (c.driver != Driver.VENUS) {
            // no Venus session: no server, and the attempt marker goes (an attempt that never launched Venus is not a failed one)
            killServer(mine)
            brk.clearOnCleanEnd()
        }
        return c
    }

    private fun serverBinary() = File(paths.lib, "libkestrel_venus_server.so")
    private fun renderBinary() = File(paths.lib, "libkestrel_venus_render.so")
    private fun probeBinary() = File(paths.lib, "libkestrel_venus_probe.so")
    private val venusSocket get() = File(paths.run, VENUS_SOCKET)
    private val serverRecord get() = File(paths.run, "venus-server")

    /** Another process of the app's uid whose command line starts with one of the render-server binaries (verified against /proc/<pid>/cmdline). */
    private fun isRenderServerPid(pid: Int): Boolean = try {
        val arg0 = File("/proc/$pid/cmdline").readBytes().toString(Charsets.ISO_8859_1).substringBefore('\u0000')
        arg0.endsWith("/libkestrel_venus_server.so") || arg0.endsWith("/libkestrel_venus_render.so")
    } catch (_: Exception) { false }

    /**
     * Ends a render server (and its workers) that an earlier run left: the recorded pid, then any process of
     * this uid running the render-server binaries; every pid is verified against its command line first.
     * The stale socket file goes with them.
     */
    private fun reapStale() {
        val me = Process.myPid()
        val uid = Process.myUid()
        val victims = HashSet<Int>()
        try {
            serverRecord.takeIf { it.isFile }?.readLines()?.firstOrNull()?.trim()?.toIntOrNull()?.let { if (it != me && isRenderServerPid(it)) victims.add(it) }
        } catch (_: Exception) {}
        File("/proc").listFiles()?.forEach { d ->
            val pid = d.name.toIntOrNull() ?: return@forEach
            if (pid == me || !isRenderServerPid(pid)) return@forEach
            val owner = try { File(d, "status").readLines().firstOrNull { it.startsWith("Uid:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toInt() } catch (_: Exception) { null }
            if (owner == uid) victims.add(pid)
        }
        for (pid in victims) try { Os.kill(pid, OsConstants.SIGKILL) } catch (_: Exception) {}
        if (victims.isNotEmpty()) {
            Log.w(TAG, "venus: reaped ${victims.size} stale render server process(es)")
            val until = System.currentTimeMillis() + 1000
            while (victims.any { File("/proc/$it").exists() } && System.currentTimeMillis() < until) Thread.sleep(20)
        }
        venusSocket.delete()
        serverRecord.delete()
    }

    /**
     * Debug aid (debuggable builds only): a file `debug-venus-substitute` in the app's files makes the render server and the
     * probe workers load the Turnip-for-Android driver staged in `files/turnip/` (a shim `libvulkan.so` forwarding to
     * `libvulkan_freedreno.so`, plus `libc++_shared.so`) instead of the device's own Vulkan driver, for proving the GL rows where
     * that driver fails. Release builds never read it.
     */
    private fun substituteHost(env: MutableMap<String, String>) {
        if (!paths.debuggable || !File(paths.files, "debug-venus-substitute").isFile) return
        val dir = File(paths.files, "turnip")
        if (!File(dir, "libvulkan.so").isFile) { Log.w(TAG, "venus: debug-venus-substitute set but $dir is not staged"); return }
        env["LD_LIBRARY_PATH"] = dir.path
        env["TURNIP_ICD_PATH"] = File(dir, "libvulkan_freedreno.so").path
        Log.w(TAG, "venus: substitute host driver from $dir (debug)")
    }

    /** Starts the render server for this attempt; false when it could not start or ended at once. */
    private fun spawnServer(mine: Int): Boolean {
        if (!serverBinary().isFile || !renderBinary().isFile) { Log.w(TAG, "venus: render server binaries are missing"); return false }
        val log = File(paths.logs, "venus-server.log")
        if (log.exists()) log.renameTo(File(paths.logs, "venus-server.log.1"))
        // the caps (per-client 1536 MiB, session total 3 GiB) are compiled into the server (runtime/venus/patches/0001); nothing is passed
        val pb = ProcessBuilder(serverBinary().path, "--venus", "--no-virgl", "--socket-path", venusSocket.path)
            .redirectErrorStream(true).redirectOutput(log).directory(paths.files)
        pb.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("TMPDIR", paths.files.path)
            put("KESTREL_SESSION", token)
            put("RENDER_SERVER_EXEC_PATH", renderBinary().path)
            // the compositor's listener appears at its start, after this spawn: the server connects with retry
            put("KESTREL_FRAME_SOCKET", File(paths.run, FRAME_SOCKET).path)
            substituteHost(this)
        }
        val p = try { pb.start() } catch (e: Exception) { Log.w(TAG, "venus: render server did not start: $e"); return false }
        val pid = pidOf(p)
        val ref = ServerRef(mine, p, pid, token)
        synchronized(lock) { server = ref }
        try { serverRecord.writeText("$pid\n$token\n") } catch (_: Exception) {}
        Log.i(TAG, "venus: render server pid $pid")
        // the waiter: the server's death outside a stop path trips the breaker at once
        thread(name = "kestrel-venus-wait") {
            val code = p.waitFor()
            // judged by this server's own flag: a Stop or kill of this very process sets it, nothing shared
            val trips = GpuDriver.exitTripsBreaker(ref.ending, ref.ready, attempt == mine)
            Log.i(TAG, "venus: render server exited $code" + if (ref.ending || attempt != mine) "" else if (ref.ready) " unexpectedly" else " before its socket existed (a probe failure)")
            if (trips) breaker?.trip()
        }
        val until = System.currentTimeMillis() + SOCKET_WAIT_MS
        while (System.currentTimeMillis() < until) {
            if (venusSocket.exists()) { ref.ready = true; return true }
            if (!p.isAlive) { Log.w(TAG, "venus: render server ended at once (see venus-server.log)"); return false }
            Thread.sleep(20)
        }
        Log.w(TAG, "venus: no server socket after ${SOCKET_WAIT_MS} ms")
        return false
    }

    /**
     * Ends a render server on every stop path; its death after this is deliberate, not a breaker trip.
     * [forAttempt] limits it to that attempt's own server (null = whichever runs: a Stop's sweep).
     */
    private fun killServer(forAttempt: Int? = null) {
        val ref: ServerRef?
        synchronized(lock) {
            val cur = server
            ref = if (cur != null && GpuDriver.killApplies(cur.attempt, forAttempt)) cur else null
            if (ref != null) server = null
        }
        if (ref == null) {
            if (forAttempt == null) try { venusSocket.delete(); serverRecord.delete() } catch (_: Exception) {}
            return
        }
        ref.ending = true
        if (ref.pid > 0 && isRenderServerPid(ref.pid)) try { Os.kill(ref.pid, OsConstants.SIGKILL) } catch (_: Exception) {}
        ref.process.destroyForcibly()
        // workers carry the session token: the sweep's token match ends them (the server's own children outlive a killed parent)
        if (ref.token.isNotEmpty()) File("/proc").listFiles()?.forEach { d ->
            val wp = d.name.toIntOrNull() ?: return@forEach
            if (wp != Process.myPid() && isRenderServerPid(wp) && hasToken(wp, ref.token)) try { Os.kill(wp, OsConstants.SIGKILL) } catch (_: Exception) {}
        }
        try { venusSocket.delete(); serverRecord.delete() } catch (_: Exception) {}
    }

    /**
     * One probe phase in its own process: its output lines until [done] matches one (the answer; a death
     * after it does not matter), the process ends, or [deadlineMs] pass. The process is killed afterwards.
     */
    private fun runProbe(phase: String, deadlineMs: Long, done: (String) -> Boolean): List<String> {
        val lines = java.util.concurrent.CopyOnWriteArrayList<String>()
        val bin = probeBinary()
        if (!bin.isFile) { Log.w(TAG, "venus: probe binary missing"); return lines }
        val pb = ProcessBuilder(bin.path, phase).redirectErrorStream(true).directory(paths.files)
        pb.environment().apply { clear(); put("PATH", "/system/bin"); put("TMPDIR", paths.files.path); put("KESTREL_SESSION", token); substituteHost(this) }
        val p = try { pb.start() } catch (e: Exception) { Log.w(TAG, "venus: probe $phase did not start: $e"); return lines }
        val reader = thread(name = "kestrel-venus-probe-$phase") {
            try { p.inputStream.bufferedReader().forEachLine { lines.add(it.trim()) } } catch (_: Exception) {}
        }
        val until = System.currentTimeMillis() + deadlineMs
        while (System.currentTimeMillis() < until && lines.none(done) && reader.isAlive) Thread.sleep(10)
        if (lines.none(done)) { // died before answering (give the reader a moment to drain what it printed) or timed out
            reader.join(100)
        }
        val exited = !p.isAlive
        p.destroyForcibly()
        Log.i(TAG, "probe $phase: ${lines.size} line(s), ${if (exited) "worker had exited" else "worker stopped by the app"}")
        return lines.toList()
    }

    /**
     * Starts the guest through the launcher. [begun] is what [beginStart] made: this attempt's number and token
     * (not generated again here), the tools and Mesa folders, and the recorded driver, which is passed on unchanged.
     */
    fun start(dnsPort: Int, begun: Begun, guestEnv: List<String> = emptyList(), extraNotes: List<String> = emptyList()) {
        val mine = begun.attempt
        val driver = begun.driver
        // a Stop that came after beginStart: the attempt ends here (the server it spawned goes too)
        if (synchronized(lock) { attempt != mine || stopping }) {
            Log.w(TAG, "start was stopped before the launch: ending it")
            killServer(mine)
            synchronized(lock) { if (attempt == mine) { starting = false; if (proc == null) Paths.running = null } }
            return
        }
        listener(State.Starting)
        paths.run.mkdirs(); runState.mkdirs(); paths.logs.mkdirs()
        // the start window of the catalog switch opens here and ends at guest-ready, a stop or a failure
        // (its token tells this attempt's window from the next one's: a late event of an old attempt must not end a newer window)
        val win = CatalogCheck.startBegan(paths.run)
        synchronized(lock) { windowToken = win }
        val log = File(paths.logs, "session.log")
        if (log.exists()) log.renameTo(File(paths.logs, "session.log.1"))
        if (driver == Driver.SOFTWARE) Log.w(TAG, "software rendering (${begun.choice.reason.name.lowercase()})")
        // the Flatpak launcher's per-start state (files/run is the guests' /run/kestrel); the switch
        // value is read fresh here so a tap during the prepare joins above is not overwritten stale
        val fgNow = Systems(paths.files).get(paths.system)?.flatpakGpu ?: true
        if (!SessionMode.writeStart(paths.run, driver, root, runRoot.path)) Log.w(TAG, "session-mode not written")
        if (!SessionMode.writeFlatpakGpu(paths.run, fgNow)) Log.w(TAG, "flatpak-gpu not written")
        moveAptSource(runRoot)
        dropKestrelSource(runRoot)
        repairLinkRecords(runRoot)
        recovering = marker.exists()
        marker.writeText("${System.currentTimeMillis()}\n")
        // after an unclean stop (app killed during apt/dpkg), finish interrupted package work first
        // Kestrel's guest tools from the APK, verified (and unpacked again when damaged), mounted
        // read-only at /opt/kestrel/tools; a failure leaves the system on the tools of its own packages
        val toolsDir = begun.toolsDir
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
        val mesaDir = begun.mesaDir
        if (mesaDir != null) Log.i(TAG, "Kestrel's Mesa ${GuestMesa.versionOf(mesaDir) ?: "(unknown version)"} at $MESA_MOUNT (driver ${driver.name.lowercase()})")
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
        var bindShared = !BuildConfig.PLAY && android.os.Environment.isExternalStorageManager() && shared.isDirectory
        // (root mode: the root stage makes binding targets itself; the app cannot write there)
        // The mount point is made one folder at a time without following links: a link the guest left in its
        // own tree (`/media` -> somewhere) must not make the app create folders outside it. Such a start has no bind.
        if (bindShared && !root && !makeTarget(runRoot, "sdcard")) { Log.w(TAG, "sdcard: a link or file is in the way of the mount point: not bound"); bindShared = false }
        // The Google Play variant has no all-files access: Download/Kestrel Shared, which an app may make and
        // write without a permission, is bound at /media/kestrel-shared (~/Shared in Linux)
        var sharedFolder = if (BuildConfig.PLAY) playSharedFolder() else null
        if (sharedFolder != null && !root && !makeTarget(runRoot, SHARED_MOUNT.removePrefix("/"))) {
            Log.w(TAG, "shared folder: a link or file is in the way of $SHARED_MOUNT: not bound")
            sharedFolder = null
        }
        // Not bound: nothing may be left at the mount point for a save into ~/Shared to land in (the rootfs would keep it
        // silently). An empty folder from an earlier bound start goes; one with files in it is made read-only.
        if (BuildConfig.PLAY && sharedFolder == null && !root) closeTarget(runRoot, SHARED_MOUNT.removePrefix("/"))
        val handoverBound = BuildConfig.PLAY && !root && (paths.handover.isDirectory || paths.handover.mkdirs())
        // game controllers: input devices the app serves, which only Burrow can show to Linux
        val padBinds = if (root) emptyList() else app.kestrel.linux.pad.Pads.start(paths.files, holder)
        val cmd = listOf(
            paths.launcher.path, "--backend", if (root) "root" else "trap",
            "--rootfs", runRoot.path, "--state", runState.path,
            "--run", paths.run.path, "--dns", dnsPort.toString(),
        ) + (if (bindShared) listOf("--bind", "${shared.path}:/sdcard") else emptyList()) +
            (if (sharedFolder != null) listOf("--bind", "${sharedFolder.path}:$SHARED_MOUNT") else emptyList()) +
            (if (toolsDir != null) listOf("--bind-ro-guest", "${toolsDir.path}:$TOOLS_MOUNT") else emptyList()) +
            (if (bindCatalog) listOf("--bind-ro-guest", "${catalogDir.path}:$CATALOG_MOUNT") else emptyList()) +
            (if (mesaDir != null) listOf("--bind-ro", "${mesaDir.path}:$MESA_MOUNT") else emptyList()) +
            // the Windows bundle's hand-over (Play): the app's own folder, which the guest can read but never change
            (if (handoverBound) listOf("--bind-ro", "${paths.handover.path}:$PACKS_MOUNT") else emptyList()) +
            padBinds +
            // the launcher's GPU flag (the KGSL node and Turnip's environment) is Turnip's alone: Venus has no render node
            (if (driver == Driver.TURNIP) listOf("--gpu") else emptyList()) +
            // the video entry node (dma-heap as a render node) is for Venus sessions on the trap backend only
            (if (driver == Driver.VENUS && !root) listOf("--va") else emptyList()) + listOf(
            "--",
            "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "KESTREL_GPU=" + (when (driver) { Driver.TURNIP -> "on"; Driver.VENUS -> "venus"; Driver.SOFTWARE -> "off" }),
            "KESTREL_BACKEND=" + (if (root) "root" else "trap"),
            "KESTREL_SESSION=${begun.token}",
            // Android's language (kestrel-init passes LANG on); the time zone is
            // /etc/localtime, kept by HostRequests
            "LANG=" + app.kestrel.linux.integration.HostRequests.guestLang(paths),
        ) + guestEnv + first
        // Debug aid: a file `debug-start-delay` in the app's files holds seconds to stall here, to prove Stop works on a stuck start
        // (debuggable builds only)
        if (paths.debuggable) try { File(paths.files, "debug-start-delay").takeIf { it.isFile }?.readText()?.trim()?.toLongOrNull()?.let { Thread.sleep(it * 1000) } } catch (_: Exception) {}
        // the driver choice and anything the service noted go first in the session log (appended: the launcher's output follows)
        try { log.writeText((begun.notes + extraNotes).joinToString("") { "kestrel: $it\n" }) } catch (_: Exception) {}
        val pb = ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log)).directory(paths.files)
        pb.environment().apply {
            clear()
            put("PATH", "/system/bin")
            put("TMPDIR", paths.files.path)
            put("KESTREL_SESSION", begun.token)
        }
        // not under the lock: forking can block for long, and a Stop must still get through
        val p = try { pb.start() } catch (e: Exception) {
            killServer(mine)
            synchronized(lock) { if (attempt == mine) { starting = false; Paths.running = null } }
            catalog?.release(holder)
            app.kestrel.linux.pad.Pads.end(holder)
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
                killServer(mine)
                if (attempt == mine) starting = false
                catalog?.release(holder)
                app.kestrel.linux.pad.Pads.end(holder)
                CatalogCheck.startEnded(win)
                return
            }
            proc = p
            endedUnclean = false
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
        // the guest's Venus self-test says so through a marker in the run folder: the breaker trips at once, so the next start is software
        if (driver == Driver.VENUS) thread(name = "kestrel-venus-selftest") {
            val brk = breaker ?: return@thread
            while (attempt == mine && proc === p && p.isAlive) {
                val why = GpuDriver.selftestFailure(paths.run, brk)
                if (why != null) {
                    Log.w(TAG, "venus: guest self-test failed ($why): the GPU is paused for this system")
                    try { log.appendText("venus self-test failed: $why (this session runs on software; GPU paused for the next start)\n") } catch (_: Exception) {}
                    return@thread
                }
                Thread.sleep(SELFTEST_POLL_MS)
            }
        }
        thread(name = "kestrel-session-track") {
            while (proc === p && p.isAlive) { remember(); Thread.sleep(TRACK_MS) }
        }
        thread(name = "kestrel-session-wait") {
            val code = p.waitFor()
            Log.i(TAG, "launcher exited $code")
            // the guest shut down cleanly by itself (kestrel-init exits 0 after an ordered stop)
            if (!stopping && code == 0) { marker.delete(); breaker?.clearOnCleanEnd() }
            if (!stopping && code != 0) endedUnclean = true
            // the render server serves this session only: it goes with the launcher (its death here is deliberate)
            killServer(mine)
            if (proc === p) { proc = null; Paths.running = null; launcherPid = -1; launcherStart = -1L }
            // this attempt's own holder goes with its launcher, whoever cleared proc (a Stop does, and releases it too: release is idempotent)
            catalog?.release(holder)
            app.kestrel.linux.pad.Pads.end(holder)
            if (attempt == mine) CatalogCheck.startEnded(win)
            listener(if (stopping || code == 0) State.Stopped else State.Failed("Linux exited with code $code", log.path, code, logTail(log)))
        }
    }

    /** A start that a Stop ended before the launcher: gives back what it held and ends its window; `starting` clears only for this attempt. */
    private fun endAbandoned(mine: Int, holder: Any, win: Long) {
        killServer(mine)
        synchronized(lock) { if (attempt == mine) { starting = false; if (proc == null) Paths.running = null } }
        catalog?.release(holder)
        app.kestrel.linux.pad.Pads.end(holder)
        CatalogCheck.startEnded(win)
    }

    private fun logTail(f: File): String = tailOf(f)

    /** Blocks until every guest process is gone (at most about [STOP_TIMEOUT_S] + 1 s). */
    fun stop() {
        // the attempt this Stop ends: a start racing the sweep below sets its own holder and window, which this Stop must not release or end
        val stopHolder: Any?
        val stopWindow: Long
        synchronized(lock) { stopping = true; stopHolder = catalogHolder; stopWindow = windowToken }
        server?.ending = true // the server's end from here is this Stop's, not a death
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
        // a launcher that already died by itself left the session unclean: the repair marker and the GPU breaker stay
        var clean = !endedUnclean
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
        killServer()
        val left = sweep()
        if (left > 0) { Log.w(TAG, "killed $left leftover guest process(es)"); clean = false }
        proc = null
        Paths.running = null
        stopHolder?.let { catalog?.release(it) }
        CatalogCheck.startEnded(stopWindow)
        // only an ordered stop counts as clean; otherwise the next start repairs packages
        if (clean) { marker.delete(); breaker?.clearOnCleanEnd() }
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

    private fun hasToken(pid: Int, tok: String = token): Boolean = tok.isNotEmpty() && try {
        File("/proc/$pid/environ").readBytes().toString(Charsets.ISO_8859_1).split('\u0000').contains("KESTREL_SESSION=$tok")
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
        /** Where the guest finds the Windows bundle's hand-over folder (the Play variant). */
        const val PACKS_MOUNT = "/run/kestrel/packs"
        /** The Google Play variant's shared folder: its name in Downloads and where Linux sees it. */
        const val SHARED_NAME = "Kestrel Shared"
        const val SHARED_MOUNT = "/media/kestrel-shared"
        /** The Venus socket and the compositor's frame socket, both in the run folder (`/run/kestrel` in the guest). */
        const val VENUS_SOCKET = "venus-vtest"
        const val FRAME_SOCKET = "venus-frame"
        /** The probe's first step answers within this, or the probe has failed. */
        const val ENUM_DEADLINE_MS = 1000L
        const val ROUTE_DEADLINE_MS = 2500L
        const val SOCKET_WAIT_MS = 1500L
        /** The direct (AHB frame) route is off until the compositor's frame path is proven: the probe's DIRECT answer records the fallback. */
        const val DIRECT_ENABLED = false

        /** The first step's output: `GPU <vendor hex> <type> <name>` lines, then `ANSWER`; no ANSWER line is a failed phase. */
        fun parseEnumeration(lines: List<String>): Enumeration {
            if (lines.none { it == "ANSWER" }) return Enumeration.Failed
            val devs = lines.mapNotNull { l ->
                if (!l.startsWith("GPU ")) return@mapNotNull null
                val f = l.split(' ', limit = 4)
                if (f.size < 4) return@mapNotNull null
                val vendor = f[1].toIntOrNull(16) ?: return@mapNotNull null
                val type = when (f[2].toIntOrNull()) { 1 -> DeviceType.INTEGRATED; 2 -> DeviceType.DISCRETE; 3 -> DeviceType.VIRTUAL; 4 -> DeviceType.CPU; else -> DeviceType.OTHER }
                ProbeDevice(vendor, f[3], type)
            }
            return Enumeration.Answered(devs)
        }

        /** The second step's output: `ROUTE direct`, `ROUTE fallback <why>` or `ROUTE failed <why>`; no line (the worker died or hung) is a failure. */
        fun parseRoute(lines: List<String>): RouteTest {
            val l = lines.lastOrNull { it.startsWith("ROUTE ") } ?: return RouteTest.FAILED
            return when (l.removePrefix("ROUTE ").substringBefore(' ')) { "direct" -> RouteTest.DIRECT; "fallback" -> RouteTest.FALLBACK; else -> RouteTest.FAILED }
        }

        const val STOP_TIMEOUT_S = 10L
        /** How long a Stop waits for a start under way to end by itself before giving up on it. */
        const val START_ABORT_MS = 3000L
        const val ROOT_STOP_TIMEOUT_S = 30L
        private const val TRACK_MS = 2000L
        private const val SELFTEST_POLL_MS = 500L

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
