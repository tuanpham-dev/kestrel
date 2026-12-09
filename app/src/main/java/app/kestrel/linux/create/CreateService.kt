package app.kestrel.linux.create

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import app.kestrel.linux.home.HomeActivity
import app.kestrel.linux.install.Installer
import app.kestrel.linux.packs.PackState
import app.kestrel.linux.packs.Packs
import app.kestrel.linux.session.CatalogStore
import app.kestrel.linux.session.GuestTools
import app.kestrel.linux.session.InstallFailure
import app.kestrel.linux.session.Maintenance
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.RootMode
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.session.Supervisor
import app.kestrel.linux.ui.DesktopInstall
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme
import app.kestrel.linux.session.SystemInfo
import app.kestrel.linux.session.Systems
import java.io.File
import java.nio.CharBuffer
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Creating a system in a foreground service of its own, so it goes
 * on when the person leaves Kestrel and when Linux is stopped, started or switched. One creation
 * runs at a time. It runs [Installer.install] to the system's ID (download, signature and checksums,
 * unpack), then Set up: `kestrel-account` in the new root, offline through the launcher with the
 * guest tools bound read-only as in a session; the desktop file and the pending installs; root mode.
 * Its progress is persisted in the system's metadata (`create`), which is where Home and
 * [CreatingActivity] read it, and a creation with no live service shows Interrupted.
 *
 * A partial wake lock is held while it works. The password stays in [PasswordHolder] and goes to
 * `kestrel-account` on its standard input.
 */
class CreateService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra("id")
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(SessionService.CHANNEL, getString(app.kestrel.linux.R.string.session_channel), NotificationManager.IMPORTANCE_LOW))
        startForeground(NOTIFICATION, progressNotification(if (intent?.getBooleanExtra("finish", false) == true) "Installing the desktop…" else "Creating a Linux system…", 0, 0), ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (id == null || runningId != id) { stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(startId); return START_NOT_STICKY }
        val lock = (getSystemService(PowerManager::class.java)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kestrel:create").apply {
            setReferenceCounted(false); acquire(WAKE_MAX_MS)
        }
        thread(name = "kestrel-create") {
            var ok = false
            try { ok = Creation(this, id) { text, done, total -> notifyProgress(text, done, total) }.run() }
            catch (e: Throwable) {
                Log.e(TAG, "creation crashed", e)
                // the reason is kept, so the card and the Creating screen say what happened (Try again resumes)
                val why = "Kestrel hit an error: ${e.message ?: e.javaClass.simpleName}"
                try {
                    Systems.of(this).update(id) {
                        // while Finish install runs there is no creation any more: the failure goes where Try again looks
                        if (it.create != null) it.copy(create = it.create.copy(error = why)) else it.copy(installFailure = InstallFailure(Systems.finishTarget(Paths(this).rootfsOf(id), it.apps), why))
                    }
                } catch (_: Exception) {}
                SessionService.headless = null
            }
            finally {
                if (ok) PasswordHolder.wipe(id)
                if (lock.isHeld) lock.release()
                synchronized(LOCK) { if (runningId == id) runningId = null; live = null; cancelled.remove(id) }
                // a catalog that waited for the creation may be switched in now
                app.kestrel.linux.session.CatalogCheck.tryApply()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
                if (ok) postDone(id)
            }
        }
        // never brought back by Android after a kill: the work died with the process (Interrupted)
        return START_NOT_STICKY
    }

    private fun progressNotification(text: String, done: Long, total: Long): Notification =
        Notification.Builder(this, SessionService.CHANNEL)
            .setContentTitle(getString(app.kestrel.linux.R.string.app_name))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent(this, runningId))
            .apply { if (total > 0) setProgress(1000, (done * 1000 / total).toInt().coerceIn(0, 1000), false) else setProgress(0, 0, true) }
            .build()

    private var lastNotified = 0L
    private fun notifyProgress(text: String, done: Long, total: Long) {
        val now = System.currentTimeMillis()
        if (now - lastNotified < 1000) return
        lastNotified = now
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION, progressNotification(text, done, total))
    }

    private fun postDone(id: String) {
        val info = Systems.of(this).load(id)
        // cancelled, or removed meanwhile: nothing to announce
        if (info == null || info.create != null) return
        val unfinished = Systems.of(this).unfinished(info)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL_DONE, "Linux system ready", NotificationManager.IMPORTANCE_DEFAULT))
        nm.notify(NOTIFICATION_DONE, Notification.Builder(this, CHANNEL_DONE)
            .setContentTitle(if (unfinished) "${info.name} needs Finish install" else "${info.name} is ready")
            .setContentText(if (unfinished) "Its desktop is not installed yet. Open Kestrel and tap Finish install." else "Open Kestrel to start it.")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setAutoCancel(true)
            .setContentIntent(openIntent(this, null))
            .build())
    }

    companion object {
        const val TAG = "kestrel-create"
        const val NOTIFICATION = 4
        const val NOTIFICATION_DONE = 5
        private const val CHANNEL_DONE = "create-done"
        private const val WAKE_MAX_MS = 3L * 60 * 60 * 1000
        private val LOCK = Any()

        /** The system this process is creating now, or null: after a process kill it is null, which is what makes an unfinished creation Interrupted. */
        @Volatile private var runningId: String? = null
        private val cancelled = HashSet<String>()

        /** What a running creation is doing, for [CreatingActivity] (finer than the metadata, which is saved once a second). */
        class Live(val id: String, val stage: String, val done: Long, val total: Long, val perSec: Double, val note: String = "")
        @Volatile var live: Live? = null
            internal set

        fun isRunning(id: String) = runningId == id

        /** A creation is running now (cheap: no file is read). */
        fun anyRunning() = runningId != null

        /** The system being created right now, for the message that says which one runs. */
        fun runningSystem(ctx: Context): SystemInfo? = runningId?.let { Systems.of(ctx).load(it) }

        internal fun wasCancelled(id: String) = synchronized(LOCK) { id in cancelled }

        /** An unfinished creation nobody is running (the process was ended meanwhile): shown as Interrupted. */
        fun interrupted(info: SystemInfo) = info.create != null && info.create.error == null && !isRunning(info.id)

        private fun openIntent(ctx: Context, id: String?): PendingIntent {
            val i = if (id != null) Intent(ctx, CreatingActivity::class.java).putExtra("id", id) else Intent(ctx, HomeActivity::class.java)
            return PendingIntent.getActivity(ctx, 0, i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        }

        /** What [start] did: started, another creation runs, or Android refused (with the reason in words). */
        sealed class Start {
            object Ok : Start()
            object Busy : Start()
            class Failed(val why: String) : Start()
        }

        /**
         * Starts creating system [id] (its choices are in its metadata and its password in [PasswordHolder]),
         * or resumes it. [Start.Busy] when another creation runs: nothing starts.
         */
        fun start(ctx: Context, id: String, finish: Boolean = false): Start {
            val app = ctx.applicationContext
            synchronized(LOCK) {
                if (runningId != null) return Start.Busy
                runningId = id
                cancelled.remove(id)
            }
            // a backup or restore has the systems (its stop would sweep the creation's session): checked after this creation is marked, as Maintenance.run checks after its flag
            if (Maintenance.active) {
                synchronized(LOCK) { runningId = null }
                return Start.Failed("A backup or restore is running. Try again when it has finished.")
            }
            live = null
            try { app.startForegroundService(Intent(app, CreateService::class.java).putExtra("id", id).putExtra("finish", finish)) }
            catch (e: Exception) {
                Log.e(TAG, "cannot start the service", e)
                synchronized(LOCK) { runningId = null }
                return Start.Failed("Android did not let Kestrel start the creation: ${e.message ?: e.javaClass.simpleName}")
            }
            return Start.Ok
        }

        /**
         * Try again: runs the creation again from where it stopped; the failure stays on record until the work
         * has really started (the service clears it). [password] is the one asked for again.
         */
        fun retry(ctx: Context, id: String, password: CharArray? = null): Start {
            if (runningId != null && runningId != id) return Start.Busy
            if (password != null) PasswordHolder.put(id, password)
            return start(ctx, id).also { if (it !is Start.Ok && password != null) PasswordHolder.wipe(id) }
        }

        /**
         * Finish install for a system whose Set up is done and whose desktop is not installed: starts it without
         * a desktop window and installs the chosen desktop and apps, step 5 of Creating. Holds the creation slot
         *. Callers with a screen use [askFinish], which first deals with a running system.
         */
        fun finish(ctx: Context, id: String): Start = start(ctx, id, finish = true)

        /**
         * What the Install the desktop step shows for [id]: the sentence and the bar's position (0 to 1000, -1 when
         * there is none yet). Read from the install itself ([DesktopInstall.state]); before it reports, from what the
         * service says it is doing (starting Linux without a desktop).
         */
        fun installProgress(id: String): Pair<String, Int> {
            val s = DesktopInstall.state as? DesktopInstall.State.Running
            if (s != null && s.system == id) {
                val what = if (s.phase == DesktopInstall.PHASE_DOWNLOAD) "Downloading the packages" else "Installing the packages"
                return if (s.total > 0) "$what: ${s.done / 1_000_000} of ${s.total / 1_000_000} MB" to (s.done * 1000 / s.total).toInt().coerceIn(0, 1000)
                else "$what: ${s.percent}%" to s.percent * 10
            }
            return (live?.takeIf { it.id == id }?.note?.ifEmpty { null } ?: "Starting Linux without a desktop") to -1
        }

        /**
         * The Finish install button (Home's card, Creating): starts it, first asking to stop a running system, which
         * would otherwise hold the session and the install slot (the stop goes through [DesktopInstall.guardStop]
         * when a desktop install is running in it). A session of this system itself is used as it is. [after] runs on
         * the main thread once it has started.
         */
        fun askFinish(a: android.app.Activity, info: SystemInfo, after: () -> Unit) {
            val app = a.applicationContext
            val k = Kit(a, Theme.tokens(a))
            fun notice(title: String, body: String) = k.notice(title, body).show()
            runningSystem(app)?.let { r ->
                if (r.id != info.id) { notice("A system is being created", "“${r.name}” is being created. Finish install when it has finished."); return }
            }
            val go = {
                when (val r = finish(app, info.id)) {
                    Start.Ok -> after()
                    Start.Busy -> notice("A system is being created", "Another system is being created. Finish install when it has finished.")
                    is Start.Failed -> notice("Could not start", r.why)
                }
            }
            val on = if (SessionService.sessionActive) (SessionService.stateSystem ?: Paths.running) else ""
            if (on == "" || on == info.id) { go(); return }
            val runningName = on?.let { Systems.of(app).get(it)?.name } ?: "Linux"
            val stop = {
                thread(name = "kestrel-finish-stop") {
                    val stopped = SessionService.stopAndWait(app)
                    a.runOnUiThread { if (stopped) go() else notice("Linux did not stop", "Linux did not stop within 45 seconds. Try again.") }
                }
                Unit
            }
            if (DesktopInstall.running) { DesktopInstall.guardStop(a) { stop() }; return }
            k.confirm(
                "Stop $runningName?",
                "Finish install installs ${info.name}'s desktop in a session of its own, so $runningName stops first: its Linux apps close, so save your work in them.",
                "Stop $runningName and finish install", false,
            ) { stop() }.show()
        }

        /** The prefix of a failure that comes from a pack request: the rest is the sentence for the person. */
        const val PACK_ERROR = "pack:"
        fun isPackError(error: String?) = error?.startsWith(PACK_ERROR) == true

        /** A Set up failure of the user name (taken by another user or group of the system): the Creating screen offers another name. */
        const val NAME_TAKEN = "name-taken:"
        fun nameTaken(error: String?) = error?.startsWith(NAME_TAKEN) == true

        /**
         * Cancel: removes every file of the system. A creation that is running finishes its current
         * step first, then removes everything itself; otherwise the removal starts now.
         */
        fun cancel(ctx: Context, id: String) {
            val app = ctx.applicationContext
            PasswordHolder.wipe(id)
            synchronized(LOCK) { if (runningId == id) { cancelled.add(id); return } }
            thread(name = "kestrel-create-cancel") { removeAll(app, id) }
        }

        /**
         * A reason in words for what the installer or Set up reported.
         */
        fun reason(error: String): String {
            val e = error.lowercase()
            return when {
                isPackError(error) -> error.removePrefix(PACK_ERROR)
                nameTaken(error) -> "The user name “${error.removePrefix(NAME_TAKEN)}” is already used by this system. Choose another user name."
                "unable to resolve" in e || "failed to connect" in e || "unreachable" in e || "timed out" in e || "timeout" in e ||
                    "connection" in e || "software caused" in e || "econn" in e || "enetunreach" in e || "no address associated" in e ->
                    "The download stopped: no internet connection."
                "signature" in e -> "The image's signature does not match Kestrel's key, so nothing was unpacked."
                "damaged" in e || "checksum" in e -> "A downloaded part is damaged. It was deleted; trying again downloads it again."
                "not enough free space" in e -> "There is not enough free space. " + error.substringAfter(": ", error).replaceFirstChar { it.uppercase() }
                "http " in e -> "The image server did not give the file ($error)."
                else -> error
            }
        }

        /** Renames every tree of [id] to `*.dead` (at once, so a kill never leaves a half-deleted system), forgets its metadata, deletes in the background. */
        /** Whether a creation of a system other than [id] is on the pack [pack] (its image comes from it). */
        fun packUsedByOther(systems: List<SystemInfo>, id: String, pack: String): Boolean =
            systems.any { it.id != id && it.create?.entry?.let { e -> ImageIndex.packName(e) } == pack }

        /** The free bytes a pack's image needs: the unpacked system, and the pack's own bytes too unless it is on the device already. */
        fun spaceNeeded(size: Long, unpacked: Long, packOnDevice: Boolean): Long = if (packOnDevice) unpacked else size + unpacked

        fun removeAll(ctx: Context, id: String) {
            if (!Paths.validName(id)) return
            val paths = Paths(ctx)
            // an image from a pack: the request ends and what Google Play holds of it goes
            // (another creation that uses the same pack keeps its request)
            Systems.of(ctx).load(id)?.create?.entry?.let { ImageIndex.packName(it) }
                ?.takeIf { !packUsedByOther(Systems.of(ctx).list(), id, it) }?.let { Packs.get(ctx)?.cancel(it) }
            val trees = listOf(
                paths.rootfsOf(id), File(paths.files, "$id-new"), File(paths.files, "$id-old"), paths.stateOf(id),
                File(paths.files, "state-$id-new"), File(paths.files, "state-$id-old"), File(File(paths.files, "download"), id),
                File(File(paths.files, "systems"), id),
            )
            val dead = trees.filter { it.exists() }.map { t -> File(t.parentFile, "${t.name}.${System.nanoTime()}.dead").also { d -> t.renameTo(d) } }
            for (d in dead) Installer.removeTree(d)
        }
    }
}

/** A creation's steps, run on the service's thread. Returns true when the system is finished (or waits for Finish install). */
private class Creation(private val ctx: Context, private val id: String, private val note: (String, Long, Long) -> Unit) {
    private val paths = Paths(ctx)
    private val systems = Systems.of(ctx)
    private val samples = ArrayDeque<Pair<Long, Long>>()
    private var lastStage = ""

    private fun cancelled() = CreateService.wasCancelled(id)

    private companion object { const val START_WAIT_MS = 5 * 60_000L }

    /** Shows [stage] live (rate from the last few seconds) and in the notification. */
    private fun show(stage: String, done: Long, total: Long, text: String = "") {
        val now = System.currentTimeMillis()
        if (stage != lastStage) { samples.clear(); lastStage = stage }
        samples.addLast(now to done)
        while (samples.size > 1 && now - samples.first().first > 8000) samples.removeFirst()
        val first = samples.first()
        val rate = if (now > first.first) (done - first.second) * 1000.0 / (now - first.first) else 0.0
        CreateService.live = CreateService.Companion.Live(id, stage, done, total, rate.coerceAtLeast(0.0), text)
        note(when (stage) {
            "manifest" -> "Checking Kestrel's signature"
            "download", "verify" -> text.ifEmpty { "Downloading ${done / 1_000_000} of ${total / 1_000_000} MB" }
            "unpack" -> "Unpacking ${done / 1_000_000} of ${total / 1_000_000} MB"
            else -> text.ifEmpty { "Setting up" }
        }, done, total)
    }

    private fun fail(why: String): Boolean {
        Log.w(CreateService.TAG, "creating $id failed: $why")
        try { systems.update(id) { it.copy(create = it.create?.copy(error = why)) } } catch (_: Exception) {}
        return false
    }

    fun run(): Boolean {
        val info = systems.get(id) ?: return false
        // Set up is done (a Finish install, or Try again of one): only the desktop is left
        val cr = info.create ?: return if (systems.unfinished(info)) finishInstall() else true
        var failure: String? = null
        var badFiles = false
        // a root mode conversion cut short on an earlier try is finished before the app touches the system's files
        if (Paths.isSystem(paths.rootfsOf(id)) && RootMode.converting(ctx, id)) {
            show("setup", 0, 0, "Finishing the root mode conversion")
            try { if (RootMode.pendingToRoot(ctx, id)) RootMode.switch(ctx, paths, id, true) { text -> show("setup", 0, 0, text) } else RootMode.convert(ctx, paths, id, false) { text -> show("setup", 0, 0, text) } }
            catch (e: Exception) {
                // refused before anything changed: the system is finished in normal mode. A conversion cut short
                // is not a refusal: Try again finishes it first.
                if (RootMode.converting(ctx, id)) return fail("Root mode could not be set up: ${e.message}")
                Log.w(CreateService.TAG, "root mode refused for $id: $e")
                systems.update(id) { it.copy(rootRefused = true) }
            }
        }
        // the failure of the last try is on record until now: this try has really started
        systems.update(id) { it.copy(create = it.create?.copy(error = null)) }
        // an install cut short between its steps: the swap is finished or undone before anything else
        Installer.recover(paths, id)
        if (!Paths.isSystem(paths.rootfsOf(id))) {
            val pack = ImageIndex.packName(cr.entry)
            if (pack != null) {
                if (!fetchPack(pack, cr.entry)) { if (cancelled()) CreateService.removeAll(ctx, id); return false }
            }
            val isUrl = cr.entry.startsWith("https://") || pack != null
            val image = ImageIndex.Image(dir = cr.entry, distro = info.distro, label = info.name, size = 0, unpacked = 0, url = if (isUrl) cr.entry else "")
            Installer(ctx, paths, cancelled = ::cancelled) { p ->
                when (p.stage) {
                    Installer.Stage.FAILED -> if (p.message != "cancelled") { failure = p.message; badFiles = p.badFiles }
                    Installer.Stage.DONE -> {}
                    else -> show(p.stage.name.lowercase(), p.done, p.total)
                }
            }.install(cr.base, image, id, finish = false)
            // the image is unpacked (or refused as damaged): the pack's job is done, and a pack that failed its checks goes
            // so that Try again asks Google Play for a fresh one
            if (pack != null) {
                if (failure == null || badFiles) Packs.get(ctx)?.remove(pack)
            }
            if (cancelled()) { CreateService.removeAll(ctx, id); return false }
            failure?.let { return false } // the installer wrote the reason into the metadata
        } else {
            systems.update(id) { it.copy(create = it.create?.copy(stage = "setup", done = 0, total = 0, error = null)) }
        }
        if (cancelled()) { CreateService.removeAll(ctx, id); return false }
        // Set up ends the creation's record: whether the image said it is complete is read first
        val complete = (systems.get(id)?.create ?: cr).complete
        val ok = setup(systems.get(id)?.create ?: cr)
        if (cancelled()) { CreateService.removeAll(ctx, id); return false }
        if (!ok) return false
        // step 5, straight after Set up when no other system runs; otherwise the system waits, unfinished, for Finish install
        // an image whose signed manifest says it holds its desktop and apps (and the Touch shell's libraries when the shell is on) has nothing to install
        val now = systems.get(id)
        val nothingLeft = complete && now != null && !systems.unfinished(now) && !(now.shell && !app.kestrel.linux.Compositor.desktopInstalled(ctx, id, "touch"))
        return if (SessionService.sessionActive || nothingLeft) true else finishInstall()
    }

    /**
     * Gets the pack [pack] (the image [entry] is in it) from Google Play and waits for it: the free space first, then the
     * request, its progress in the creation's progress and notification. False when it did not arrive: a failure is on
     * record (the Creating screen's Try again asks again), or the person cancelled.
     */
    private fun fetchPack(pack: String, entry: String): Boolean {
        val packs = Packs.get(ctx) ?: return failPack(PackState.PlayUnavailable)
        // the space the pack and the unpacked system need, before anything is requested (the sizes are the list's)
        packs.images().firstOrNull { it.ref == entry }?.let { im ->
            val needed = CreateService.spaceNeeded(im.size, im.unpacked, packs.folder(pack) != null)
            val free = android.os.StatFs(paths.files.path).availableBytes
            if (free < needed) return failPack(PackState.NotEnoughSpace(needed, free))
        }
        show("download", 0, 0, "Asking Google Play")
        val states = java.util.concurrent.LinkedBlockingQueue<PackState>()
        packs.fetch(pack) { states.put(it) }
        while (true) {
            if (cancelled()) { packs.cancel(pack); return false }
            val s = states.poll(300, TimeUnit.MILLISECONDS) ?: continue
            when (s) {
                is PackState.Progress -> show("download", s.done, s.total)
                PackState.WaitingForWifi, PackState.NeedsForeground -> show("download", 0, 0, s.text())
                is PackState.Ready -> return true
                // not the person's cancel (that one ends in the loop's check above): a failure with a way on
                PackState.Cancelled -> return if (cancelled()) false else failPack(PackState.NoConnection("The download was cancelled. Try again."))
                else -> return failPack(s)
            }
        }
    }

    private fun failPack(s: PackState): Boolean = fail(CreateService.PACK_ERROR + s.text())

    /** Fails step 5: the reason stays on the system (Creating's Try again, the card's Finish install), the system stays unfinished. */
    private fun failInstall(why: String, desktop: String? = null, done: Long = 0): Boolean {
        Log.w(CreateService.TAG, "finishing $id failed: $why")
        try { systems.update(id) { it.copy(installFailure = InstallFailure(desktop ?: Systems.finishTarget(paths.rootfsOf(id), it.apps), why, done)) } } catch (_: Exception) {}
        return false
    }

    /**
     * Step 5, Install the desktop: Linux starts without a desktop window (a session of its own, headless: the
     * notification and the launcher open Creating, not the desktop), the desktop and the apps chosen are installed
     * by kestrel-desktopd, and the session ends again. When this system's own session runs already (Finish install
     * from the "No desktop is installed" screen) it is used, and restarted after a good install so the new desktop
     * starts. A failure or a cancel leaves the system unfinished; what was downloaded is kept, so Try again resumes.
     */
    private fun finishInstall(): Boolean {
        var startedAt = SessionService.startCount
        val own = SessionService.sessionActive && (SessionService.stateSystem ?: Paths.running) == id
        if (SessionService.sessionActive && !own) return true // another system runs: Creating ends at Finish install
        DesktopInstall.clearFailure(ctx, id)
        show("install", 0, 0, "Starting Linux without a desktop")
        if (!own) {
            if (!paths.select(id)) return failInstall("The system cannot be started: its files are missing.")
            SessionService.headless = id
            SessionService.clearFailed() // a Failed state of an earlier start is not this start's
            startedAt = SessionService.startCount
            SessionService.start(ctx)
        }
        try {
            // until Linux runs (a start that repairs packages first takes minutes)
            val began = System.currentTimeMillis()
            while (true) {
                if (cancelled()) return false
                // the state is ignored until this start has landed in the service (startCount moved on)
                val landed = own || SessionService.startCount > startedAt
                val st = SessionService.state
                val on = landed && SessionService.stateSystem == id
                if (on && st is Supervisor.State.Running) break
                if (on && st is Supervisor.State.Failed) return failInstall("Linux did not start: ${st.reason}")
                val waited = System.currentTimeMillis() - began
                // the service refused (a backup runs, a root mode switch is half done) or never answered
                if (!landed && waited > 20_000 || landed && !SessionService.sessionActive && waited > 20_000) return failInstall("Linux could not be started now. Check Home for the reason, then try again.")
                if (waited > START_WAIT_MS) return failInstall("Linux did not start in time.")
                Thread.sleep(400)
            }
            val gen = SessionService.startCount
            val r = DesktopInstall.runFinish(ctx, paths, id, gen) { s ->
                val (text, pm) = CreateService.installProgress(id)
                show("install", pm.coerceAtLeast(0).toLong(), 1000, text)
            }
            return when (r) {
                is DesktopInstall.Finished.Ok -> {
                    systems.update(id) { it.copy(installFailure = null) }
                    if (own) restartSession()
                    true
                }
                // the person cancelled: the system stays unfinished, nothing is shown as failed
                DesktopInstall.Finished.Cancelled -> false
                is DesktopInstall.Finished.Failed -> failInstall(r.reason, r.desktop, r.done)
            }
        } finally {
            if (!own) {
                // the start may still be on its way to the service (an early return above): let it land, so its stop is not missed
                val until = System.currentTimeMillis() + 20_000
                while (SessionService.startCount <= startedAt && System.currentTimeMillis() < until) Thread.sleep(100)
                SessionService.stopAndWait(ctx)
                SessionService.headless = null
            }
        }
    }

    /** The session of this system ends and starts again, so a desktop installed meanwhile starts. */
    private fun restartSession() {
        if (!SessionService.stopAndWait(ctx)) return
        SessionService.start(ctx)
    }

    private fun setup(cr: app.kestrel.linux.session.Creating): Boolean {
        val root = paths.rootfsOf(id); val state = paths.stateOf(id)
        show("setup", 0, 0, "Setting up the account")
        val tools = try { GuestTools(ctx, paths).ensure() } catch (e: Exception) { return fail("Kestrel's guest tools could not be unpacked: ${e.message}") }
        // 1. the account (kestrel-account is the only writer of the user, the password and the sudo rule)
        val done = File(root, "etc/kestrel/account-done")
        val accountDone = try { done.isFile && done.readText().trim() == cr.user } catch (_: Exception) { false }
        if (!accountDone) {
            val pw = PasswordHolder.get(id)
            if (cr.passwordSet && pw == null) return fail("The password was not kept when Kestrel was ended: Try again asks for it again.")
            val (code, out) = runGuest(tools, listOf("${Supervisor.TOOLS_MOUNT}/bin/kestrel-account", cr.user), pw)
            if (code == 3) return fail(CreateService.NAME_TAKEN + cr.user)
            if (code != 0) return fail("Setting up the account failed (exit $code): ${out.trim().lines().takeLast(3).joinToString(" ")}")
            // the password has done its work: it is gone from memory now, whatever follows
            PasswordHolder.wipe(id)
        }
        if (cancelled()) return false
        // 2. the desktop chosen: the image has none, so the system is unfinished until Finish install (step 5)
        // has installed it. Its name is what the file says, and what makes the system unfinished (derived).
        show("setup", 0, 0, "Choosing the desktop")
        val chosen = cr.desktop.takeIf { it == "xfce" || it == "plasma" || it == "gnome" } ?: "xfce"
        try { File(root, "etc/kestrel/desktop").writeText("$chosen\n") } catch (e: Exception) { return fail("The desktop could not be set: ${e.message}") }
        // 3. root mode: the wizard asked Android for root, and recorded whether it was granted
        if (cr.root && !RootMode.enabled(ctx, id)) {
            show("setup", 0, 0, "Converting the system to root mode")
            try { RootMode.switch(ctx, paths, id, true) { text -> show("setup", 0, 0, text) } }
            catch (e: Exception) { return fail("Root mode could not be set up: ${e.message}") }
        }
        systems.update(id) { it.copy(create = it.create?.copy(setupDone = true)) }
        // the system exists from here on: Set up is done, `create` goes, the app set stays in the metadata, and it
        // becomes the active system unless another one runs (it is selected when its session starts then)
        systems.update(id) { it.copy(pendingDesktop = null, pendingShell = false, apps = cr.apps, create = null) }
        if (!SessionService.sessionActive) paths.select(id)
        return true
    }

    /** Runs [guest] in the new root (not running, offline); the password, if any, goes on its standard input only. Returns its exit code and output. */
    private fun runGuest(tools: File, guest: List<String>, password: CharArray?): Pair<Int, String> {
        val root = paths.rootfsOf(id)
        // the catalog folder the guest's share/apps link leads to (a failure is logged; the creation then sees the built-in catalog)
        val catalog = File(paths.files, "catalog")
        // the catalog folder this run sees is held until the guest process is gone (a prune or a switch must not take it away)
        val store = CatalogStore.of(ctx, paths)
        val holder = Any()
        try {
            val prepared = store.prepareAndUse(holder, tools)
            return runGuestHeld(root, tools, guest, password, catalog.takeIf { prepared != CatalogStore.Prepared.Unsafe })
        } finally { store.release(holder) }
    }

    private fun runGuestHeld(root: File, tools: File, guest: List<String>, password: CharArray?, catalog: File?): Pair<Int, String> {
        val pb = ProcessBuilder(Supervisor.offlineCommand(paths, root, paths.stateOf(id), tools, catalog, guest)).redirectErrorStream(true).directory(paths.files)
        Supervisor.launcherEnvironment(pb, paths)
        val p = pb.start()
        val reader = StringBuilder()
        val t = thread(name = "kestrel-create-out") { p.inputStream.bufferedReader().forEachLine { if (reader.length < 4000) reader.append(it).append('\n') } }
        try {
            p.outputStream.use { o ->
                if (password != null) {
                    val b = Charsets.UTF_8.encode(CharBuffer.wrap(password))
                    val bytes = ByteArray(b.remaining()).also { b.get(it) }
                    try { o.write(bytes); o.write('\n'.code) } finally { bytes.fill(0); if (b.hasArray()) b.array().fill(0) }
                } else if (guest.firstOrNull()?.endsWith("kestrel-account") == true) o.write('\n'.code)
            }
        } catch (_: java.io.IOException) { /* the program did not read its input */ }
        if (!p.waitFor(10, TimeUnit.MINUTES)) { p.destroyForcibly(); t.join(1000); return -1 to "timed out\n$reader" }
        t.join(2000)
        return p.exitValue() to reader.toString()
    }
}

/**
 * The new account's password between the wizard and Set up: in this process only, as a
 * [CharArray] per system ID. Never in an Intent, a log or a file. [wipe] zero-fills it.
 */
object PasswordHolder {
    private val held = HashMap<String, CharArray>()

    @Synchronized fun put(id: String, password: CharArray) { held.put(id, password)?.fill('\u0000') }

    /** The held password (the caller wipes it with [wipe] after use), or null. */
    @Synchronized fun get(id: String): CharArray? = held[id]

    @Synchronized fun wipe(id: String) { held.remove(id)?.fill('\u0000') }
}
