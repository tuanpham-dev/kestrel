package app.kestrel.linux.ui

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import app.kestrel.linux.Compositor
import app.kestrel.linux.session.AppCatalog
import app.kestrel.linux.session.CatalogCheck
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.session.InstallFailure
import app.kestrel.linux.session.Systems
import java.io.File
import kotlin.concurrent.thread

/**
 * Installing XFCE, KDE Plasma or GNOME, their Full apps or the Touch shell (Settings → Desktop, Finish install), and installing, patching
 * and removing the apps of Settings → Install apps (target `app:ID`), through the running Linux's
 * kestrel-desktopd. One operation at a time for the whole app; its state outlives the Settings
 * screen (rotation, leaving and coming back), which only shows it. An operation another client started (the terminal command)
 * is followed too ([observe]).
 *
 * The request is "v2 install NAME" (a download phase, then an install phase, with bytes); a guest
 * that predates v2 refuses it and writes no status, so it is asked again in v1 ("install NAME").
 */
object DesktopInstall {
    sealed class State {
        data object Idle : State()
        /** [phase] is "download" (cancel works) or "install"; [done] and [total] are bytes (0 in v1). */
        data class Running(
            val desktop: String, val phase: String, val percent: Int, val done: Long, val total: Long,
            val text: String = "", val system: String = "", val v2: Boolean = true,
            /** The package manager's latest line, empty when there is none. */
            val activity: String = "",
            /** What an app target is doing: `install`, `remove` or `patch` (a desktop is always `install`). */
            val op: String = "install",
        ) : State() {
            /** Only a v2 guest cancels, and only while packages download. */
            val cancellable get() = v2 && phase == PHASE_DOWNLOAD
            /** An app operation (one app or several): its result is read from the apps' files, not a desktop's. */
            val isApp get() = desktop.startsWith("app:") || isMulti
            /** Several apps installed as one operation (`multi:a,b`). */
            val isMulti get() = desktop.startsWith("multi:")
            /** The ids of a `multi:a,b` target in request order, else empty. */
            val ids: List<String> get() = multiIds(desktop)
        }
        data class Done(val desktop: String, val system: String = "") : State()
        data class Failed(val desktop: String, val reason: String, val done: Long = 0, val system: String = "", val pkg: String = "") : State() {
            val isApp get() = desktop.startsWith("app:") || desktop.startsWith("multi:")
        }
    }

    /** The ids of a `multi:a,b[#TOKEN]` target in request order; empty for any other target. */
    fun multiIds(target: String): List<String> =
        if (target.startsWith("multi:")) target.removePrefix("multi:").substringBefore('#').split(',').filter { it.isNotEmpty() } else emptyList()

    const val PHASE_DOWNLOAD = "download"
    const val PHASE_INSTALL = "install"
    const val PHASE_REMOVE = "remove"
    const val PHASE_PATCH = "patch"
    private val PHASES = setOf(PHASE_DOWNLOAD, PHASE_INSTALL, PHASE_REMOVE, PHASE_PATCH)

    /** One status line of the guest, for [pkg]: the state it reports, or null (not this install's, or unreadable). */
    sealed class Line {
        data class Progress(val phase: String, val percent: Int, val done: Long, val total: Long, val text: String, val activity: String = "") : Line()
        data object Done : Line()
        data class Failed(val done: Long, val reason: String) : Line()
    }

    /**
     * Parses a status line: v2 `v2 running NAME PHASE PERCENT DONE TOTAL TEXT | v2 done NAME | v2 failed NAME DONE TEXT`,
     * or, when the first field is not `v2` (an old guest), v1 `running NAME PERCENT TEXT | done NAME | failed NAME TEXT`.
     * A v1 progress is reported as the download phase without bytes. A v2 running line's TEXT may carry the package manager's
     * latest line after one TAB (`TEXT<TAB>ACTIVITY`); an older guest has none.
     */
    fun parseStatus(line: String, pkg: String): Line? {
        val t = line.trim().split(" ")
        if (t.isEmpty()) return null
        return if (t[0] == "v2") parseV2(t.drop(1), pkg) else parseV1(t, pkg)
    }

    /**
     * The target and state of any status line (`running`, `done` and `failed`, v2 or v1), whoever's it is: the name is the
     * request's target (`app:ID#TOKEN` for an app request that had a token). Null for a line that says no state (`idle`, `v2 state …`) and noise.
     */
    fun parseAny(line: String): Pair<String, Line>? {
        val t = line.trim().split(" ")
        val v2 = t.firstOrNull() == "v2"
        val name = t.getOrNull(if (v2) 2 else 1)?.takeIf { it.isNotEmpty() } ?: return null
        val l = if (v2) parseV2(t.drop(1), name) else parseV1(t, name)
        return l?.let { name to it }
    }

    private fun parseV2(t: List<String>, pkg: String): Line? {
        if (t.getOrNull(1) != pkg) return null
        return when (t[0]) {
            "running" -> {
                val phase = t.getOrNull(2)?.takeIf { it in PHASES } ?: return null
                val rest = t.drop(6).joinToString(" ")
                Line.Progress(
                    phase, t.getOrNull(3)?.toIntOrNull()?.coerceIn(0, 100) ?: 0,
                    t.getOrNull(4)?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                    t.getOrNull(5)?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                    rest.substringBefore('\t').trim(),
                    cleanActivity(rest.substringAfter('\t', "")),
                )
            }
            "done" -> Line.Done
            "failed" -> Line.Failed(
                t.getOrNull(2)?.toLongOrNull()?.coerceAtLeast(0) ?: 0,
                t.drop(3).joinToString(" ").ifBlank { "apt failed (see the logs)" },
            )
            else -> null // "idle" and anything newer
        }
    }

    /** The activity line made safe to show: no control characters, one line, at most [ACTIVITY_MAX] characters. */
    fun cleanActivity(s: String): String =
        shortGet(s.filter { it >= ' ' && it != '\u007f' }.trim()).take(ACTIVITY_MAX)

    /** An apt "Get:41 http://host/debian trixie/main arm64 pkg arm64 1.0 [3 MB]" without the URL, suite and first arch: "Get:41 pkg arm64 1.0 [3 MB]". */
    internal fun shortGet(s: String): String {
        if (!s.startsWith("Get:")) return s
        val t = s.split(' ')
        return if (t.size > 5 && t[1].contains("://")) (listOf(t[0]) + t.drop(4)).joinToString(" ") else s
    }

    const val ACTIVITY_MAX = 200

    /**
     * The one muted monospaced line under an install's progress bar: ellipsised to one line, so it fits at phone width;
     * not announced by screen readers (it changes every second; the phase changes are announced elsewhere).
     * Hidden while [text] is empty.
     */
    fun activityView(ctx: Context, t: Theme.Tokens, text: String): android.widget.TextView = android.widget.TextView(ctx).apply {
        this.text = text
        textSize = 12f
        setTextColor(t.muted)
        typeface = android.graphics.Typeface.MONOSPACE
        setSingleLine(true)
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        importantForAccessibility = android.view.View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = if (text.isEmpty()) android.view.View.GONE else android.view.View.VISIBLE
    }

    private fun parseV1(t: List<String>, pkg: String): Line? {
        if (t.getOrNull(1) != pkg) return null
        return when (t[0]) {
            "running" -> Line.Progress(PHASE_DOWNLOAD, t.getOrNull(2)?.toIntOrNull()?.coerceIn(0, 100) ?: 0, 0, 0, t.drop(3).joinToString(" "))
            "done" -> Line.Done
            "failed" -> Line.Failed(0, t.drop(2).joinToString(" ").ifBlank { "apt failed (see the logs)" })
            else -> null
        }
    }

    @Volatile var state: State = State.Idle
        private set

    /** How an install ended, for [runPending]: what it does to the pending field depends on it. */
    private enum class Outcome {
        DONE,
        /** The package manager failed (a real failure: shown in Settings). */
        FAILED,
        /** The person cancelled the download. */
        CANCELLED,
        /** Linux stopped (or another session started) while it ran. */
        INTERRUPTED,
        /** The installer in Linux never answered. */
        UNREACHABLE,
        /** The installer was busy with another target: nothing started, nothing failed ([lastBusy]). */
        BUSY,
    }
    private class Ended(val serial: Int, val outcome: Outcome, val failure: State.Failed?)
    private class Result(val state: State, val outcome: Outcome)

    /** Counts the installs started; [ended] is the last one's end (set before [state] shows it). */
    @Volatile private var serial = 0
    @Volatile private var ended: Ended? = null

    /**
     * The install belongs to the session it started in: that one still runs, the system is the one
     * running, and no other session started since ([SessionService.startCount]). A thread of an earlier
     * session that sees this go false ends without sending anything to Linux (it would reach the new
     * system's installer).
     */
    private fun alive(gen: Int, system: String) =
        SessionService.sessionActive && SessionService.startCount == gen && Paths.running == system

    val running get() = state is State.Running

    /** The request's package name and format of the current install, for [cancel]. */
    @Volatile private var activePkg = ""
    @Volatile private var activeV2 = false
    /** The token of the running (or last followed) operation's request: its multi record carries it. */
    @Volatile var activeToken = ""
        private set

    /** A cancel was sent for the running install: its end is a neutral return to idle, not a failure. */
    @Volatile var cancelling = false
        private set

    /** The system the running (or last finished, not yet acknowledged) install is for. */
    val system: String get() = when (val s = state) {
        is State.Running -> s.system
        is State.Done -> s.system
        is State.Failed -> s.system
        State.Idle -> when (val r = desktopResult) { is State.Done -> r.system; is State.Failed -> r.system; else -> "" }
    }

    /**
     * How the last desktop install (`plasma`, `touch`, `apps:full` …) ended, [State.Done] or [State.Failed], until a page shows it and
     * calls [acknowledge] (or the next desktop install starts). Kept apart from [state], which returns to Idle at once, so another
     * operation can be followed and an app operation never erases a desktop's result.
     */
    @Volatile var desktopResult: State? = null
        private set

    /**
     * Starts installing [desktop] in system [system] ([pkg]: its request, `NAME`, `NAME:full` for the Full app set, `touch` or `apps:full`); false when one is running already (one at a
     * time for the whole app). The result is applied here, for that system, whatever screen is
     * open: a finished KDE Plasma or GNOME becomes the system's desktop; the Touch shell, when
     * [adopt] (the person asked for it), turns the shell on. An automatic shell install ([adopt]
     * false) leaves the desktop choice as it is.
     */
    fun start(ctx: Context, paths: Paths, system: String, desktop: String, pkg: String = desktop.removeSuffix("-apps"), adopt: Boolean = false): Boolean =
        begin(ctx, paths, system, desktop, pkg, adopt, REACH_WAIT_MS, SessionService.startCount) != 0

    /**
     * Starts [op] (`install`, `remove` or `patch`) of app [id] in system [system]; false when an operation runs already. The request
     * carries a token of its own, so its answers cannot be taken for another request's. A failure is kept in [appFailures]
     * until this app's next operation; the end of the operation is a return to Idle (an app's result is read from its files).
     * When the installer turns out to be busy with another target, [lastBusy] names it and the operation is not started.
     */
    fun startApp(ctx: Context, paths: Paths, system: String, id: String, op: String): Boolean {
        if (!APP_ID.matches(id) || op !in setOf("install", "remove", "patch")) return false
        if (running) return false
        val ok = begin(ctx, paths, system, "app:$id", "app:$id#${newToken()}", false, REACH_WAIT_MS, SessionService.startCount, op) != 0
        return ok
    }

    /**
     * Installs the apps [ids] (two to 15, each a catalog id, none twice) as one operation in system [system]; false when an operation
     * runs already or the list is not like that. One request, one record of the per-app results ([readRecord]).
     */
    fun startApps(ctx: Context, paths: Paths, system: String, ids: List<String>): Boolean {
        if (ids.size !in 2..MULTI_MAX || ids.toSet().size != ids.size || !ids.all { APP_ID.matches(it) }) return false
        if (running) return false
        val target = "multi:${ids.joinToString(",")}"
        return begin(ctx, paths, system, target, "$target#${newToken()}", false, REACH_WAIT_MS, SessionService.startCount, "install") != 0
    }

    /** The most apps one operation takes (the guest refuses more). */
    const val MULTI_MAX = 15

    private val APP_ID = Regex("[a-z0-9-]+")
    private fun newToken() = java.util.UUID.randomUUID().toString().replace("-", "").take(12)

    /** Failures of app operations, per `"$system/$id"`, until that app's next operation (an app failure never shows as a desktop's). */
    private val appFails = java.util.concurrent.ConcurrentHashMap<String, State.Failed>()
    val appFailures: Map<String, State.Failed> get() = appFails

    /** "GIMP is being installed" / "2 apps are being installed" for the name the busy line carried. */
    fun beingInstalled(name: String) = if (Regex("\\d+ apps").matches(name)) "$name are being installed" else "$name is being installed"
    /** The display name of the target the installer was busy with when the last request found it so (empty: not busy); cleared by the next start. */
    @Volatile var lastBusy: String = ""
        private set
    /** When [lastBusy] was set (uptime ms): a page shows it for a few seconds only. */
    @Volatile var lastBusyAt = 0L
        private set

    private fun targetOf(pkg: String) = pkg.substringBefore('#')
    private fun isAppTarget(pkg: String) = pkg.startsWith("app:") || pkg.startsWith("multi:")
    private fun failKey(system: String, pkg: String) = "$system/${targetOf(pkg).removePrefix("app:")}"
    /** The failure keys an operation on [pkg] clears when it starts: the app's, or each app's of a multi target. */
    private fun failKeys(system: String, pkg: String): List<String> =
        if (pkg.startsWith("multi:")) multiIds(pkg).map { "$system/$it" } else listOf(failKey(system, pkg))

    /**
     * The status file's running line when it was written within the last 15 seconds (an operation Linux's installer runs now, whoever
     * started it), else null. [observe] adopts it; the catalog's idle test ([app.kestrel.linux.session.CatalogCheck.idle]) reads it directly,
     * so an operation started from a terminal blocks a catalog switch with no page open.
     */
    private fun freshRunning(paths: Paths): Pair<String, Line.Progress>? {
        val f = File(paths.run, "desktop-status")
        val text = try { f.readText() } catch (_: Exception) { return null }
        return runningLineOf(text, f.lastModified(), System.currentTimeMillis())
    }

    /** [freshRunning]'s test on a status file's [text] and [modified] time at [now]. */
    internal fun runningLineOf(text: String, modified: Long, now: Long): Pair<String, Line.Progress>? {
        if (now - modified > ADOPT_FRESH_MS) return null
        val (name, l) = parseAny(text) ?: return null
        return if (l is Line.Progress) name to l else null
    }

    /** An operation of Linux's installer is running (fresh running line), whoever started it. */
    fun installerBusy(paths: Paths): Boolean = freshRunning(paths) != null

    /** Size and removal-plan requests in flight (they run in Linux's installer, so a catalog switch waits for them). */
    private val asking = java.util.concurrent.atomic.AtomicInteger()
    val requestsInFlight: Int get() = asking.get()

    /**
     * Follows an operation Linux's installer runs that this app did not start (the terminal command, or an install begun before Kestrel's
     * process was restarted), without sending a request: when nothing is shown, Linux runs for [system] and its status file was written
     * within the last 15 seconds and holds a running line. Cheap; the pages call it when shown and on an idle tick.
     */
    fun observe(ctx: Context, paths: Paths, system: String) {
        if (state != State.Idle) return
        if (!SessionService.sessionActive || Paths.running != system) return
        val (name, l) = freshRunning(paths) ?: return
        begin(ctx, paths, system, targetOf(name), name, false, REACH_WAIT_MS, SessionService.startCount, attach = l)
    }

    /** [start], for the session [gen]; the install's serial number, 0 when one is running already. [reachWaitMs] is how long Linux's installer may take to answer. */
    @Synchronized
    private fun begin(
        ctx: Context, paths: Paths, system: String, desktop: String, pkg: String, adopt: Boolean, reachWaitMs: Long, gen: Int,
        op: String = "install", attach: Line.Progress? = null,
    ): Int {
        if (running) return 0
        val isApp = isAppTarget(pkg)
        // a removal and a patch never download: they start in their own phase, which cannot be cancelled
        state = if (attach != null) State.Running(desktop, attach.phase, attach.percent, attach.done, attach.total, attach.text, system, true, attach.activity, opOf(attach.phase, op))
            else when (op) {
                "remove" -> State.Running(desktop, PHASE_REMOVE, 0, 0, 0, "Removing", system, op = op)
                "patch" -> State.Running(desktop, PHASE_PATCH, 0, 0, 0, "Applying Kestrel's options", system, op = op)
                else -> State.Running(desktop, PHASE_DOWNLOAD, 0, 0, 0, "Starting", system, op = op)
            }
        activePkg = targetOf(pkg)
        activeToken = pkg.substringAfter('#', "")
        activeV2 = true
        cancelling = false
        // following an operation after BUSY keeps the line that says what the installer was busy with
        if (attach == null) lastBusy = ""
        held.remove(system)  // starting any operation clears the system's several-apps message
        if (isApp) { for (k in failKeys(system, pkg)) appFails.remove(k) }
        else if (attach == null) { clearFailure(ctx, system); desktopResult = null }
        appCtx = ctx.applicationContext
        val mine = ++serial
        val app = ctx.applicationContext
        thread(name = "kestrel-desktop-install") {
            if (isApp) try { AppCatalog.forSystem(app, paths, system) } catch (_: Exception) {} // the names the screens show
            val r = run(app, paths, system, desktop, pkg, gen, reachWaitMs, op, attach != null)
            var st = r.state
            var outcome = r.outcome
            if (outcome == Outcome.DONE) apply(app, paths, system, pkg, adopt)
            // several apps: what each did (the record) and the one message for a failure of the whole selection; the shared state
            // returns to idle, and nothing is ever kept under the multi target itself
            if (pkg.startsWith("multi:")) st = endMulti(app, paths, system, pkg, gen, st, outcome)
            // a cancel the person asked for returns to idle, as if nothing had started; so does one asked for elsewhere (the Linux
            // window, `kestrel-app cancel`): the installer's closing line says "Cancelled" whoever asked
            if (outcome == Outcome.FAILED && isCancelEnd(cancelling, st)) { st = State.Idle; outcome = Outcome.CANCELLED }
            // Linux stopping is not a result: nothing to show, the install is asked for again
            if (outcome == Outcome.INTERRUPTED) st = State.Idle
            ended = Ended(mine, outcome, st as? State.Failed)
            // an app's result is its files' state and, for a failure, its row's sentence; a desktop's result has a field of its own:
            // the shared state returns to idle, so the next operation can be followed (or started) at once
            if (isApp && !pkg.startsWith("multi:")) (st as? State.Failed)?.let { appFails[failKey(system, pkg)] = it }
            else if (st is State.Done || st is State.Failed) desktopResult = st
            if (st !is State.Running) st = State.Idle
            state = st
            cancelling = false
            // the installer may be busy with something else (BUSY), or have started the next operation: follow it
            try { observe(app, paths, system) } catch (_: Exception) {}
            // the operation is over: a catalog that waited for it may be switched in now
            try { CatalogCheck.tryApply() } catch (_: Exception) {}
        }
        return mine
    }

    /** A failed end is a cancel: this page asked for it, or the installer's own sentence says so (cancelled from the window or the terminal). */
    internal fun isCancelEnd(askedHere: Boolean, st: State) = askedHere || (st as? State.Failed)?.reason == "Cancelled"

    /** The operation [mine] ended: the serial reached it, or moved past it (another operation was followed since). */
    internal fun finishedFor(endedSerial: Int, mine: Int) = endedSerial >= mine

    /** How operation [mine] ended; when the serial has moved on, it was handed over to another operation: reported as busy. */
    private fun endOf(mine: Int): Ended? {
        val e = ended ?: return null
        return if (e.serial == mine) e else Ended(mine, Outcome.BUSY, null)
    }

    private fun opOf(phase: String, was: String) = when (phase) { PHASE_REMOVE -> "remove"; PHASE_PATCH -> "patch"; else -> was }

    /** Forgets the failure of an earlier first-start install of [system] (it is tried again, or a desktop was chosen). */
    fun clearFailure(ctx: Context, system: String) {
        val systems = Systems.of(ctx)
        if (systems.get(system)?.installFailure != null) systems.update(system) { it.copy(installFailure = null) }
    }

    /**
     * The installs a new system waits for: the Touch shell first (`meta.pendingShell`), then the
     * desktop (`meta.pendingDesktop`), one after the other. Blocks until they end; [notify] gets a line
     * for the session notification, [offerRestart] is called when something was installed (the
     * notification then offers Restart Linux now). A finished one clears its field. A failure of the
     * package manager clears it too and is kept in the system's metadata for Settings → Desktop (XFCE
     * stays in use; Try again is manual). A stop, a cancel, another session or an installer that never
     * answered keeps the field: the install starts again with the next session. [gen] is the session's
     * [SessionService.startCount].
     */
    fun runPending(ctx: Context, paths: Paths, id: String, gen: Int, notify: (String) -> Unit, offerRestart: () -> Unit) {
        val app = ctx.applicationContext
        val systems = Systems.of(app)
        val steps = ArrayList<Pair<String, String>>() // desktop to install -> field it clears
        val info = systems.get(id) ?: return
        if (info.pendingShell) steps.add("touch" to "shell")
        val pd = info.pendingDesktop
        if (pd == "plasma" || pd == "gnome") steps.add(pd to "desktop")
        else if (pd != null) systems.update(id) { it.copy(pendingDesktop = null) }
        var installed = false
        for ((d, field) in steps) {
            var mine = 0
            while (mine == 0) {
                if (!alive(gen, id)) return
                mine = begin(app, paths, id, d, d.removeSuffix("-apps"), d == "touch", PENDING_REACH_WAIT_MS, gen)
                if (mine == 0) Thread.sleep(1000)
            }
            while (!finishedFor(ended?.serial ?: 0, mine)) {
                Thread.sleep(500)
                val s = state
                if (s is State.Running && s.system == id) notify("Installing ${nameOf(s)}: ${s.percent}%")
            }
            val e = endOf(mine) ?: return
            val clear = { systems.update(id) { if (field == "shell") it.copy(pendingShell = false) else it.copy(pendingDesktop = null) } }
            when (e.outcome) {
                Outcome.DONE -> { clear(); installed = true }
                Outcome.FAILED -> {
                    clear()
                    val f = e.failure
                    if (f != null) systems.update(id) { it.copy(installFailure = InstallFailure(d, f.reason, f.done)) }
                    if (alive(gen, id)) notify("Installing ${nameOfDesktop(d)} failed; XFCE stays. See Settings → Desktop.")
                    return
                }
                Outcome.UNREACHABLE -> {
                    if (alive(gen, id)) notify("Could not reach Linux's installer; ${nameOfDesktop(d)} is tried again at the next start.")
                    return
                }
                Outcome.CANCELLED, Outcome.INTERRUPTED, Outcome.BUSY -> return
            }
        }
        if (installed) { notify("Installed. Restart Linux now to use it."); offerRestart() }
    }

    private fun nameOfDesktop(d: String) = when (d) { "plasma" -> "KDE Plasma"; "gnome" -> "GNOME"; "touch" -> "the Touch shell"; else -> d }

    /** Writes the result of a finished install of [pkg] into [system]'s desktop choice. */
    private fun apply(ctx: Context, paths: Paths, system: String, pkg: String, adopt: Boolean) {
        if (isAppTarget(pkg)) return
        val raw = try { File(paths.rootfsOf(system), "etc/kestrel/desktop").readText() } catch (_: Exception) { "" }
        val (base, shell) = Systems.parseDesktop(raw)
        val metaShell = Systems.of(ctx).get(system)?.shell ?: shell
        val target = pkg.substringBefore(':')
        when {
            target == "xfce" || target == "plasma" || target == "gnome" -> {
                writeDesktop(ctx, paths, system, target, metaShell)
                if (pkg.endsWith(":full")) Systems.of(ctx).update(system) { it.copy(apps = "full") }
            }
            // the Full apps of the desktop that is installed (Settings → Desktop → Add the Full apps)
            pkg == "apps:full" -> Systems.of(ctx).update(system) { it.copy(apps = "full") }
            pkg == "touch" && adopt -> writeDesktop(ctx, paths, system, base, true)
        }
    }

    /**
     * Saves system [id]'s desktop [base] with the Touch shell [shell]: the file the guest and the previous
     * release read (atomically: Linux may be starting), and the shell switch in the metadata.
     */
    fun writeDesktop(ctx: Context, paths: Paths, id: String, base: String, shell: Boolean): Boolean = try {
        val dir = File(paths.rootfsOf(id), "etc/kestrel").apply { mkdirs() }
        val tmp = File(dir, ".desktop.tmp")
        tmp.writeText((if (!shell) base else if (base == "xfce") "touch" else "$base-apps") + "\n")
        tmp.renameTo(File(dir, "desktop")).also { if (it) Systems.of(ctx).update(id) { i -> i.copy(shell = shell) } }
    } catch (_: Exception) { false }

    /**
     * Asks the guest to stop the download. False when nothing is downloading (the install phase
     * cannot be cancelled) or the guest is v1. The install then ends as [State.Failed] ("Cancelled").
     */
    fun cancel(paths: Paths): Boolean {
        val s = state as? State.Running ?: return false
        if (!s.cancellable || !activeV2 || s.op != "install") return false
        // the plain target: it names the app whatever token the running request had
        return try { send(File(paths.run, "desktop-request"), "v2 cancel $activePkg"); cancelling = true; true } catch (_: ErrnoException) { false }
    }

    /** The stop wait: up to three minutes for an install to finish. */
    const val STOP_WAIT_MS = 180_000L

    /** One guarded stop at a time: set while its question or its progress dialog is up. */
    private val guarding = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun nameOf(s: State.Running) = displayName(s.desktop)

    /** What a target is called on screen: the catalog's name for an app, the desktop's name otherwise. */
    fun displayName(target: String): String = when {
        target.startsWith("app:") -> AppCatalog.nameOf(target.removePrefix("app:"))
        target.startsWith("multi:") -> "${multiIds(target).size} apps"
        else -> when (target.removeSuffix("-apps").substringBefore(':')) { "plasma" -> "KDE Plasma"; "gnome" -> "GNOME"; "xfce" -> "XFCE"; "touch" -> "the Touch shell"; "apps" -> "the Full apps"; else -> target }
    }

    /** "Installing GIMP", "Removing GIMP", "Patching GIMP". */
    private fun doing(s: State.Running) = when (s.op) { "remove" -> "Removing"; "patch" -> "Patching"; else -> "Installing" } + " " + nameOf(s)

    /**
     * Stop Linux or Switch while a desktop installs: asks first ("Installing KDE Plasma. Stop now?").
     * A download is cancelled; the installing part is waited for in a progress dialog with
     * "Stop now anyway", up to [timeoutMs] (three minutes). Then [then] runs (on the main thread).
     * With no install running it runs [then] at once. One waiter at a time: a second call while one is
     * open does nothing and returns false. [onAbort] runs when the person backs out.
     */
    fun guardStop(a: android.app.Activity, timeoutMs: Long = STOP_WAIT_MS, onAbort: () -> Unit = {}, then: () -> Unit): Boolean {
        val s = state as? State.Running
        if (s == null) { then(); return true }
        if (!guarding.compareAndSet(false, true)) return false
        val k = Kit(a, Theme.tokens(a))
        var chosen = false
        val dlg = k.confirm("${doing(s)}. Stop now?",
            if (s.cancellable) "The download is cancelled; downloaded packages are kept, so installing again continues."
            else if (s.op == "remove") "The packages are being removed. Kestrel waits for that to finish first (up to 3 minutes); you can stop right away instead."
            else "The packages are being installed. Kestrel waits for that to finish first (up to 3 minutes); you can stop right away instead.", "Stop", true) {
            chosen = true
            if (s.cancellable) cancel(Paths(a))
            wait(a, k, timeoutMs, then)
        }
        dlg.setOnDismissListener { if (!chosen) { guarding.set(false); onAbort() } }
        dlg.show()
        return true
    }

    /** The progress dialog: follows the install until it ends, [timeoutMs] passes or "Stop now anyway" is tapped. */
    private fun wait(a: android.app.Activity, k: Kit, timeoutMs: Long, then: () -> Unit) {
        val t = k.t
        val title = k.note("").apply { setTextColor(t.text); textSize = 20f }
        val detail = k.note("").apply { setTextColor(t.text2); textSize = 15f }
        val fill = android.view.View(a).apply { background = k.shape(t.text, 3) }
        val bar = android.widget.FrameLayout(a).apply {
            background = k.shape(t.line, 3)
            addView(fill, android.widget.FrameLayout.LayoutParams(0, k.dp(6)))
        }
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var dlg: android.app.Dialog
        fun finish() {
            if (!done.compareAndSet(false, true)) return
            try { dlg.dismiss() } catch (_: Exception) {}
            guarding.set(false)
            then()
        }
        val now = k.outlineButton("Stop now anyway") { finish() }
        val col = android.widget.LinearLayout(a).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(title)
            addView(bar, android.widget.LinearLayout.LayoutParams(-1, k.dp(6)).apply { topMargin = k.dp(14) })
            addView(detail, android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(12) })
            addView(now, android.widget.LinearLayout.LayoutParams(-2, -2).apply { topMargin = k.dp(16); gravity = android.view.Gravity.END })
        }
        dlg = k.sheet(col)
        dlg.setCancelable(false)
        dlg.setCanceledOnTouchOutside(false)
        fun refresh() {
            val s = state as? State.Running
            if (s == null) return
            title.text = if (cancelling) "Cancelling the install of ${nameOf(s)}" else doing(s)
            val w = bar.width * (if (cancelling) 0 else s.percent) / 100
            fill.layoutParams = (fill.layoutParams as android.widget.FrameLayout.LayoutParams).apply { width = w }
            detail.text = if (cancelling) "Stopping the download. Linux stops right after."
                else "${when (s.phase) { PHASE_DOWNLOAD -> "Downloading"; PHASE_REMOVE -> "Removing the packages"; PHASE_PATCH -> "Applying Kestrel's options"; else -> "Installing the packages" }}: ${s.percent}%. " +
                    "Linux stops when this ends, or after 3 minutes. Stopping now cuts it off; the next operation repairs it."
        }
        refresh()
        dlg.show()
        thread(name = "kestrel-guard-stop") {
            val until = System.currentTimeMillis() + timeoutMs
            while (!done.get() && running && System.currentTimeMillis() < until) {
                a.runOnUiThread { if (!done.get()) refresh() }
                Thread.sleep(500)
            }
            a.runOnUiThread { finish() }
        }
    }

    /** How [runFinish] ended. */
    sealed class Finished {
        data object Ok : Finished()
        /** The person cancelled the download: nothing failed, the system stays unfinished. */
        data object Cancelled : Finished()
        /** [desktop] is the request that failed (a desktop, with `:full` for its Full set, or `touch`). */
        data class Failed(val desktop: String, val reason: String, val done: Long) : Finished()
    }

    /**
     * Finish install's step 5, blocking: installs what system [id] still lacks, one request after the other: its
     * chosen desktop (the metadata's app set decides `NAME` or `NAME:full`), then the Touch shell when the system
     * has it on and its libraries are missing. Each step is asked only while it is needed, so a step another install
     * did meanwhile is not repeated. [progress] gets the install's state about every half second. [gen] is the
     * running session's [SessionService.startCount]; an install belongs to it ([alive]).
     */
    fun runFinish(ctx: Context, paths: Paths, id: String, gen: Int, progress: (State.Running) -> Unit): Finished {
        val app = ctx.applicationContext
        val systems = Systems.of(app)
        val info = systems.get(id) ?: return Finished.Failed("xfce", "The system is gone.", 0)
        val root = paths.rootfsOf(id)
        val chosen = Systems.chosenDesktop(root)
        class Step(val pkg: String, val needed: () -> Boolean, val adopt: Boolean = false)
        val steps = listOf(
            Step(if (info.apps == "full") "$chosen:full" else chosen, { !Systems.desktopPresent(root, chosen, info.shell) }),
            Step("touch", { systems.get(id)?.shell == true && !Compositor.desktopInstalled(app, id, "touch") }),
        )
        for (st in steps) {
            if (!st.needed()) continue
            var mine = 0
            while (mine == 0) {
                if (!alive(gen, id)) return Finished.Failed(st.pkg, "Linux stopped before the install started.", 0)
                mine = begin(app, paths, id, st.pkg.substringBefore(':'), st.pkg, st.adopt, PENDING_REACH_WAIT_MS, gen)
                if (mine == 0) Thread.sleep(1000)
            }
            while (!finishedFor(ended?.serial ?: 0, mine)) {
                Thread.sleep(500)
                (state as? State.Running)?.takeIf { it.system == id }?.let(progress)
            }
            val e = endOf(mine) ?: return Finished.Failed(st.pkg, "The install did not report.", 0)
            when (e.outcome) {
                Outcome.DONE -> {}
                Outcome.CANCELLED -> return Finished.Cancelled
                Outcome.FAILED -> return Finished.Failed(st.pkg, e.failure?.reason ?: "The package manager failed.", e.failure?.done ?: 0)
                Outcome.UNREACHABLE -> return Finished.Failed(st.pkg, "Could not reach Linux's installer. Try again.", 0)
                Outcome.INTERRUPTED -> return Finished.Failed(st.pkg, "Linux was stopped during the install. Try again continues it.", 0)
                Outcome.BUSY -> return Finished.Failed(st.pkg, "${beingInstalled(lastBusy.ifEmpty { "Another install" })}. Wait until it is done, then try again.", 0)
            }
        }
        if (system == id) acknowledge()
        return Finished.Ok
    }

    /** Clears a finished install's result once shown. */
    fun acknowledge() { desktopResult = null }

    /**
     * What the running system still has to download for [pkg] (a request target such as `plasma` or `gnome:full`), bytes: the
     * guest's dry run against what is installed there. Blocks up to [timeoutMs]; null when the guest does not answer (an older
     * one, busy, or the package manager failed). Not while an install runs.
     */
    fun remainingBytes(paths: Paths, pkg: String, timeoutMs: Long = 90_000): Long? {
        if (running) return null
        // nobody deletes files in the shared folder: the answer is the line for this target that came after the request
        val out = File(paths.run, "desktop-size")
        val text0 = try { out.readText() } catch (_: Exception) { "" }
        val mtime0 = out.lastModified()
        try { send(File(paths.run, "desktop-request"), "v2 size $pkg") } catch (_: ErrnoException) { return null }
        val end = android.os.SystemClock.uptimeMillis() + timeoutMs
        while (android.os.SystemClock.uptimeMillis() < end) {
            val text = try { out.readText() } catch (_: Exception) { "" }
            val f = text.trim().split(' ')
            if (f.getOrNull(0) == pkg && (out.lastModified() != mtime0 || text != text0)) return f.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0 }
            Thread.sleep(500)
        }
        return null
    }

    /** What removing an app would take away, from the installer's dry run (`kestrel-app __plan-remove`). */
    sealed class RemovePlan {
        /** Only the app's packages and what only they needed: [count] packages. */
        data class Ok(val count: Int) : RemovePlan()
        /** Other packages would go with it. */
        data class Refused(val pkgs: List<String>) : RemovePlan()
        /** Busy, not installed, the dry run failed, or no answer in time. */
        data object Unknown : RemovePlan()
    }

    /** The `app-plan` line for [name] (`app:ID#TOKEN`), or null when it is another request's or says nothing usable. */
    fun parsePlan(text: String, name: String): RemovePlan? {
        val t = text.trim().split(" ").filter { it.isNotEmpty() }
        if (t.firstOrNull() != name) return null
        return when (t.getOrNull(1)) {
            "ok" -> RemovePlan.Ok(t.getOrNull(2)?.toIntOrNull()?.coerceAtLeast(0) ?: 0)
            "refused" -> RemovePlan.Refused(t.drop(2))
            "failed" -> RemovePlan.Unknown
            else -> null
        }
    }

    /** The `desktop-size` line for [name]: its download bytes, -1 for `failed`; null when it is another request's. */
    fun parseSize(text: String, name: String): Long? = parseSizeLine(text, name)?.download

    /**
     * What the installer measured for a request: [download] and [installed] bytes of the dry run (-1: it failed), and [approx], the
     * bytes the catalog estimates for the selected apps whose source is not on the system yet (the fourth field of a `multi:` answer;
     * 0 when it is absent or the answer is an older guest's).
     */
    data class SizeLine(val download: Long, val installed: Long, val approx: Long)

    fun parseSizeLine(text: String, name: String): SizeLine? {
        val t = text.trim().split(" ").filter { it.isNotEmpty() }
        if (t.firstOrNull() != name) return null
        val dl = if (t.getOrNull(1) == "failed") -1 else t.getOrNull(1)?.toLongOrNull()?.takeIf { it >= 0 } ?: -1
        if (dl < 0) return SizeLine(-1, -1, 0)
        return SizeLine(dl, t.getOrNull(2)?.toLongOrNull()?.takeIf { it >= 0 } ?: 0, t.getOrNull(3)?.toLongOrNull()?.takeIf { it >= 0 } ?: 0)
    }

    /**
     * What removing app [id] would remove, asked of the running Linux: one request with a token of its own, the answer read from
     * `app-plan` (nobody deletes files in the shared folder). [onResult] runs on a worker thread, within 60 s; [RemovePlan.Unknown] when Linux does not answer.
     */
    fun planRemove(paths: Paths, id: String, onResult: (RemovePlan) -> Unit) {
        ask(paths, "plan-remove", id, "app-plan", { text, name -> parsePlan(text, name) }) { onResult(it ?: RemovePlan.Unknown) }
    }

    /**
     * What the selection [ids] still has to download: [onResult] gets the dry run's download bytes for the apps whose source is on the
     * system (null: it could not say, or no answer within [timeoutMs]) and the catalog's approximate bytes for the others (0 = exact).
     * The request carries a token of its own; answers of other tokens are ignored. Runs on a worker thread of its own.
     */
    fun sizeOfApps(paths: Paths, ids: List<String>, timeoutMs: Long, onResult: (dl: Long?, approx: Long) -> Unit) {
        asking.incrementAndGet()
        thread(name = "kestrel-app-size") {
            val target = "multi:${ids.joinToString(",")}"
            val token = newToken()
            val name = "$target#$token"
            val f = File(paths.run, "desktop-size")
            var r: SizeLine? = null
            try {
                send(File(paths.run, "desktop-request"), "v2 size $target $token")
                val end = android.os.SystemClock.uptimeMillis() + timeoutMs
                while (r == null && android.os.SystemClock.uptimeMillis() < end) {
                    r = parseSizeLine(try { f.readText() } catch (_: Exception) { "" }, name)
                    if (r == null) Thread.sleep(250)
                }
            } catch (_: ErrnoException) {} finally { asking.decrementAndGet() }
            val got = r
            try { CatalogCheck.tryApply() } catch (_: Exception) {}
            if (got == null || got.download < 0) onResult(null, got?.approx ?: 0) else onResult(got.download, got.approx)
        }
    }

    /** What app [id] (or any target) still has to download, bytes: the dry run of `v2 size`. [onResult] gets null when it cannot say (busy, failed, no answer in 60 s). */
    fun sizeOf(paths: Paths, target: String, onResult: (dl: Long?) -> Unit) {
        val id = target.removePrefix("app:")
        ask(paths, "size", id, "desktop-size", { text, name -> parseSize(text, name) }) { onResult(it?.takeIf { b -> b >= 0 }) }
    }

    private fun <T> ask(paths: Paths, verb: String, id: String, answer: String, parse: (String, String) -> T?, done: (T?) -> Unit) {
        asking.incrementAndGet()
        thread(name = "kestrel-app-$verb") {
            val name = "app:$id#${newToken()}"
            val f = File(paths.run, answer)
            var r: T? = null
            try {
                send(File(paths.run, "desktop-request"), "v2 $verb app:$id ${name.substringAfter('#')}")
                val end = android.os.SystemClock.uptimeMillis() + ANSWER_WAIT_MS
                while (r == null && android.os.SystemClock.uptimeMillis() < end) {
                    val text = try { f.readText() } catch (_: Exception) { "" }
                    r = parse(text, name)
                    if (r == null) Thread.sleep(300)
                }
            } catch (_: ErrnoException) {} finally { asking.decrementAndGet() }
            try { CatalogCheck.tryApply() } catch (_: Exception) {}
            done(r)
        }
    }

    private const val ANSWER_WAIT_MS = 60_000L

    /** Writes one request line; throws [ErrnoException] (ENXIO: no reader yet). */
    private fun send(fifo: File, request: String) {
        // the FIFO's reader is kestrel-desktopd; without one, opening it fails at once (ENXIO)
        // instead of blocking, so a session still starting is "not ready", not a hung thread
        val fd = Os.open(fifo.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0)
        try { val b = "$request\n".toByteArray(); Os.write(fd, b, 0, b.size) } finally { Os.close(fd) }
    }

    /** The inode of [f], -1 when it is not there: the installer replaces the status file with a new file on every write. */
    private fun inodeOf(f: File): Long = try { Os.stat(f.path).st_ino } catch (_: ErrnoException) { -1L }

    /**
     * [d] may be an "-apps" variant: its desktop's packages are installed, and [d] is reported. [pkg] is the request's target, with `#TOKEN`
     * for an app's. [attach]: an operation somebody else started, followed without a request. The status file is never deleted: only a
     * file with another inode than before the request counts as an answer, and a `running` line of another target is the installer being busy.
     */
    private fun run(app: Context, paths: Paths, system: String, d: String, pkg: String, gen: Int, reachWaitMs: Long, op: String, attach: Boolean): Result {
        val target = targetOf(pkg)
        val isApp = isAppTarget(pkg)
        fun failed(reason: String, done: Long, outcome: Outcome) = Result(State.Failed(d, reason, done, system, target), outcome)
        val st = File(paths.run, "desktop-status")
        // what the file was before the request: a line counts as an answer when the file changed (another inode, another time or other text:
        // ext4 hands inodes out again, so the inode alone can repeat)
        fun readStatus() = try { st.readText().trim() } catch (_: Exception) { "" }
        val ino0 = inodeOf(st)
        val mtime0 = st.lastModified()
        val text0 = readStatus()
        val request = if (isApp) "v2 $op $target ${pkg.substringAfter('#')}" else "v2 install $pkg"
        val fifo = File(paths.run, "desktop-request")
        if (!attach) {
            var sent = false
            // Linux's installer opens the request pipe once its services run; a start that repairs
            // packages first (an unclean stop) takes minutes before that
            val reachUntil = System.currentTimeMillis() + reachWaitMs
            while (true) {
                if (!alive(gen, system)) return failed("Linux stopped before the install started", 0, Outcome.INTERRUPTED)
                try {
                    send(fifo, request)
                    sent = true
                    break
                } catch (e: ErrnoException) {
                    if (e.errno != OsConstants.ENXIO && e.errno != OsConstants.ENOENT) return failed(e.message ?: "cannot reach Linux", 0, Outcome.UNREACHABLE)
                }
                if (System.currentTimeMillis() > reachUntil) break
                Thread.sleep(500)
            }
            if (!sent) return failed("Linux is not running or still starting; open Kestrel and try again", 0, Outcome.UNREACHABLE)
        }
        var last = ""
        val began = System.currentTimeMillis()
        var lastChange = began
        var seen = attach
        var fresh = attach // an adopted operation reads the file as it is
        var done = 0L
        var cur = op
        while (true) {
            Thread.sleep(if (seen) 700 else 250)
            if (!alive(gen, system)) return failed("Linux stopped during the install", done, Outcome.INTERRUPTED)
            val raw = readStatus()
            if (!fresh && (inodeOf(st).let { it != -1L && it != ino0 } || st.lastModified() != mtime0 || raw != text0)) fresh = true
            // an app's line names the request's token: it is ours whatever the file's history
            if (!fresh && isApp && parseStatus(raw, pkg) != null) fresh = true
            val line = if (fresh) raw else ""
            if (line != last) { last = line; lastChange = System.currentTimeMillis() }
            // an old guest refuses "v2 install" and writes nothing: ask in v1 instead
            if (!seen && !fresh && !isApp && System.currentTimeMillis() - began > V2_WAIT_MS) {
                try { send(fifo, "install $pkg"); activeV2 = false } catch (_: ErrnoException) {}
                seen = true
            }
            // every request about an app is answered: a guest that says nothing is not running its installer
            if (!seen && !fresh && isApp && System.currentTimeMillis() - began > APP_ANSWER_MS) return failed("Linux's installer did not answer.", 0, Outcome.UNREACHABLE)
            // apt can be quiet for a while (a big package unpacking), not for ten minutes
            if (System.currentTimeMillis() - lastChange > 10 * 60_000) return failed("no progress for ten minutes", done, Outcome.FAILED)
            parseAny(line)?.let { (other, l) ->
                if (other != pkg) {
                    // after our own lines, a line of another target means ours ended and its closing line was missed:
                    // the files say how it ended
                    if (seen) return resolveEnded(app, paths, system, d, pkg, cur, done)
                    // before them, a running line of another target is the installer being busy with that one (the done and
                    // failed lines of others are not ours)
                    if (l is Line.Progress) {
                        lastBusy = displayName(targetOf(other))
                        lastBusyAt = android.os.SystemClock.uptimeMillis()
                        return Result(State.Idle, Outcome.BUSY)
                    }
                }
            }
            when (val l = parseStatus(line, pkg)) {
                is Line.Progress -> {
                    seen = true; done = l.done; cur = opOf(l.phase, cur)
                    state = State.Running(d, l.phase, l.percent, l.done, l.total, l.text, system, activeV2, l.activity, cur)
                }
                Line.Done -> return Result(State.Done(d, system), Outcome.DONE)
                is Line.Failed -> return failed(l.reason, l.done, Outcome.FAILED)
                null -> {}
            }
        }
    }

    /**
     * [op]'s end result holds in [s] (an app's state read from its files). An install of a bundle entry that still reads Update did not
     * hold: the install of a listed bundle leaves its listed version.
     */
    internal fun opHolds(op: String, s: AppCatalog.State) = when (op) {
        "remove" -> s == AppCatalog.State.NOT_INSTALLED || s == AppCatalog.State.NOT_AVAILABLE
        "patch" -> s == AppCatalog.State.INSTALLED
        else -> s == AppCatalog.State.INSTALLED || s == AppCatalog.State.NEEDS_PATCH
    }

    /** [s] is a state of an installed app (a bundle with a newer one listed is installed). */
    fun isInstalled(s: AppCatalog.State?) = s == AppCatalog.State.INSTALLED || s == AppCatalog.State.NEEDS_PATCH || s == AppCatalog.State.UPDATE

    /**
     * The operation's own closing line was missed (another target's line came first). An app's files tell how it ended; a desktop's
     * present files do (`apps:full` cannot be told from files and counts as done: it was running and nothing failed).
     */
    private fun resolveEnded(app: Context, paths: Paths, system: String, d: String, pkg: String, op: String, done: Long): Result {
        val target = targetOf(pkg)
        if (pkg.startsWith("multi:")) {
            // the record, not the files, says how a several-apps operation ended
            val rec = readRecord(paths, system)?.takeIf { it.token == pkg.substringAfter('#') }
            return when (rec?.state) {
                "done" -> Result(State.Done(d, system), Outcome.DONE)
                "failed" -> Result(State.Failed(d, rec.all.ifBlank { "The apps could not be installed." }, done, system, target), Outcome.FAILED)
                "cancelled" -> Result(State.Failed(d, "Cancelled", done, system, target), Outcome.FAILED)
                else -> Result(State.Failed(d, NOT_REPORTED, done, system, target), Outcome.FAILED)
            }
        }
        val ok = try {
            if (isAppTarget(pkg)) {
                val cat = AppCatalog.forSystem(app, paths, system)
                val a = cat.find(target.removePrefix("app:"))
                val root = paths.rootfsOf(system)
                a != null && opHolds(op, AppCatalog.state(a, root, AppCatalog.distroOf(root, Systems.of(app).get(system)?.distro.orEmpty())))
            } else when (val base = target.substringBefore(':')) {
                "xfce", "plasma", "gnome", "touch" -> Compositor.desktopInstalled(app, system, base)
                else -> true
            }
        } catch (_: Exception) { false }
        return if (ok) Result(State.Done(d, system), Outcome.DONE)
        else Result(State.Failed(d, "Linux's installer did not report how it ended. Check the result and try again.", done, system, target), Outcome.FAILED)
    }

    // --- several apps: the record of an operation and its message

    /** One app's line in a [MultiRecord]: [status] is waiting, downloading, installing, installed, failed or none. */
    data class RecordApp(val id: String, val status: String, val sentence: String = "")

    /**
     * `$run/multi-record` as the installer wrote it: `v2 multi TOKEN STATE MODE`, then `app ID STATUS[ SENTENCE]` per app in request
     * order, and `all SENTENCE` for a failure of the whole selection. [state] is running, done, failed or cancelled; [mode] combined or single.
     */
    data class MultiRecord(val token: String, val state: String, val mode: String, val apps: List<RecordApp>, val all: String = "")

    private val RECORD_STATUS = setOf("waiting", "downloading", "installing", "installed", "failed", "none")
    private val RECORD_STATE = setOf("running", "done", "failed", "cancelled")

    /** The record's text as an object; null for anything malformed (no header, an unknown state or status, a stray line). */
    fun parseRecord(text: String): MultiRecord? {
        val lines = text.lines().filter { it.isNotBlank() }
        val h = lines.firstOrNull()?.split(" ") ?: return null
        if (h.size != 5 || h[0] != "v2" || h[1] != "multi" || h[2].isEmpty() || h[3] !in RECORD_STATE || h[4] !in setOf("combined", "single")) return null
        val apps = ArrayList<RecordApp>()
        var all = ""
        for (l in lines.drop(1)) {
            val p = l.split(" ", limit = 4)
            when (p[0]) {
                "app" -> {
                    if (p.size < 3 || !APP_ID.matches(p[1]) || p[2] !in RECORD_STATUS || apps.any { it.id == p[1] }) return null
                    apps.add(RecordApp(p[1], p[2], p.getOrNull(3).orEmpty().trim()))
                }
                "all" -> all = l.removePrefix("all").trim()
                else -> return null
            }
        }
        return MultiRecord(h[2], h[3], h[4], apps, all)
    }

    /** The record on disk for [system]'s running session ([system] null: whatever is there); null when absent, malformed or of another system. */
    fun readRecord(paths: Paths, system: String? = null): MultiRecord? {
        if (system != null && !(SessionService.sessionActive && Paths.running == system)) return null
        return try { parseRecord(File(paths.run, "multi-record").readText()) } catch (_: Exception) { null }
    }

    /** The one message after a selection that failed as a whole: what to say and which apps are left without a result. */
    data class MultiMessage(val token: String, val sentence: String, val ids: List<String>)

    /** What a finished record changes: the failed apps' sentences and the message (null for done and cancelled). */
    internal class Mapped(val failures: Map<String, State.Failed>, val message: MultiMessage?)

    /** The failures and the message of the finished record [r] in [system]; nothing is kept for the multi target itself. */
    internal fun mapRecord(r: MultiRecord, system: String): Mapped {
        val fails = r.apps.filter { it.status == "failed" }.associate { a ->
            "$system/${a.id}" to State.Failed("app:${a.id}", a.sentence.ifBlank { "The install did not finish." }, 0, system, "app:${a.id}")
        }
        val msg = if (r.state == "failed") MultiMessage(r.token, r.all.ifBlank { "The apps could not be installed." }, r.apps.filter { it.status == "none" }.map { it.id }) else null
        return Mapped(fails, msg)
    }

    /** The message for a failure Android or the installer reported without a usable record: [sentence] and the requested ids that [installed] says are not there. */
    internal fun failureMessage(token: String, sentence: String, requested: List<String>, installed: (String) -> Boolean): MultiMessage? {
        if (sentence == "Cancelled") return null
        return MultiMessage(token, sentence, requested.filter { !installed(it) })
    }

    /** A record whose message was dismissed ([stored]: the dismissed token) never shows it again. */
    internal fun showable(m: MultiMessage, stored: String?) = m.token != stored

    /** The sentence of an end whose closing line and record were both missed: nothing is known, so no message is made from it. */
    private const val NOT_REPORTED = "Linux's installer did not report how it ended. Check the result and try again."

    /** [fromRecord]: the message was made from the installer's record (it goes when the record is replaced by another operation's). */
    private class Held(val msg: MultiMessage, val gen: Int, val fromRecord: Boolean = false)
    private val held = java.util.concurrent.ConcurrentHashMap<String, Held>()
    /** Tokens of records applied in this process: a page opened later applies a record once ([syncRecord]). */
    private val applied: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    @Volatile private var appCtx: Context? = null

    /** The message of a failed several-apps install per system, while that system's session is the one that ended it. */
    val multiMessage: Map<String, MultiMessage>
        get() = held.entries.filter { alive(it.value.gen, it.key) }.associate { it.key to it.value.msg }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    private fun dismissedToken(ctx: Context, system: String) = try { prefs(ctx).getString("multi-dismissed/$system", null) } catch (_: Exception) { null }

    /** Clears [system]'s message and remembers its token: that record never shows its message again. */
    fun dismissMessage(ctx: Context, system: String) {
        val m = held.remove(system)?.msg ?: return
        try { prefs(ctx).edit().putString("multi-dismissed/$system", m.token).apply() } catch (_: Exception) {}
    }

    private fun setMessage(ctx: Context, system: String, m: MultiMessage?, gen: Int, fromRecord: Boolean = false) {
        if (m == null || !showable(m, dismissedToken(ctx, system))) return
        held[system] = Held(m, gen, fromRecord)
    }

    /** Puts a finished record's failures into [appFails] and its message into [held]. */
    private fun applyRecord(ctx: Context, system: String, r: MultiRecord, gen: Int) {
        applied.add(r.token)
        val m = mapRecord(r, system)
        for ((k, f) in m.failures) appFails[k] = f
        setMessage(ctx, system, m.message, gen, true)
    }

    /**
     * The end of a several-apps operation: the record says what each app did (failed ones go to their rows, a failed selection to the one
     * message). A record that is missing or of another token (another client started something meanwhile) says nothing: the rows show what
     * the files say. A failure with no usable record (the installer did not answer, no progress, Linux not reachable, the answered refusal)
     * becomes the message with the requested apps that are not installed. Linux stopping and a cancel leave no message. Always Idle.
     */
    private fun endMulti(app: Context, paths: Paths, system: String, pkg: String, gen: Int, st: State, outcome: Outcome): State {
        val token = pkg.substringAfter('#')
        if (outcome == Outcome.INTERRUPTED) return State.Idle
        val rec = readRecord(paths, system)?.takeIf { it.token == token && it.state != "running" }
        if (rec != null) { applyRecord(app, system, rec, gen); return State.Idle }
        val failed = st as? State.Failed
        // the end was found by neither the closing line nor a matching record: nothing is known, no message
        if (failed != null && failed.reason == NOT_REPORTED) return State.Idle
        if (failed != null && (outcome == Outcome.FAILED || outcome == Outcome.UNREACHABLE)) {
            val ids = multiIds(pkg)
            val installed = try {
                val cat = AppCatalog.forSystem(app, paths, system)
                val root = paths.rootfsOf(system)
                val distro = AppCatalog.distroOf(root, Systems.of(app).get(system)?.distro.orEmpty())
                val ok = { id: String -> cat.find(id)?.let { AppCatalog.state(it, root, distro) }.let { isInstalled(it) } }
                ok
            } catch (_: Exception) { { _: String -> false } }
            applied.add(token)
            setMessage(app, system, failureMessage(token, failed.reason, ids, installed), gen)
        }
        return State.Idle
    }

    /**
     * Applies the finished record of an operation nobody here followed (the person opened the page after it ended): when nothing
     * is followed, [system]'s session runs, and the record is done or failed with a token not applied in this process. Also drops a
     * message whose session is over.
     */
    fun syncRecord(ctx: Context, paths: Paths, system: String) {
        appCtx = ctx.applicationContext
        if (!(SessionService.sessionActive && Paths.running == system)) { held.remove(system); return }
        val rec = readRecord(paths, system)
        // a message made from a record goes when another operation has replaced that record
        held[system]?.let { if (it.fromRecord && rec?.token != it.msg.token) held.remove(system) }
        if (state != State.Idle) return
        if (rec == null) return
        // a cancelled record still says which apps failed on their own (it makes no message)
        if (rec.state != "done" && rec.state != "failed" && rec.state != "cancelled") return
        if (rec.token in applied) return
        applyRecord(ctx, system, rec, SessionService.startCount)
    }

    /** Whether the running installer takes several apps at once: YES (its caps file says so), OLD (it runs but is an older one: restart Linux) or UNKNOWN (Linux still starting). */
    enum class Support { YES, OLD, UNKNOWN }

    fun multiSupport(paths: Paths, system: String): Support {
        if (!(SessionService.sessionActive && Paths.running == system)) return Support.UNKNOWN
        val caps = try { File(paths.run, "desktop-caps").readLines().any { it.trim() == "v2 multi" } } catch (_: Exception) { false }
        if (caps) return Support.YES
        // the installer runs when its request pipe has a reader: the same open as a request's, closed without writing
        return try {
            Os.close(Os.open(File(paths.run, "desktop-request").path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0))
            Support.OLD
        } catch (_: ErrnoException) { Support.UNKNOWN }
    }

    // --- bundle entries (an entry that is one Kestrel download, such as Windows apps)

    /** Whether the running installer of [system] handles bundle entries (its caps file has the line `v2 bundle`). */
    fun bundleSupport(paths: Paths, system: String): Boolean {
        if (!(SessionService.sessionActive && Paths.running == system)) return false
        return try { File(paths.run, "desktop-caps").readLines().any { it.trim() == "v2 bundle" } } catch (_: Exception) { false }
    }

    /** The number of open Windows programs in the answer `v2 state windows#TOKEN N` to the request with [token]; null for any other line. */
    fun parseWindowsOpen(text: String, token: String): Int? {
        val t = text.trim().split(" ").filter { it.isNotEmpty() }
        if (t.size != 4 || t[0] != "v2" || t[1] != "state" || t[2] != "windows#$token") return null
        return t[3].takeIf { s -> s.isNotEmpty() && s.all { it in '0'..'9' } && s.length <= 6 }?.toIntOrNull()
    }

    /**
     * The question before Remove or Update of a bundle while [n] (above 0) Windows programs are open; [n] null: the count is not known
     * (the installer did not answer), so some may be.
     */
    fun windowsQuestion(n: Int?): String = when (n) {
        null -> "Windows programs may be open. Stop them and continue?"
        1 -> "1 Windows program is open. Stop it and continue?"
        else -> "$n Windows programs are open. Stop them and continue?"
    }

    /** A bundle's download on its row's line, " · 90 MB download", with no line break inside it (only before the dot). */
    fun downloadPart(size: String): String = " \u00b7\u00a0" + size.replace(' ', '\u00a0') + "\u00a0download"

    /**
     * The short line a row that cannot be ticked shows in Select mode (Select mode installs apps that are not installed; an
     * update or a patch is its own action, one app at a time); [distroName] names the system for an app it does not offer. A
     * [bundle] (one Kestrel download, such as Windows apps) is never part of a selection: not installed, it says so.
     */
    fun selectReason(state: AppCatalog.State, distroName: String, bundle: Boolean = false): String = when (state) {
        AppCatalog.State.NOT_INSTALLED -> if (bundle) "Install separately" else ""
        AppCatalog.State.INSTALLED -> "Installed"
        AppCatalog.State.UPDATE -> "Update separately"
        AppCatalog.State.NEEDS_PATCH -> "Patch separately"
        AppCatalog.State.NOT_AVAILABLE -> "Not on $distroName"
    }

    /**
     * The buttons of a bundle entry's row that is installed, in order: Update (only when a newer bundle is listed), Open (only when
     * [canOpen]: this system runs and its installer knows bundles), Remove. Empty for the other states (their row keeps its one button).
     */
    fun bundleButtons(state: AppCatalog.State, canOpen: Boolean): List<String> = when (state) {
        AppCatalog.State.UPDATE -> listOfNotNull("Update", "Open".takeIf { canOpen }, "Remove")
        AppCatalog.State.INSTALLED -> listOfNotNull("Open".takeIf { canOpen }, "Remove")
        else -> emptyList()
    }

    /**
     * How many Windows programs are open in the running Linux (`v2 status windows TOKEN`): [onResult] runs on a worker thread within
     * [timeoutMs], with null when the installer did not answer. The answer is the status line naming `windows#TOKEN`; any other
     * line (another request's, an older installer's) is not it.
     */
    fun windowsOpen(paths: Paths, timeoutMs: Long = 10_000L, onResult: (Int?) -> Unit) {
        asking.incrementAndGet()
        thread(name = "kestrel-windows-open") {
            val st = File(paths.run, "desktop-status")
            val token = newToken()
            var r: Int? = null
            try {
                send(File(paths.run, "desktop-request"), "v2 status windows $token")
                val end = android.os.SystemClock.uptimeMillis() + timeoutMs
                while (r == null && android.os.SystemClock.uptimeMillis() < end) {
                    r = parseWindowsOpen(try { st.readText() } catch (_: Exception) { "" }, token)
                    if (r == null) Thread.sleep(200)
                }
            } catch (_: ErrnoException) {} finally { asking.decrementAndGet() }
            onResult(r)
        }
    }

    /** How long Settings waits for Linux's installer to answer; a first-start install waits for a start that repairs packages first. */
    private const val REACH_WAIT_MS = 10_000L
    private const val PENDING_REACH_WAIT_MS = 15 * 60_000L

    private const val V2_WAIT_MS = 6_000L
    /** How long an app request may wait for any answer (the terminal command waits the same). */
    private const val APP_ANSWER_MS = 30_000L
    /** A status file written within this long ago is of an operation that runs (the installer rewrites it every second). */
    private const val ADOPT_FRESH_MS = 15_000L
}
