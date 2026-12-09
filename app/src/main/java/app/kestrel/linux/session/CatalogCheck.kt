package app.kestrel.linux.session

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import app.kestrel.linux.Sources
import app.kestrel.linux.session.CatalogStore.Companion.Description
import app.kestrel.linux.session.CatalogStore.Companion.Refused
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * When the catalog is checked and applied. A check fetches the signed description
 * (`catalog-1.txt`), and only when it names a serial worth having the bundle; [CatalogStore.keep] verifies and stores it as
 * pending. Everything that decides is a pure function or takes its fetcher and state as parameters, so the JVM tests run it.
 */
object CatalogCheck {
    private const val TAG = "kestrel-catalog"

    const val DESCRIPTION = "catalog-1.txt"
    const val CONNECT_MS = 10_000
    const val READ_MS = 20_000
    /** A download may take this long in all (the per-read timeout alone lets a trickle run for ever). */
    const val TOTAL_MS = 120_000L
    /** A pending catalog blocked only by the page's hold or a running installer is tried again this often. */
    const val RETRY_MS = 30_000L
    /** The start window ends this long after Running at the latest. */
    const val WINDOW_CAP_MS = 120_000L
    const val OK_EVERY_MS = 24 * 60 * 60 * 1000L
    const val FAIL_EVERY_MS = 60 * 60 * 1000L

    /** The address the catalog is fetched from: [Sources.CATALOG], or [override] in a debuggable build only (a release build ignores it). */
    fun address(debuggable: Boolean, override: String?): String {
        val o = override?.trim().orEmpty()
        if (!debuggable || o.isEmpty()) return Sources.CATALOG
        return if (o.endsWith("/")) o else "$o/"
    }

    /** Whether checks happen at all: not in the Google Play variant, which has no catalog server (its catalog is the built-in one). */
    fun enabled(source: String = Sources.CATALOG): Boolean = source.isNotEmpty()

    /** A check is due 24 h after the last success and 1 h after the last failure (a time of 0 is "never"). */
    fun due(now: Long, lastOk: Long, lastFail: Long): Boolean =
        (lastOk == 0L || now - lastOk >= OK_EVERY_MS || now < lastOk) && (lastFail == 0L || now - lastFail >= FAIL_EVERY_MS || now < lastFail)

    /** The facts a check leaves behind (the `catalog` preferences). */
    interface CheckState {
        var lastOk: Long
        var lastFail: Long
        var lastResult: String
        var url: String
    }

    class MemoryCheckState : CheckState {
        override var lastOk = 0L
        override var lastFail = 0L
        override var lastResult = ""
        override var url = ""
    }

    class PrefsCheckState(private val p: SharedPreferences) : CheckState {
        override var lastOk: Long get() = p.getLong("lastOk", 0); set(v) { p.edit().putLong("lastOk", v).apply() }
        override var lastFail: Long get() = p.getLong("lastFail", 0); set(v) { p.edit().putLong("lastFail", v).apply() }
        override var lastResult: String get() = p.getString("lastResult", "") ?: ""; set(v) { p.edit().putString("lastResult", v).apply() }
        override var url: String get() = p.getString("url", "") ?: ""; set(v) { p.edit().putString("url", v).apply() }
    }

    /** Gets [url], at most [max] bytes (more is an error: reading stops one byte past it). Throws [IOException]. */
    fun interface Fetcher { fun fetch(url: String, max: Int): ByteArray }

    /** The real fetcher: 10 s to connect, 20 s without data, [TOTAL_MS] in all, status 200 only. */
    val http = Fetcher { url, max ->
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = CONNECT_MS; c.readTimeout = READ_MS
            c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "kestrel-catalog")
            c.setRequestProperty("Cache-Control", "no-cache")
            val code = c.responseCode
            if (code != 200) throw IOException("HTTP $code")
            if (c.contentLengthLong > max) throw IOException("${c.contentLengthLong} bytes, over the limit of $max")
            readLimited(c.inputStream, max)
        } finally { c.disconnect() }
    }

    /** Reads [input] to its end; more than [max] bytes, or more than [limitMs] in all, is an [IOException] (reading stops one byte past the limit). */
    fun readLimited(input: java.io.InputStream, max: Int, limitMs: Long = TOTAL_MS, now: () -> Long = System::currentTimeMillis): ByteArray = input.use { i ->
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        val end = now() + limitMs
        while (true) {
            if (now() > end) throw IOException("took longer than ${limitMs / 1000} s")
            val n = i.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            if (out.size() > max) throw IOException("more than $max bytes")
        }
        out.toByteArray()
    }

    /** One check's result: [ok] (the schedule counts it a success) and the line for the log. */
    class Result(val ok: Boolean, val text: String)

    /**
     * One check against [base] (ends with `/`): the description, then, only when its serial is worth having, the bundle. A serial
     * not above the floor, or the pending one, is a success with nothing downloaded. [toolsDir] is the APK's tools bundle (the
     * built-in serial counts as a floor). Never throws.
     */
    fun runCheck(store: CatalogStore, toolsDir: File, base: String, fetch: Fetcher): Result {
        val descBytes = try { fetch.fetch(base + DESCRIPTION, CatalogStore.MAX_DESCRIPTION) } catch (e: Exception) {
            return Result(false, "check failed: cannot fetch $DESCRIPTION ($e)")
        }
        val desc: Description = try { store.parse(descBytes) } catch (e: Refused) {
            return Result(false, "check refused the description: ${e.message}")
        } catch (e: Exception) { return Result(false, "check refused the description: $e") }
        if (!store.acceptable(desc, toolsDir)) {
            return Result(true, "check ok: serial ${desc.serial} is not newer (floor ${store.effectiveFloor(toolsDir)}, pending ${store.pending}): nothing downloaded")
        }
        if (desc.size > CatalogStore.MAX_BUNDLE) return Result(false, "check refused serial ${desc.serial}: the bundle is ${desc.size} bytes, over 5 MB")
        val zip = try { fetch.fetch(base + desc.bundle, CatalogStore.MAX_BUNDLE) } catch (e: Exception) {
            return Result(false, "check failed: cannot fetch ${desc.bundle} ($e)")
        }
        return try {
            store.keep(descBytes, zip, desc, toolsDir)
            Result(true, "check ok: serial ${desc.serial} downloaded and kept as pending")
        } catch (e: Refused) {
            Result(false, "check refused serial ${desc.serial}: ${e.message}")
        } catch (e: Exception) {
            Result(false, "check failed keeping serial ${desc.serial}: $e")
        }
    }

    private val running = AtomicBoolean(false)

    /**
     * Checks in the background when [due] (or [force]d), one at a time; never waits, never throws. Does nothing when checks are not [enabled]. A success or failure is
     * recorded in [state] and logged with its reason; an accepted catalog is applied by [tryApply] when the app is idle.
     */
    fun maybeCheck(ctx: Context, force: Boolean = false) {
        val app = ctx.applicationContext
        init(app)
        if (!enabled()) return
        val paths = Paths(app)
        val state = state(app)
        if (!force && !due(System.currentTimeMillis(), state.lastOk, state.lastFail)) return
        if (!running.compareAndSet(false, true)) return
        thread(name = "kestrel-catalog-check", isDaemon = true) {
            try {
                val store = CatalogStore.of(app, paths)
                val tools = try {
                    val mounted = SessionService.toolsDir
                    GuestTools(app, paths).ensure(inUse = setOfNotNull(mounted?.name))
                } catch (e: Exception) {
                    CatalogStore.log("check failed: guest tools not available ($e)")
                    state.lastFail = System.currentTimeMillis(); state.lastResult = "check failed: guest tools not available ($e)"
                    return@thread
                }
                val r = runCheck(store, tools, address(paths.debuggable, state.url), http)
                val now = System.currentTimeMillis()
                if (r.ok) { state.lastOk = now; state.lastFail = 0 } else state.lastFail = now
                state.lastResult = r.text
                CatalogStore.log(r.text)
                if (r.ok) tryApply(app)
            } catch (e: Throwable) {
                Log.w(TAG, "check crashed: $e")
            } finally { running.set(false) }
        }
    }

    /** [maybeCheck] with the remembered context (a session start calls it after [applyForStart]; it never waits). */
    fun maybeCheck() { appCtx?.let { maybeCheck(it) } }

    @Volatile private var checkState: CheckState? = null
    fun state(ctx: Context): CheckState = checkState ?: synchronized(this) {
        checkState ?: PrefsCheckState(ctx.applicationContext.getSharedPreferences("catalog", Context.MODE_PRIVATE)).also { checkState = it }
    }

    // ---- idle and apply

    /** What decides whether the app is idle, as plain facts (so the unit tests set each alone). */
    data class Snapshot(
        /** A `DesktopInstall` operation (app or desktop, install, removal, patch) is running. */
        val installRunning: Boolean = false,
        /** Size or removal-plan requests in flight. */
        val sizeRequests: Int = 0,
        /** The installer's status file holds a fresh running line (an operation started from a terminal counts). */
        val statusRunning: Boolean = false,
        /** A system is being created or finishing its install. */
        val creating: Boolean = false,
        /** A Linux is between the start of its launch and its guest-ready signal. */
        val starting: Boolean = false,
        /** The page is in Select mode or shows a confirmation. */
        val hold: Boolean = false,
    )

    /** True only when nothing in [s] blocks a switch. */
    fun idle(s: Snapshot): Boolean =
        !s.installRunning && s.sizeRequests == 0 && !s.statusRunning && !s.creating && !s.starting && !s.hold

    /** The page's hold flag: Select mode on or a confirmation dialog open. `InstallAppsPage` sets it on the UI thread at each transition and clears it when it is paused or left. */
    @Volatile var hold: Boolean = false
        private set

    /**
     * Sets [hold] under [applyLock]: an apply that already sampled it finishes its switch before the hold is true, and one that starts
     * after sees it (so a long-press or a dialog never races a switch that began a moment earlier).
     */
    fun setHold(h: Boolean) { synchronized(applyLock) { hold = h } }

    /** The guest signals it has read the catalog twice over: `catalog-setup-done` (end of 06-kestrel-setup) and `v2 catalog` in `desktop-caps` (the installer's start-up reads). */
    fun guestReady(setupDone: Boolean, capsText: String?): Boolean =
        setupDone && capsText != null && capsText.lines().any { it.trim() == "v2 catalog" }

    fun guestReady(run: File): Boolean = guestReady(
        File(run, "catalog-setup-done").exists(),
        try { File(run, "desktop-caps").readText() } catch (_: Exception) { null },
    )

    /**
     * A Linux start, from the top of `Supervisor.start` until guest-ready (or, for a start with no tools of ours or tools without
     * `share/apps-builtin`, until Running; or until it stops or fails). It also ends [WINDOW_CAP_MS] after Running, whatever the guest
     * did. [token] tells it from the next attempt's window.
     */
    internal class Window(val run: File, val token: Long, private val now: () -> Long = System::currentTimeMillis) {
        @Volatile var closed = false
        @Volatile var needsReady = true
        @Volatile var runningAt = 0L
        /** Why it ended, for the log (set once). */
        @Volatile var reason = ""
        fun end(why: String) { if (!closed) { closed = true; reason = why } }
        fun active(): Boolean {
            if (closed) return false
            if (needsReady && guestReady(run)) { end("guest ready"); return false }
            if (runningAt != 0L && now() - runningAt >= WINDOW_CAP_MS) { end("no guest-ready signal ${WINDOW_CAP_MS / 1000} s after Running"); return false }
            return true
        }
    }
    @Volatile private var window: Window? = null
    private val tokens = java.util.concurrent.atomic.AtomicLong(0)

    private fun startWindowActive() = window?.active() == true

    /** The top of `Supervisor.start`: a window opens and a 1 s poll runs while it is open (it applies a pending catalog once it closes). Returns the window's token. */
    fun startBegan(run: File): Long {
        val w = Window(run, tokens.incrementAndGet())
        window?.end("replaced by the next start")
        window = w
        thread(name = "kestrel-catalog-window", isDaemon = true) {
            while (w.active()) {
                try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
            }
            if (w.reason.isNotEmpty()) CatalogStore.log("start window ended: ${w.reason}")
            if (window === w) try { tryApply() } catch (e: Exception) { Log.w(TAG, "apply after the start window failed: $e") }
        }
        return w.token
    }

    private fun current(token: Long): Window? = window?.takeIf { it.token == token }

    /** The session has no tools of Kestrel's mounted (so no catalog bind and no guest-ready signal): its window ends at Running. A stale [token] is ignored. */
    fun startWithoutCatalog(token: Long) { current(token)?.needsReady = false }

    /** The session reached Running; [builtin] is whether its tools carry `share/apps-builtin` (the guest signals only then). A stale [token] is ignored. */
    fun startRunning(token: Long, builtin: Boolean = true) {
        val w = current(token) ?: return
        w.runningAt = System.currentTimeMillis()
        if (!w.needsReady) w.end("Running, no tools of ours")
        else if (!builtin) w.end("Running, tools without apps-builtin")
    }

    /** The session stopped or failed: the window ends and a pending catalog may be applied. A stale [token] is ignored. */
    fun startEnded(token: Long) {
        val w = current(token) ?: return
        w.end("the session stopped or failed")
        try { tryApply() } catch (e: Exception) { Log.w(TAG, "apply after a stop failed: $e") }
    }

    @Volatile private var appCtx: Context? = null

    /** Remembers the application context the idle test and the switch need (called by the service, the page and the debug receiver). */
    fun init(ctx: Context) { if (appCtx == null) appCtx = ctx.applicationContext }

    private fun snapshot(ctx: Context, withStart: Boolean): Snapshot {
        val paths = Paths(ctx)
        return Snapshot(
            installRunning = app.kestrel.linux.ui.DesktopInstall.running,
            sizeRequests = app.kestrel.linux.ui.DesktopInstall.requestsInFlight,
            statusRunning = app.kestrel.linux.ui.DesktopInstall.installerBusy(paths),
            creating = app.kestrel.linux.create.CreateService.anyRunning(),
            starting = withStart && startWindowActive(),
            hold = hold,
        )
    }

    private val applyLock = Any()

    /**
     * Applies a pending catalog before a session builds its bind: the same test without the start-window term (this very start is the
     * window, and nothing has read the catalog yet). Never throws.
     */
    fun applyForStart() {
        val ctx = appCtx ?: return
        try { applyIf(ctx, withStart = false) } catch (e: Exception) { Log.w(TAG, "apply before a start failed: $e") }
    }

    /** Switches to the pending catalog when the app is idle, then deletes what nothing holds. Cheap when nothing is pending; never throws. */
    fun tryApply() {
        val ctx = appCtx ?: return
        try { applyIf(ctx, withStart = true) } catch (e: Exception) { Log.w(TAG, "apply failed: $e") }
    }

    /** [tryApply] on a worker thread (the page's transitions call it from the UI thread). */
    fun tryApplyAsync() { thread(name = "kestrel-catalog-apply", isDaemon = true) { tryApply() } }

    /**
     * Whether a pending catalog should be tried again later: one is pending and what blocks is only the page's hold or an
     * installer's status line, the two with no end signal of their own (every other blocker ends with a call to [tryApply]).
     */
    fun retryWanted(pending: Boolean, s: Snapshot): Boolean =
        pending && (s.hold || s.statusRunning) && !s.installRunning && s.sizeRequests == 0 && !s.creating && !s.starting

    private val retrying = AtomicBoolean(false)

    private fun scheduleRetry() {
        if (!retrying.compareAndSet(false, true)) return
        thread(name = "kestrel-catalog-retry", isDaemon = true) {
            try {
                while (true) {
                    try { Thread.sleep(RETRY_MS) } catch (_: InterruptedException) { break }
                    val ctx = appCtx ?: break
                    val store = CatalogStore.of(ctx, Paths(ctx))
                    if (store.pending == 0L) break
                    try { applyIf(ctx, withStart = true, retry = false) } catch (e: Exception) { Log.w(TAG, "apply failed: $e") }
                    if (store.pending == 0L || !retryWanted(true, snapshot(ctx, true))) break
                }
            } finally { retrying.set(false) }
        }
    }

    /** The context-free form the check calls after a success. */
    fun tryApply(ctx: Context) { init(ctx); tryApply() }

    private fun applyIf(ctx: Context, withStart: Boolean, retry: Boolean = true) {
        var again = false
        synchronized(applyLock) {
            val store = CatalogStore.of(ctx, Paths(ctx))
            if (store.pending == 0L) return
            val snap = snapshot(ctx, withStart)
            if (!idle(snap)) { again = retry && retryWanted(true, snap); return@synchronized }
            // the built-in serial of this APK's tools (an APK update may have raised it above what was pending); no tools, no switch
            val tools = try {
                GuestTools(ctx, Paths(ctx)).ensure(inUse = setOfNotNull(SessionService.toolsDir?.name))
            } catch (e: Exception) { CatalogStore.log("apply: guest tools not available ($e)"); return@synchronized }
            if (store.choosePending(tools)) store.prune(store.inUseNow())
        }
        if (again) scheduleRetry()
    }
}
