package app.kestrel.linux.ui.settings

import android.Manifest
import android.content.pm.PackageManager
import android.widget.TextView
import app.kestrel.linux.session.SessionService

/** Settings → Sound: Linux audio plays through Android; the microphone needs its permission. */
class SoundPage(c: SettingsCtx) : Page(c) {
    override val title = "Sound"
    private var status: TextView? = null

    private fun granted() = c.host.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun show() {
        status?.text = if (granted()) "On: Linux apps can record with the microphone."
            else "Off: Linux apps hear silence. Allow it to let them record (voice calls, recorders)."
    }

    override fun build() {
        val sec = c.ui.section("Sound")
        c.ui.note(sec, "Linux plays its sound through Android: the volume keys and the output you choose in Android apply. Several apps can play at once.")
        status = c.ui.note(sec, "")
        c.ui.button(sec, "Allow the microphone", null) {
            if (granted()) return@button
            c.host.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERM)
        }
        show()
    }

    override fun onResume() = show()

    override fun onPermission(code: Int, granted: Boolean) {
        if (code != PERM) return
        show()
        // the session's foreground service takes the microphone type now (from this foreground activity, which Android requires for it)
        if (granted) SessionService.refresh(c.host)
    }

    private companion object { const val PERM = 7 }
}
