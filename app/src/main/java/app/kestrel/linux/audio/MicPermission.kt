package app.kestrel.linux.audio

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle

/**
 * Microphone permission on demand: a Linux app started recording without it, so a
 * notification offers to grant it; tapping opens [MicPermissionActivity], which asks and closes.
 */
object MicPermission {
    private const val CHANNEL = "microphone"
    private const val ID = 46
    @Volatile private var lastAsked = 0L

    fun ask(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - lastAsked < 60_000) return // once a minute at most
        lastAsked = now
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Microphone requests", NotificationManager.IMPORTANCE_DEFAULT))
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, MicPermissionActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("A Linux app wants the microphone")
            .setContentText("Tap to allow Kestrel to record. Until then it hears silence.")
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        nm.notify(ID, n)
    }

    fun granted(ctx: Context) = ctx.getSystemService(NotificationManager::class.java).cancel(ID)
}

class MicPermissionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestPermissions(arrayOf(android.Manifest.permission.RECORD_AUDIO), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        MicPermission.granted(this)
        // the session's foreground service takes the microphone type now (from this foreground
        // activity, which Android requires for it)
        if (grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED) app.kestrel.linux.session.SessionService.refresh(this)
        finish()
    }
}
