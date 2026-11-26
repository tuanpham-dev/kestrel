package app.kestrel.linux.session

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Backup and restore work on the stopped Linux system. While one runs:
 * - no Linux session starts (opening Kestrel, a notification, a permission grant), so nothing
 *   uses the system or is renamed under a running session, and no session stop sweeps away the
 *   backup's or restore's own processes;
 * - only one of them runs;
 * - a foreground service keeps the app alive, so Android does not kill a restore halfway.
 */
object Maintenance {
    private val busy = AtomicBoolean(false)

    /** True while a backup or restore holds the system. */
    val active: Boolean get() = busy.get()

    /**
     * Stops Linux, runs [block] with the system to itself, and lets sessions start again after.
     * Throws when another backup or restore is running or Linux does not stop.
     */
    fun <T> run(ctx: Context, what: String, block: () -> T): T {
        if (!busy.compareAndSet(false, true)) throw java.io.IOException("a backup or restore is already running")
        // the flag is up before this looks (and a creation's start looks after it raises its own): one of the two sees the other
        if (app.kestrel.linux.create.CreateService.anyRunning()) { busy.set(false); throw java.io.IOException("a system is being created") }
        val app = ctx.applicationContext
        val started = java.util.concurrent.CountDownLatch(1)
        MaintenanceService.started = started
        try {
            app.startForegroundService(Intent(app, MaintenanceService::class.java).putExtra("what", what))
            if (!SessionService.stopAndWait(app)) throw java.io.IOException("Linux did not stop")
            return block()
        } finally {
            // never stopped before it entered the foreground (Android would end the app for that)
            started.await(10, java.util.concurrent.TimeUnit.SECONDS)
            app.stopService(Intent(app, MaintenanceService::class.java))
            // the session's "a backup is running" notice, if Kestrel was opened meanwhile
            app.getSystemService(NotificationManager::class.java).cancel(SessionService.NOTIFICATION_ID)
            busy.set(false)
        }
    }
}

/** Keeps the process in the foreground while [Maintenance] runs. */
class MaintenanceService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(SessionService.CHANNEL, getString(app.kestrel.linux.R.string.session_channel), NotificationManager.IMPORTANCE_LOW))
        val n = Notification.Builder(this, SessionService.CHANNEL)
            .setContentTitle(getString(app.kestrel.linux.R.string.app_name))
            .setContentText(intent?.getStringExtra("what") ?: "Working on the Linux system…")
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setOngoing(true)
            .build()
        startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        started?.countDown()
        // ended by Maintenance; never brought back by Android after a kill (the work died with it)
        if (!Maintenance.active) stopSelf()
        return START_NOT_STICKY
    }

    companion object {
        const val ID = 3
        @Volatile var started: java.util.concurrent.CountDownLatch? = null
    }
}
