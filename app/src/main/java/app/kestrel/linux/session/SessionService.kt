package app.kestrel.linux.session

import app.kestrel.linux.BuildConfig
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import app.kestrel.linux.Compositor
import app.kestrel.linux.R
import app.kestrel.linux.desktop.DesktopActivity
import app.kestrel.linux.ext.PcShare
import app.kestrel.linux.net.DnsProxy
import java.io.File
import kotlin.concurrent.thread

/**
 * Foreground service that owns the Linux session: the compositor (in this process) and the guest
 * started by [Supervisor]. It outlives the desktop Activity, which only lends it a surface.
 */
class SessionService : Service() {
    private lateinit var paths: Paths
    private lateinit var supervisor: Supervisor
    private lateinit var audio: app.kestrel.linux.audio.AudioBridge
    private lateinit var host: app.kestrel.linux.integration.HostRequests
    private lateinit var power: Power

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * DeX turned on or off while the desktop window is behind another app: Android tells a stopped activity of the
     * change only when it comes back, so the window mode is switched here, and a program opened meanwhile gets its
     * own window rather than one inside the hidden desktop.
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::supervisor.isInitialized && supervisor.running) Compositor.setPerApp(Compositor.perAppWanted(this))
    }

    override fun onCreate() {
        super.onCreate()
        live = this
        paths = Paths(this)
        CatalogCheck.init(applicationContext)
        app.kestrel.linux.pad.Pads.init(applicationContext)
        supervisor = Supervisor(paths, GuestTools(applicationContext, paths), GuestMesa(applicationContext, paths), CatalogStore.of(applicationContext, paths), applicationContext.getSharedPreferences("desktop", Context.MODE_PRIVATE)) { s -> onState(s) }
        audio = app.kestrel.linux.audio.AudioBridge(applicationContext, paths)
        host = app.kestrel.linux.integration.HostRequests(applicationContext, paths)
        power = Power(applicationContext)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.session_channel), NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // the notification's action that ends the extension: the extension ends, Linux keeps running
        if (intent?.action == ACTION_STOP_EXTENSION) {
            PcShare.instance.stop(false)
            if (supervisor.running) goForeground(lastText ?: getString(R.string.session_running))
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            goForeground(getString(R.string.session_stopping))
            stopSession()
            return START_NOT_STICKY
        }
        // a newly granted permission (the microphone): the service types follow it; never starts Linux
        if (intent?.action == ACTION_REFRESH) {
            if (supervisor.running) goForeground(lastText ?: getString(R.string.session_running), refreshTypes = true)
            return START_STICKY
        }
        // already running: only refresh the foreground state, keeping the text
        if (supervisor.running) {
            goForeground(lastText ?: getString(R.string.session_running), refreshTypes = true)
            return START_STICKY
        }
        // a backup or restore has the system: Linux starts when it is done. Marked active
        // first: Maintenance.run sets its flag, then checks this one, so one of the two sees the other
        sessionActive = true
        val gen = ++startCount
        restartOffered = false
        if (Maintenance.active) {
            sessionActive = false
            goForeground(getString(R.string.session_maintenance))
            stopForeground(STOP_FOREGROUND_DETACH)
            foreground = false
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // a root mode switch was interrupted: its files are half converted
        if (app.kestrel.linux.session.RootMode.converting(this, paths.system)) {
            sessionActive = false
            goForeground("A switch to or from root mode was interrupted: finish it in Settings → Root mode.")
            return START_NOT_STICKY
        }
        goForeground(getString(R.string.session_starting))
        // the app was killed in the middle of a restore's swap: the system is put back first
        app.kestrel.linux.install.Installer.recover(paths)
        if (!paths.isInstalled() || paths.creating(paths.system)) {
            Log.w(TAG, "no rootfs at ${paths.rootfs}, or it is still being created")
            sessionActive = false
            goForeground(getString(R.string.no_system))
            return START_NOT_STICKY
        }
        if (!supervisor.running) {
            sessionActive = true
            paths.run.mkdirs()
            GuestDesktop.clear(paths) // the file is the guest's answer for this session only
            // the several-apps record and the installer's capabilities are this session's (Install apps reads them; a stale one would answer for the last session)
            // (session-driver likewise: absent reads as software until this start records its choice)
            for (n in listOf("multi-record", "desktop-caps", "session-driver")) File(paths.run, n).delete()
            // the extension's files in the run folder are the last session's too
            PcShare.instance.clearRun(paths.run)
            // the compositor may still be running (the guest ended on its own): never delete its
            // socket here; a stale one is replaced by the compositor itself (lock file check)
            // the starting system's own values: graphics, scale and windows come from its metadata
            val id = paths.system
            startedId = id
            guestFailure = null
            val info = Systems.of(this).get(id)
            Systems.writeLinks(paths.run, info?.links ?: "android") // where links open, read by kestrel-open
            publish(Supervisor.State.Starting, id)
            // root mode: the SELinux rules go into the running policy again (Magisk loads
            // its module at boot; this covers a module installed since)
            val root = app.kestrel.linux.session.RootMode.enabled(this, id)
            supervisor.root = root
            if (root) thread(name = "kestrel-root-prepare") { app.kestrel.linux.session.RootMode.prepareStart(this, paths, id) }.join(8_000)
            // the start's synchronous part: the guest tools and Mesa ensured (nothing the compositor spawns overlaps the unpack),
            // the attempt and token made, and the driver chosen once (Venus: render server spawned and probed) and recorded.
            // The whole chain (preparation, compositor, launcher) runs on one worker thread, so onStartCommand never blocks:
            // only the probe phases have deadlines (their own); a slow tools/Mesa unpack takes as long as it takes (0.2.3 behaviour).
            // A null result is a Stop that ended the attempt meanwhile.
            thread(name = "kestrel-session-start") {
            val b = supervisor.beginStart(info?.gpu ?: true)
            if (b == null) {
                Log.w(TAG, "the start's preparation was ended by a Stop")
                return@thread
            }
            val driver = b.driver
            // Plasma on a distribution whose KWin finds its GPU only through the render node cannot run without a render node:
            // a software session, and a Venus one (no node, no linux-dmabuf global for KWin's software device: black desktop),
            // starts that system on XFCE instead (the stored choice is unchanged, so the next Turnip session returns to Plasma)
            val notes = ArrayList<String>()
            val xfce = driver != Driver.TURNIP && plasmaNeedsGpu(Compositor.desktop(this, id), info?.distro.orEmpty()) && Compositor.desktopInstalled(this, id, "xfce")
            if (xfce) notes.add("desktop: XFCE instead of KDE Plasma (the session driver is ${driver.name.lowercase()}: ${b.choice.reason.name.lowercase()})")
            Compositor.context = applicationContext
            app.kestrel.linux.input.ImeBridge.resetPublished()
            app.kestrel.linux.input.ImeBridge.init { root ->
                if (root == 0) app.kestrel.linux.window.AppWindows.desktopView?.get() else app.kestrel.linux.window.AppWindows.get(root)?.surfaceView
            }
            Compositor.start(
                paths.run.path, File(paths.rootfs, "usr/share/X11/xkb").path,
                paths.launcher.path, paths.rootfs.path, paths.state.path, driver, paths.desktopUser(id), b.toolsDir?.path.orEmpty(),
            )
            Compositor.sessionStarted()
            Compositor.resendSurface()
            // a desktop window kept open across a restart (Settings → Restart Linux) does not
            // create its surface again, which is where the scale is otherwise sent
            Compositor.setScale(Compositor.desktopScale(this, id))
            if (Compositor.lastRefresh > 0f) Compositor.setRefresh(Compositor.lastRefresh)
            Compositor.sessionDesktop = if (xfce) (if (info?.shell == true) "touch" else "xfce") else Compositor.desktopChoice(this, id)
            Compositor.setNested(Compositor.nestedDesktop(this))
            Compositor.setNestedDesktop(if (Compositor.nestedDesktop(this)) Compositor.sessionDesktop ?: "" else "")
            Compositor.setTouch(Compositor.touchDesktop(this))
            // 8 dp: the recogniser's slop, in output pixels
            Compositor.setTouchSlop(8f * resources.displayMetrics.density)
            Compositor.setTouchChoices(app.kestrel.linux.input.TouchChoices.wire(this, id))
            Compositor.setPerApp(Compositor.perAppWanted(this))
            Compositor.applyTheme(this)
            // a stop meanwhile waits for the launcher start (start and stop are synchronized)
                supervisor.start(DnsProxy.port, b, guestEnv(id, info) + (if (xfce) listOf("KESTREL_DESKTOP=xfce") else emptyList()), notes)
                // the shell is on in the system's metadata but its libraries are missing (about 5 MB): install them
                // now, so the next start has the shell (kestrel-init started the desktop without it this time)
                // (not in Finish install's own session: it installs the shell itself, step 5)
                if (info?.shell == true && !info.pendingShell && headless != id && Compositor.hasDesktop(this, id) && !Compositor.desktopInstalled(this, id, "touch")) {
                    val base = Compositor.desktop(this, id)
                    app.kestrel.linux.ui.DesktopInstall.start(applicationContext, paths, id, if (base == "xfce") "touch" else "$base-apps", "touch") // adopt=false: the desktop file already says it
                }
                // a system the wizard made: its KDE Plasma / GNOME and a missing Touch shell install now
                if (info?.pendingDesktop != null || info?.pendingShell == true) {
                    app.kestrel.linux.ui.DesktopInstall.runPending(applicationContext, paths, id, gen,
                        { text -> if (supervisor.running) goForeground(text) },
                        { restartOffered = true; if (supervisor.running) goForeground(lastText ?: getString(R.string.session_running)) })
                }
            }
            audio.start()
            host.start()
            power.start()
            watchGuest(gen)
        }
        return START_STICKY
    }

    /** What kestrel-init reported as a failed start (session-state `failed`): the session is torn down and ends as Failed. */
    @Volatile private var guestFailure: Supervisor.State.Failed? = null

    /**
     * kestrel-init keeps running after it could not start the desktop (session-state says `failed`):
     * that is a failed start, so the session is stopped (init and launcher ended) and Failed is what stays published.
     */
    private fun watchGuest(gen: Int) {
        thread(name = "kestrel-guest-watch") {
            while (startCount == gen && sessionActive && guestFailure == null) {
                val g = if (supervisor.running) GuestDesktop.read(paths) else null
                if (g is GuestDesktop.Failed) {
                    val f = Supervisor.State.Failed(g.reason, File(paths.logs, "session.log").path)
                    guestFailure = f
                    Log.w(TAG, "the guest could not start its desktop (${g.reason}): ending the session")
                    publish(f)
                    sessionRunning = false
                    goForeground(getString(R.string.session_failed, f.exitCode, f.log))
                    stopSession()
                    return@thread
                }
                try { Thread.sleep(700) } catch (_: InterruptedException) { return@thread }
            }
        }
    }

    private val stopRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun stopSession() {
        // one teardown at a time: a Failed state and the guest watch (or the Stop action) may ask together
        if (!stopRunning.compareAndSet(false, true)) return
        thread(name = "kestrel-stop") {
          try {
            PcShare.instance.stop(false) // the extension ends before Linux goes
            audio.stop()
            host.stop()
            power.stop()
            supervisor.stop()
            Compositor.stop()
            app.kestrel.linux.input.ImeBridge.resetPublished()
            Compositor.sessionDesktop = null
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
            // only now is every guest process gone (stopAndWait waits for this)
            sessionActive = false
            stopSelf()
          } finally { stopRunning.set(false) }
        }
    }

    /**
     * A task was swiped away: Linux keeps running (the notification stays). The extension stops only for the app's main task (Home, desktop or the extension's page as its root); the Settings task (its own affinity), a per-app window or the guard dialog leaves it running.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val root = rootIntent?.component?.className
        // the main task's root is Home (launcher) or the desktop (notification, shortcut); the extension's page lives in that task
        val main = listOfNotNull(PcShare.instance.page, app.kestrel.linux.home.HomeActivity::class.java, app.kestrel.linux.desktop.DesktopActivity::class.java)
        if (main.any { it.name == root }) {
            PcShare.instance.stopForRemovedTask()
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Android is ending the service (or the user swiped the app away with the session running).
        // stop() can take ~11 s: not on the main thread (ANR)
        PcShare.instance.stop(false) // the extension frees what it holds
        if (live === this) live = null
        audio.stop()
        host.stop()
        power.stop()
        if (supervisor.running) thread(name = "kestrel-stop-on-destroy") { supervisor.stop(); Compositor.sessionDesktop = null; sessionActive = false }
        else { Compositor.sessionDesktop = null; sessionActive = false }
        super.onDestroy()
    }

    /**
     * What kestrel-init gets in its environment and passes to the desktop's services: the
     * Touch shell's look follows the desktop, its colours follow Kestrel's theme, and the system's
     * name and the shell switch are the system's own.
     */
    private fun guestEnv(id: String, info: SystemInfo?): List<String> {
        val look = when (Compositor.desktop(this, id)) { "plasma" -> "kde"; "gnome" -> "gnome"; else -> "kestrel" }
        val name = (info?.name ?: id).filter { it >= ' ' && it != '\u007f' }.take(80)
        return listOf(
            "KESTREL_SHELL_LOOK=$look",
            "KESTREL_THEME=" + (if (app.kestrel.linux.ui.Theme.dark(this)) "dark" else "light"),
            "KESTREL_SYSTEM_NAME=$name",
            "KESTREL_TOUCH_SHELL=" + (if (info?.shell == true) "on" else "off"),
        )
    }

    /** The system this service started (what a state is about, also after it failed or stopped by itself). */
    @Volatile private var startedId: String? = null

    private fun publish(s: Supervisor.State, system: String? = if (s == Supervisor.State.Stopped) null else startedId) {
        state = s
        stateSystem = system
        for (l in listeners) try { l(s) } catch (e: Exception) { Log.w(TAG, "state listener: $e") }
    }

    private fun onState(s0: Supervisor.State) {
        // (the catalog's start window is ended by the Supervisor, per attempt: a late state of an old attempt must not touch a newer window)
        // a session ended for a failure kestrel-init reported stays Failed through its stop
        val gf = guestFailure
        if (gf != null && s0 !is Supervisor.State.Starting && s0 !is Supervisor.State.Running) {
            if (s0 is Supervisor.State.Stopped || s0 is Supervisor.State.Failed) { publish(gf); sessionRunning = false }
            return
        }
        val s = s0
        publish(s)
        sessionRunning = s == Supervisor.State.Running || s == Supervisor.State.Stopping
        when (s) {
            Supervisor.State.Starting -> {}
            Supervisor.State.Running -> goForeground(if (headless != null && headless == startedId) "Installing the desktop" else getString(if (supervisor.recovering) R.string.session_recovering else R.string.session_running))
            Supervisor.State.Stopping -> goForeground(getString(R.string.session_stopping))
            is Supervisor.State.Failed -> {
                goForeground(getString(R.string.session_failed, s.exitCode, s.log))
                // a failed start or an exit with a code ends the session too (compositor, audio, host): sessionActive goes false, so Failed can be
                // cleared and the system removed (the guest-reported failure above stops itself)
                stopSession()
            }
            Supervisor.State.Stopped -> {}
        }
    }

    private var lastText: String? = null

    /** An install finished that needs a restart: the notification offers "Restart Linux now" (rebuilt with every text change). */
    @Volatile private var restartOffered = false
    @Volatile private var foreground = false

    /**
     * Shows [text] in the session notification. The service enters the foreground once (and
     * again when [refreshTypes] after a permission grant, from a foreground activity); later text
     * changes, often from background threads, only update the notification: Android may refuse
     * a repeated startForeground from the background.
     */
    private fun goForeground(text: String, refreshTypes: Boolean = false) {
        lastText = text
        // Finish install's session has no desktop window to open: its notification shows Creating
        val hl = headless
        val open = PendingIntent.getActivity(this, 0,
            if (hl != null) Intent(this, app.kestrel.linux.create.CreatingActivity::class.java).putExtra("id", hl).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) else Intent(this, DesktopActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // the notification's Stop goes through the desktop install guard: it asks while an install runs
        val stop = PendingIntent.getActivity(
            this, 1, Intent(this, GuardStopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE
        )
        // while the extension runs: its text, tapping opens its page, and its stop action ends it
        val ext = PcShare.instance
        val extText = ext.notificationText()
        val extPage = ext.page
        val b = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(extText ?: text)
            .setSmallIcon(R.drawable.ic_stat_kestrel)
            .setContentIntent(if (extText != null && extPage != null) PendingIntent.getActivity(this, 4,
                Intent(this, extPage).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) else open)
            .setOngoing(true)
        val extStop = ext.stopLabel
        if (extText != null && extStop != null) b.addAction(Notification.Action.Builder(null, extStop,
            PendingIntent.getService(this, 3, Intent(this, SessionService::class.java).setAction(ACTION_STOP_EXTENSION), PendingIntent.FLAG_IMMUTABLE)).build())
        if (restartOffered) {
            // the same guarded stop, then Linux starts again (the new desktop)
            val restart = PendingIntent.getActivity(
                this, 2, Intent(this, GuardStopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(GuardStopActivity.EXTRA_RESTART, true),
                PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(Notification.Action.Builder(null, "Restart Linux now", restart).build())
        }
        val n = b.addAction(Notification.Action.Builder(null, getString(R.string.stop), stop).build()).build()
        if (foreground && !refreshTypes) {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
            return
        }
        try {
            startForeground(NOTIFICATION_ID, n, serviceTypes(this))
            foreground = true
        } catch (e: RuntimeException) {
            // e.g. the microphone type from the background: keep the types it already has
            Log.w(TAG, "startForeground: $e")
            if (foreground) getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, n)
            else startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE).also { foreground = true }
        }
    }

    companion object {
        const val TAG = "kestrel-session"
        const val CHANNEL = "session"
        const val NOTIFICATION_ID = 1
        const val ACTION_STOP = "app.kestrel.linux.STOP"
        const val ACTION_REFRESH = "app.kestrel.linux.REFRESH"
        const val ACTION_STOP_EXTENSION = "app.kestrel.linux.STOP_EXTENSION"

        /** KDE Plasma of a distribution whose KWin (6.8 and newer) finds its GPU only through the render node (Fedora, Arch Linux ARM; a Venus session has none either; a system the wizard made names its distribution by image id, `fedora-45`). */
        fun plasmaNeedsGpu(desktop: String, distro: String) = desktop == "plasma" && (distro == "fedora" || distro.startsWith("fedora-") || distro.startsWith("arch"))

        @Volatile private var live: SessionService? = null

        /** The notification's text follows the extension's state: rebuilt in place when the service is up. */
        fun refreshNotification() {
            val s = live ?: return
            android.os.Handler(android.os.Looper.getMainLooper()).post { if (s.foreground && s.supervisor.running) s.goForeground(s.lastText?.takeIf { it != s.getString(R.string.session_recovering) } ?: s.getString(R.string.session_running)) }
        }

        /**
         * The session's state for Home: Starting, Running, Stopping, Stopped or Failed, and the
         * system it is about (null: none). Changes are also delivered to [observe]rs, on the thread that
         * made them.
         */
        @Volatile var state: Supervisor.State = Supervisor.State.Stopped
            private set
        @Volatile var stateSystem: String? = null
            private set
        private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Supervisor.State) -> Unit>()

        /**
         * A Failed state is dropped (Stopped) when its session is over, so the system it was about can be
         * removed. False while the session is still shutting down or in any other state.
         */
        fun clearFailed(): Boolean {
            if (state !is Supervisor.State.Failed || sessionActive) return false
            state = Supervisor.State.Stopped
            stateSystem = null
            for (l in listeners) try { l(state) } catch (e: Exception) { Log.w(TAG, "state listener: $e") }
            return true
        }

        fun observe(l: (Supervisor.State) -> Unit) { listeners.add(l) }
        fun unobserve(l: (Supervisor.State) -> Unit) { listeners.remove(l) }

        /**
         * The system whose session runs only to install its desktop (Finish install): no desktop window opens for
         * it, the notification and the launcher open Creating. Set by the creation service around such a session.
         */
        @Volatile var headless: String? = null

        /** Whether the Linux session runs. */
        @Volatile var sessionRunning = false
            private set

        /**
         * From the start of a session until its stop has fully finished (every guest process
         * gone, the compositor stopped), including a session whose Linux side failed.
         */
        @Volatile var sessionActive = false
            private set

        /** The guest tools folder the running session mounted read-only (what the guest's catalog reads), or null. */
        val toolsDir: File? get() = Supervisor.mountedTools

        /** Counts the sessions started; an install belongs to the one it began in ([app.kestrel.linux.ui.DesktopInstall]). */
        @Volatile var startCount = 0
            private set

        /** Stops the session and waits (at most [timeoutMs]) until its stop has fully finished. */
        fun stopAndWait(ctx: Context, timeoutMs: Long = 45_000): Boolean {
            if (!sessionActive) return true
            ctx.startService(Intent(ctx, SessionService::class.java).setAction(ACTION_STOP))
            val until = System.currentTimeMillis() + timeoutMs
            while (sessionActive && System.currentTimeMillis() < until) Thread.sleep(200)
            return !sessionActive
        }

        /** After a permission grant (from a foreground activity): updates the running session's service types only. */
        fun refresh(ctx: Context) {
            if (sessionActive) ctx.startService(Intent(ctx, SessionService::class.java).setAction(ACTION_REFRESH))
        }

        /** specialUse always; microphone and camera only once granted (startForeground throws otherwise); the Google Play variant has no camera type. */
        fun serviceTypes(ctx: Context): Int {
            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
                t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (!BuildConfig.PLAY && ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            return t
        }

        fun start(ctx: Context) = ctx.startForegroundService(Intent(ctx, SessionService::class.java))
    }
}

/**
 * The session notification's Stop: a see-through activity that asks about a running desktop
 * install ([app.kestrel.linux.ui.DesktopInstall.guardStop]) and then stops Linux; with no install it stops at once.
 */
class GuardStopActivity : android.app.Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        val restart = intent?.getBooleanExtra(EXTRA_RESTART, false) == true
        val handled = app.kestrel.linux.ui.DesktopInstall.guardStop(this, onAbort = { finish() }) {
            if (restart) {
                // stops, waits until every guest process is gone, then opens the desktop (which starts Linux)
                kotlin.concurrent.thread(name = "kestrel-notification-restart") {
                    val stopped = SessionService.stopAndWait(this)
                    runOnUiThread {
                        if (stopped) startActivity(Intent(this, app.kestrel.linux.desktop.DesktopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        finish()
                    }
                }
            } else {
                startService(Intent(this, SessionService::class.java).setAction(SessionService.ACTION_STOP))
                finish()
            }
        }
        if (!handled) finish() // another stop question is open already
    }

    companion object { const val EXTRA_RESTART = "restart" }
}
