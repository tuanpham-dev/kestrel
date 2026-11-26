package app.kestrel.linux.ui.settings

import android.widget.Switch
import app.kestrel.linux.session.RootMode
import app.kestrel.linux.session.Maintenance
import kotlin.concurrent.thread

/**
 * Settings → Root mode, per system, on rooted devices: Linux as real root, nothing trapped.
 * The switch stops Linux, converts the system's file owners and (to root) installs Kestrel's
 * Magisk module with its SELinux rules; it asks Magisk for root first.
 */
class RootPage(c: SettingsCtx) : Page(c) {
    override val title = "Root mode"

    override fun build() {
        val id = c.systemId
        val sec = c.ui.section("Root mode of ${c.name}")
        if (!(RootMode.suPresent() || RootMode.enabled(c.host, id) || RootMode.converting(c.host, id))) {
            c.ui.note(sec, "Root mode needs a rooted device (Magisk). This device has no root.")
            return
        }
        val note = c.ui.note("")
        lateinit var sw: Switch
        var busy = false
        sw = c.ui.switch(sec, "Run Linux as real root",
            "Faster (no system call is intercepted) and sudo works. Linux programs then run unconfined as root on this device. " +
                "Switching stops Linux and converts the owner of every file, which takes a minute.",
            RootMode.enabled(c.host, id)) { on ->
            val rm = RootMode
            // an interrupted switch is finished in its own direction first
            val target = if (rm.converting(c.host, id)) rm.pendingToRoot(c.host, id) else on
            if (busy || (!rm.converting(c.host, id) && target == rm.enabled(c.host, id))) return@switch
            // switching stops Linux and converts every file: not while a desktop installs
            (app.kestrel.linux.ui.DesktopInstall.state as? app.kestrel.linux.ui.DesktopInstall.State.Running)?.let {
                note.text = "${DesktopNames.being(it)}. Wait until it is done before switching root mode."
                sw.isChecked = rm.enabled(c.host, id)
                return@switch
            }
            busy = true
            sw.isEnabled = false
            thread {
                val result = try {
                    // asked first (Magisk's prompt), so Linux is not stopped for nothing
                    c.onUi { note.text = "Asking for root access…" }
                    if (!RootMode.granted()) throw java.io.IOException("root access was not granted (Magisk)")
                    Maintenance.run(c.host, if (target) "Switching Linux to root mode…" else "Switching Linux back from root mode…") {
                        RootMode.switch(c.host, c.paths, id, target) { t -> c.onUi { note.text = t } }
                    }
                    if (target) "Root mode is on. Open Kestrel to start Linux." else "Root mode is off. Open Kestrel to start Linux."
                } catch (e: Exception) { "Could not switch: ${e.message}" }
                c.onUi {
                    note.text = result
                    busy = false
                    sw.isEnabled = !Maintenance.active
                    sw.isChecked = RootMode.enabled(c.host, id)
                }
            }
        }
        if (Maintenance.active) sw.isEnabled = false
        sec.addView(note)
        when {
            RootMode.converting(c.host, id) -> note.text = "A switch " + (if (RootMode.pendingToRoot(c.host, id)) "to" else "from") +
                " root mode was interrupted. Linux cannot start until it is finished: tap the switch to finish it."
            RootMode.enabled(c.host, id) && !RootMode.suPresent() -> note.text =
                "Root mode is on, but this device has no root (Magisk) now: Linux cannot start. Restore root to use it again or to switch back."
        }
    }
}
