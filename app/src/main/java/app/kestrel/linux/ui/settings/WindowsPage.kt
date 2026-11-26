package app.kestrel.linux.ui.settings

import android.view.View
import app.kestrel.linux.Compositor
import app.kestrel.linux.ui.DesktopInstall
import app.kestrel.linux.session.Systems

/**
 * Settings → Windows: Automatic, App windows or One desktop, of the edited system. With KDE
 * Plasma or GNOME and the Touch shell off, the desktop runs its own window manager inside Kestrel's
 * window: only One desktop applies, and the page offers the Touch shell to keep each app in its own window.
 */
class WindowsPage(c: SettingsCtx) : Page(c) {
    override val title = "Windows"

    private lateinit var restart: RestartRow
    private var stopped = false

    /** The shell switch is saved but the running session still has the old desktop: the restart row. */
    private fun pendingCheck() {
        val sess = Compositor.sessionDesktop
        if (c.isRunning && sess != null && sess != Compositor.desktopChoice(c.host, c.systemId)) {
            val sh = Compositor.shell(c.host, c.systemId)
            restart.show("${DesktopNames.of(Compositor.desktop(c.host, c.systemId))}${if (sh) " with the Touch shell" else ""} starts after Restart Linux.")
        } else restart.hide()
    }

    /** Follows a Touch shell install this page started (or any running one): when it ends the page is drawn again with its result. */
    private fun follow() {
        if (stopped) return
        c.ticker.removeCallbacksAndMessages(null)
        val s = DesktopInstall.state
        if (s is DesktopInstall.State.Running) { c.ticker.postDelayed({ follow() }, 700); return }
        (DesktopInstall.desktopResult as? DesktopInstall.State.Done)?.takeIf { it.system == c.systemId }?.let { DesktopInstall.acknowledge() }
        if (shellAsked) { shellAsked = false; c.open("windows") }
    }
    private var shellAsked = false
    override fun onDestroy() { stopped = true; c.ticker.removeCallbacksAndMessages(null) }

    override fun build() {
        val d = Compositor.desktop(c.host, c.systemId)
        val nested = (d == "plasma" || d == "gnome") && !Compositor.shell(c.host, c.systemId)
        val sec = c.bare("Windows")
        // with KDE Plasma or GNOME without the Touch shell only One desktop applies, so the other choices are not shown;
        // one line says why, with Turn on
        val opts = listOf(
            SettingsCtx.Opt("auto", "Automatic", "Each app in its own window in Samsung DeX, one desktop otherwise"),
            SettingsCtx.Opt("apps", "App windows", "Each Linux app in its own Android window"),
            SettingsCtx.Opt("one", "One desktop", "The whole Linux desktop in one screen"),
        ).filter { !nested || it.key == "one" }
        c.cards(sec, opts, if (nested) "one" else c.info()?.windows ?: "auto") { key ->
            val pref = when (key) { "apps" -> "per_app"; "one" -> "desktop"; else -> "auto" }
            if (c.isActive) c.prefs.edit().putString("windows", pref).apply() // the previous release reads it
            c.setSystem { it.copy(windows = Systems.windowsOf(pref)) }
            if (c.isRunning && c.isActive) Compositor.setPerApp(Compositor.perAppWanted(c.host))
            true
        }
        if (nested) {
            val status = c.ui.note("").apply { visibility = View.GONE }
            val row = android.widget.LinearLayout(c.host).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                addView(c.kit.note("App windows need the Touch shell").apply { setTextColor(c.t.text2); textSize = 14f },
                    android.widget.LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = c.dp(4) })
                addView(c.kit.primaryButton("Turn on") {
                    DesktopPage.setShell(c, true, { t -> status.text = t; status.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE },
                        { shellAsked = true; follow() }, {}) { c.open("windows") }
                }, android.widget.LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(8) })
            }
            sec.addView(row, android.widget.LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })
            sec.addView(status)
        }
        restart = c.restartRow()
        sec.addView(restart.view)
        pendingCheck()
        if (DesktopInstall.running) { shellAsked = true; follow() }
    }
}
