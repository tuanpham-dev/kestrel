package app.kestrel.linux.integration

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import app.kestrel.linux.BuildConfig
import app.kestrel.linux.desktop.DesktopActivity
import app.kestrel.linux.packs.PackState
import app.kestrel.linux.packs.Packs
import app.kestrel.linux.session.Paths
import java.io.File
import kotlin.concurrent.thread

/**
 * Requests from the Linux system to Android, one line each on the FIFO
 * `run/to-host` (the guest's /run/kestrel/to-host):
 *
 *   notify<TAB>id<TAB>app<TAB>summary<TAB>body<TAB>key=label|key=label   a Linux notification
 *   close<TAB>id                                                        it was withdrawn
 *   open<TAB>url                                                        an http(s) or mailto link
 *   xim<TAB>in|out                                                      an X11 app's text area gained or lost focus (kestrel-xim)
 *   xim<TAB>spot<TAB>x<TAB>y                                            its cursor, X root coordinates
 *   pack<TAB>windows                                                    (Google Play variant) hand over the Windows bundle's pack, see [PackRequests]
 *
 * Notification taps and dismissals go back as "action ID KEY" / "closed ID" lines on
 * `run/notify-in`, read by kestrel-notifyd. The guest is the user's own system, but everything
 * read here is still checked (schemes, lengths) before Android acts on it.
 *
 * Also keeps the guest's time zone and language in `run/tz` and `run/lang` (kestrel-launchd
 * starts apps with them; the session starts with them).
 */
class HostRequests(private val ctx: Context, private val paths: Paths) {
    @Volatile private var running = false
    private var reader: Thread? = null
    private val nm = ctx.getSystemService(NotificationManager::class.java)

    private val settingsReceiver = object : BroadcastReceiver() {
        // off the main thread: the files are in a directory the guest can also write
        override fun onReceive(c: Context, i: Intent) { thread(name = "kestrel-settings") { writeSettings() } }
    }

    fun start() {
        if (running) return
        running = true
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Linux notifications", NotificationManager.IMPORTANCE_DEFAULT))
        thread(name = "kestrel-settings") { writeSettings() }
        // nothing of an earlier session's hand-over is left (and no folder of the earlier place in the run folder)
        PackRequests.removeNoFollow(File(paths.run, "packs"))
        pack.stop()
        ctx.registerReceiver(settingsReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_LOCALE_CHANGED)
        })
        reader = thread(name = "kestrel-host-requests") { run() }
    }

    fun stop() {
        if (!running) return
        running = false
        reader?.interrupt()
        // Linux's notifications end with it
        for (n in nm.activeNotifications) if (n.tag == TAG) nm.cancel(TAG, n.id)
        try { ctx.unregisterReceiver(settingsReceiver) } catch (e: Exception) {}
        // a request still running ends with the session, and a hand-over nobody collected goes
        pack.stop()
        sessionEnded()
    }

    private fun run() {
        val f = File(paths.run, "to-host")
        val fd = try {
            // a FIFO of our own; anything else there (a guest-made symlink) is replaced
            if (!f.exists() || !OsConstants.S_ISFIFO(Os.lstat(f.path).st_mode)) { f.delete(); Os.mkfifo(f.path, 0b110_000_000 /* 0600 */) }
            // read-write: no end-of-file when the last writer goes, never blocks on open
            Os.open(f.path, OsConstants.O_RDWR or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
        } catch (e: ErrnoException) { Log.e(TAG, "to-host: $e"); return }
        val buf = ByteArray(8192)
        var pending = ByteArray(0)
        try {
            while (running) {
                val p = StructPollfd().apply { this.fd = fd; events = OsConstants.POLLIN.toShort() }
                if (Os.poll(arrayOf(p), 1000) <= 0) continue
                val n = Os.read(fd, buf, 0, buf.size)
                if (n <= 0) continue
                pending += buf.copyOf(n)
                while (true) {
                    val nl = pending.indexOf('\n'.code.toByte())
                    if (nl < 0) { if (pending.size > 16384) pending = ByteArray(0); break }
                    val line = String(pending, 0, nl, Charsets.UTF_8)
                    pending = pending.copyOfRange(nl + 1, pending.size)
                    try { handle(line) } catch (e: Exception) { Log.w(TAG, "request '$line': $e") }
                }
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "stopped: $e")
        } finally {
            try { Os.close(fd) } catch (e: ErrnoException) {}
        }
    }

    /** The session ended: no X11 text area has the focus any more. */
    private fun sessionEnded() {
        app.kestrel.linux.input.ImeBridge.forgetNestedSpot()
        app.kestrel.linux.input.ImeBridge.x11Focus(false)
    }

    private fun handle(line: String) {
        val f = line.split('\t')
        when (f[0]) {
            "notify" -> if (f.size >= 5) notify(f[1].toIntOrNull() ?: return, f[2], f[3], f[4], f.getOrElse(5) { "" })
            "close" -> f.getOrNull(1)?.toIntOrNull()?.let { nm.cancel(TAG, it) }
            "open" -> f.getOrNull(1)?.let { open(it) }
            "browser" -> openBrowser()
            "pack" -> PackRequests.parse(line, BuildConfig.PLAY)?.let { pack.request(it) } ?: Log.w(TAG, "pack request refused: ${line.take(100)}")
            "packdone" -> PackRequests.parseDone(line, BuildConfig.PLAY)?.let { pack.done() }
                ?: Log.w(TAG, "pack request refused: ${line.take(100)}")
            "xim" -> when (f.getOrNull(1)) {
                "in" -> app.kestrel.linux.input.ImeBridge.x11Focus(true)
                "out" -> app.kestrel.linux.input.ImeBridge.x11Focus(false)
                "spot" -> {
                    val x = f.getOrNull(2)?.toIntOrNull(); val y = f.getOrNull(3)?.toIntOrNull()
                    if (x != null && y != null && x in -10000..100000 && y in -10000..100000) app.kestrel.linux.input.ImeBridge.x11Cursor(x, y)
                }
            }
        }
    }

    private fun notify(id: Int, app: String, summary: String, body: String, actions: String) {
        fun intent(key: String?, code: Int) = PendingIntent.getBroadcast(ctx, id * 8 + code,
            Intent(ctx, NotificationActions::class.java).putExtra("id", id).putExtra("key", key),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        // a tap opens Kestrel directly (Android does not let a receiver start an activity)
        val tap = PendingIntent.getActivity(ctx, id * 8 + 7,
            Intent(ctx, DesktopActivity::class.java).setAction(ACTION_NOTIFICATION).putExtra("id", id).putExtra("key", "default")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val pairs = actions.split('|').filter { '=' in it }.map { it.substringBefore('=') to it.substringAfter('=') }
        val b = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_more)
            .setContentTitle(summary.take(200).ifEmpty { app })
            .setContentText(body.take(1000))
            .setStyle(Notification.BigTextStyle().bigText(body.take(1000)))
            .setSubText(app.take(80))
            .setAutoCancel(true)
            // a tap is the "default" action; a dismissal tells Linux it was closed
            .setContentIntent(tap)
            .setDeleteIntent(intent(null, 1))
        pairs.filter { it.first != "default" }.take(3).forEachIndexed { i, (key, label) ->
            b.addAction(Notification.Action.Builder(null, label.take(40), intent(key, 2 + i)).build())
        }
        nm.notify(TAG, id, b.build())
    }

    private val pack = PackRequests.Runner(
        PackRequests.Handover(paths.handover), { Packs.get(ctx) }, { paths.files.usableSpace }, { name, body -> thread(name = name, block = body) })

    private var lastOpen = 0L

    /** A link-less open (the Linux panel's Web browser): Android's default browser app, at its own home. */
    private fun openBrowser() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastOpen < 1000) { Log.w(TAG, "browser not opened (too soon)"); return }
        lastOpen = now
        try {
            ctx.startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Log.w(TAG, "browser: $e") }
    }

    private fun open(url: String) {
        val u = Uri.parse(url)
        if (u.scheme !in setOf("http", "https", "mailto") || url.length > 8192) { Log.w(TAG, "not opened: $url"); return }
        // one link a second at most: a runaway Linux program must not flood Android with apps
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastOpen < 1000) { Log.w(TAG, "not opened (too soon): $url"); return }
        lastOpen = now
        try {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, u).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) { Log.w(TAG, "open $url: $e") }
    }

    /**
     * The guest's time zone and language follow Android's. The zone is the rootfs's
     * /etc/localtime (a link the guest resolves to its zoneinfo), so programs already running see
     * a change too; `run/lang` is what kestrel-launchd starts apps with.
     */
    private fun writeSettings() {
        val zone = java.util.TimeZone.getDefault().id
        if (zone.matches(Regex("[A-Za-z0-9_+-]+(/[A-Za-z0-9_+-]+)*")) && File(paths.rootfs, "usr/share/zoneinfo/$zone").isFile) {
            val lt = File(paths.rootfs, "etc/localtime")
            try {
                val target = "/usr/share/zoneinfo/$zone"
                val same = try { Os.readlink(lt.path) == target } catch (e: Exception) { false }
                if (!same) {
                    val tmp = File(paths.rootfs, "etc/.localtime.kestrel")
                    tmp.delete()
                    Os.symlink(target, tmp.path)
                    Os.rename(tmp.path, lt.path)
                }
            } catch (e: Exception) { Log.w(TAG, "time zone: $e") }
        }
        writeRun("tz", zone)
        writeRun("lang", guestLang(paths))
    }

    /** Writes a small file in the runtime directory: never through a symlink or into a FIFO. */
    private fun writeRun(name: String, value: String) {
        val f = File(paths.run, name)
        try {
            val st = try { Os.lstat(f.path) } catch (e: ErrnoException) { null }
            if (st != null && !OsConstants.S_ISREG(st.st_mode)) Os.remove(f.path)
            val fd = Os.open(f.path, OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_TRUNC or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK or OsConstants.O_CLOEXEC, 0b110_000_000)
            try {
                if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) return
                val b = "$value\n".toByteArray()
                Os.write(fd, b, 0, b.size)
            } finally { Os.close(fd) }
        } catch (e: Exception) { Log.w(TAG, "$name: $e") }
    }

    companion object {
        const val TAG = "kestrel-host"
        const val CHANNEL = "linux"

        const val ACTION_NOTIFICATION = "app.kestrel.linux.NOTIFICATION"

        /**
         * Android's language as a glibc locale (en-US → en_US.UTF-8), when the Linux system has
         * that locale; C.UTF-8 otherwise (an unknown locale makes programs fall back to plain C).
         */
        fun guestLang(paths: Paths): String {
            val l = java.util.Locale.getDefault()
            val base = if (l.country.isNotEmpty()) "${l.language}_${l.country}" else l.language
            val dir = File(paths.rootfs, "usr/lib/locale")
            val have = File(dir, "$base.utf8").isDirectory || File(dir, "$base.UTF-8").isDirectory ||
                (File(dir, "locale-archive").isFile && File(paths.rootfs, "etc/locale.gen").readTextOrNull()?.lines()?.any { it.trim().startsWith("$base.UTF-8") } == true)
            return if (have) "$base.UTF-8" else "C.UTF-8"
        }

        private fun File.readTextOrNull() = try { readText() } catch (e: Exception) { null }

        /** Tells kestrel-notifyd that a notification was tapped (key) or dismissed (null). */
        fun reply(ctx: Context, id: Int, key: String?) {
            val f = File(Paths(ctx).run, "notify-in")
            val line = (if (key != null) "action $id ${key.filter { !it.isWhitespace() }}" else "closed $id") + "\n"
            try {
                val fd = Os.open(f.path, OsConstants.O_WRONLY or OsConstants.O_NONBLOCK or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
                try {
                    val b = line.toByteArray()
                    if (OsConstants.S_ISFIFO(Os.fstat(fd).st_mode)) Os.write(fd, b, 0, b.size)
                } finally { Os.close(fd) }
            } catch (e: Exception) { Log.w(TAG, "notify-in: $e") }
        }
    }
}

/** A Linux notification was tapped, its button pressed, or dismissed. */
class NotificationActions : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        val id = i.getIntExtra("id", -1)
        if (id < 0) return
        val key = i.getStringExtra("key")
        if (key != null) c.getSystemService(NotificationManager::class.java).cancel(HostRequests.TAG, id)
        HostRequests.reply(c, id, key)
    }
}
