package app.kestrel.linux.ui.settings

import android.widget.LinearLayout
import app.kestrel.linux.Compositor
import app.kestrel.linux.ui.Theme

/**
 * Settings → Display: the theme (System, Light or Dark, shared by all systems), then the edited
 * system's scale and graphics and the performance overlay.
 */
class DisplayPage(c: SettingsCtx) : Page(c) {
    override val title = "Display"

    private lateinit var scaleHolder: LinearLayout
    private var matchAndroid = true
    private var scalePos = 0
    private val touchWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "kestrel-touch").apply { isDaemon = true } }

    private fun renderScale() {
        scaleHolder.removeAllViews()
        val row = c.ui.slider("Scale", 0, 8, scalePos, { p -> "${100 + p * 25}%" }) { p ->
            scalePos = p
            setScale(1f + p * 0.25f)
        }
        // under Match Android's size the scale is not shown
        if (!matchAndroid) scaleHolder.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(4) })
    }

    private fun setScale(v: Float?) {
        if (c.isActive) { // the previous release reads the global values
            if (v == null) c.prefs.edit().remove("scale").apply() else c.prefs.edit().putFloat("scale", v).apply()
        }
        c.setSystem { it.copy(scale = v) }
        // the running system shows it at once; the others read it when they start
        if (c.isRunning && c.isActive) Compositor.setScale(v ?: androidScale())
    }

    private fun androidScale() = c.host.resources.displayMetrics.density.coerceIn(1f, 3f)

    override fun build() {
        val modes = listOf("system", "light", "dark")
        val theme = c.ui.section("Theme")
        theme.addView(c.kit.segmented(listOf("System", "Light", "Dark"), modes.indexOf(Theme.mode(c.host))) { i -> Theme.setMode(c.host, modes[i]) },
            LinearLayout.LayoutParams(-1, -2).apply { setMargins(c.dp(12), c.dp(8), c.dp(12), c.dp(4)) })
        c.ui.note(theme, "System follows Android's dark mode. Light and Dark stay as chosen. All systems share this.")

        val restart = c.restartRow()
        val display = c.ui.section("Display of ${c.name}")
        val saved = c.info()?.scale ?: 0f
        matchAndroid = saved <= 0f
        scalePos = Math.round(((if (saved > 0f) saved else androidScale()) - 1f) / 0.25f).coerceIn(0, 8)
        c.ui.switch(display, "Match Android's size", "Linux text and windows the size of Android's (${(androidScale() * 100).toInt()}%)", matchAndroid) { on ->
            matchAndroid = on
            if (on) setScale(null) else setScale(1f + scalePos * 0.25f)
            renderScale()
        }
        scaleHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        display.addView(scaleHolder)
        renderScale()
        c.ui.switch(display, "Touch-friendly controls", "Wide scrollbars and larger header-bar buttons in GTK apps. Applies to apps you open from now on. Qt apps are not changed.", c.info()?.touchFriendly ?: false) { on ->
            c.setSystem { it.copy(touchFriendly = on) }
            // one worker, in the order of the taps, each sending the value stored by then: quick toggles cannot arrive swapped
            if (c.isRunning && c.isActive) touchWorker.execute { app.kestrel.linux.window.GuestApps(c.paths).touchFriendly(c.info()?.touchFriendly ?: on) }
        }
        c.ui.switch(display, "Performance overlay", "A small pill with the frame rate and temperature; tap it for details, drag it to a corner", c.prefs.getBoolean("overlay", false)) { on ->
            c.prefs.edit().putBoolean("overlay", on).apply()
        }

        val graphics = c.ui.section("Graphics")
        val detection = GpuDetection.read(c.host)
        lateinit var flatpakRow: android.view.ViewGroup
        lateinit var flatpakSwitch: android.widget.Switch
        lateinit var flatpakSummary: android.widget.TextView
        fun applyFlatpakRow(gpuSetting: Boolean) {
            val st = FlatpakGpuRow.state(gpuSetting, detection)
            flatpakRow.isEnabled = st.enabled
            flatpakRow.isClickable = st.enabled
            flatpakRow.isFocusable = st.enabled
            flatpakSwitch.isEnabled = st.enabled
            flatpakRow.alpha = if (st.enabled) 1f else 0.5f
            flatpakSummary.text = st.summary
            flatpakRow.contentDescription = "GPU for Flatpak apps. " + st.summary
        }
        c.ui.switch(graphics, "GPU rendering", GpuWording.renderingSummary(detection,
            paused = (c.info()?.gpu ?: true) && app.kestrel.linux.session.GpuBreaker.forState(c.paths.stateOf(c.systemId)).isSet), c.info()?.gpu ?: true) { on ->
            val was = c.info()?.gpu ?: true
            // off to on clears this system's crash-loop breaker, so the detected driver is tried again
            app.kestrel.linux.session.GpuBreaker.forState(c.paths.stateOf(c.systemId)).onSwitchChanged(was, on)
            if (c.isActive) c.prefs.edit().putBoolean("gpu", on).apply()
            c.setSystem { it.copy(gpu = on) }
            applyFlatpakRow(on)
            restart.show("GPU rendering ${if (on) "on" else "off"} applies after Restart Linux.")
        }
        flatpakSwitch = c.ui.switch(graphics, "GPU for Flatpak apps",
            FlatpakGpuRow.state(c.info()?.gpu ?: true, detection).summary, c.info()?.flatpakGpu ?: true) { on ->
            c.setSystem { it.copy(flatpakGpu = on) }
            if (c.isRunning) app.kestrel.linux.session.SessionMode.writeFlatpakGpu(c.paths.run, on)
        }
        flatpakRow = flatpakSwitch.parent as android.view.ViewGroup
        flatpakSummary = flatpakRow.findViewWithTag<android.widget.TextView>("kit-summary")
            ?: (flatpakRow.getChildAt(0) as android.view.ViewGroup).getChildAt(1) as android.widget.TextView
        applyFlatpakRow(c.info()?.gpu ?: true)
        c.ui.page.addView(restart.view)
    }
}
