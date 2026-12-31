package app.kestrel.linux.ui.settings

import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.Compositor
import app.kestrel.linux.create.ImageIndex
import app.kestrel.linux.session.AppCatalog
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.session.Systems
import kotlin.concurrent.thread
import app.kestrel.linux.ui.DesktopInstall
import java.io.File

/**
 * Settings → Desktop: XFCE, KDE Plasma or GNOME and the Touch shell switch, of the
 * edited system. A desktop not installed yet is installed in the running Linux ([DesktopInstall])
 * with its percent and MB shown here; while it runs, the other choices and Restart Linux now are
 * disabled with the reason. Cancel is offered while packages download only.
 */
class DesktopPage(c: SettingsCtx) : Page(c) {
    override val title = "Desktop"

    private lateinit var statusBox: LinearLayout
    private lateinit var notice: TextView
    private lateinit var choices: LinearLayout
    private lateinit var shellHolder: LinearLayout
    private lateinit var appsHolder: LinearLayout
    private lateinit var linksHolder: LinearLayout
    private lateinit var restart: RestartRow
    private var failed: DesktopInstall.State.Failed? = null
    private var stopped = false

    private fun installing() = DesktopInstall.running

    /** The running install is this page's system's (a page shows only its own system's progress; others see the reason). */
    private fun mine(s: DesktopInstall.State.Running) = s.system == c.systemId

    private var shownKey = ""
    private var pctView: TextView? = null
    private var detailView: TextView? = null
    private var barView: FrameLayout? = null
    private fun note(t: String) { notice.text = t; notice.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE }

    /**
     * KDE Plasma of a distribution whose KWin (6.8 and newer) finds its GPU only through the render
     * node (Fedora, Arch Linux ARM) cannot start with Kestrel's GPU rendering off, nor on Android's
     * graphics driver (Venus), where the session starts XFCE instead: the reason, or null.
     */
    private fun needsGpu(d: String): String? {
        val info = c.info() ?: return null
        if (!app.kestrel.linux.session.SessionService.plasmaNeedsGpu(d, info.distro)) return null
        if (!info.gpu) return "KDE Plasma needs GPU rendering here. Turn it on in Display, then choose it."
        // Android's graphics driver (Venus) gives KWin no GPU of its own: the session starts XFCE instead
        val gpu = GpuDetection.read(c.host)
        if (!gpu.turnip || gpu.venus) return "KDE Plasma on this system needs a Snapdragon GPU. Choose XFCE or GNOME."
        return null
    }

    /** The image index entry of this system's distribution; null until the index is read, or when it lists none. */
    private var entry: ImageIndex.Image? = null

    private fun family(d: String) = AppCatalog.family(d)

    private fun pick(images: List<ImageIndex.Image>): ImageIndex.Image? {
        val distro = c.info()?.distro?.takeIf { it.isNotBlank() } ?: return null
        return images.firstOrNull { it.distro == distro } ?: images.firstOrNull { family(it.distro) == family(distro) }
    }

    /** Reads the index once per process and source, off the main thread; redraws the choices when the sizes arrive. */
    private fun loadSizes() {
        val base = ImageIndex.source(c.host)
        synchronized(cache) { cache[base] }?.let { entry = pick(it); return }
        thread(name = "kestrel-desktop-sizes") {
            val found = try { ImageIndex.load(base) } catch (_: Exception) { null } ?: return@thread
            synchronized(cache) { cache[base] = found }
            c.onUi { if (!stopped) { entry = pick(found); if (!installing()) renderChoices() } }
        }
    }

    private val APPS_FULL = "apps:full"
    /** The measure is of the desktop the system has now: another choice is another measure. */
    private fun appsKey() = "$APPS_FULL/${Compositor.desktop(c.host, c.systemId)}"

    private fun mbText(mb: Long) = "About ${if (mb >= 1000) "%.1f GB".format(mb / 1000.0) else "$mb MB"} to download"

    /** What the running system still has to download per request target (its dry run), bytes; the index figure is the whole desktop. */
    private val remaining = HashMap<String, Long>()
    private var measuring = false

    /** Asks the running Linux what each missing desktop still downloads (parts already installed here don't count), then redraws. */
    private fun measureRemaining() {
        if (measuring || !c.isRunning || installing()) return
        val todo = listOf("xfce", "plasma", "gnome").filter { !Compositor.desktopInstalled(c.host, c.systemId, it) && target(it) !in remaining }
            .map { target(it) }.toMutableList()
        // the Full apps of the system's current desktop: the guest measures the very set it would download
        if (apps() != "full" && Compositor.hasDesktop(c.host, c.systemId) && appsKey() !in remaining) todo.add(APPS_FULL)
        if (todo.isEmpty()) return
        measuring = true
        thread(name = "kestrel-desktop-remaining") {
            for (t in todo) {
                val b = DesktopInstall.remainingBytes(c.paths, t) ?: continue
                synchronized(remaining) { remaining[if (t == APPS_FULL) appsKey() else t] = b }
                c.onUi { if (!stopped && !installing()) { renderChoices(); renderApps() } }
            }
            measuring = false
        }
    }

    /** The app set this system's desktops are installed with: what Finish install used, `minimal` for older systems. */
    private fun apps() = if (c.info()?.apps == "full") "full" else "minimal"

    /** The request that installs desktop [d] with the system's app set: `NAME`, or `NAME:full`. */
    private fun target(d: String) = if (apps() == "full") "$d:full" else d

    /** What a not yet installed desktop downloads, from the index for this system's distribution (with this system's app set); null when the index has no figure. */
    private fun size(d: String): String? {
        if (Compositor.desktopInstalled(c.host, c.systemId, d)) return null
        // this system's own dry run first: what is installed here already is not downloaded again
        synchronized(remaining) { remaining[target(d)] }?.let { return if (it < 1_000_000) "Less than 1 MB to download" else mbText(it / 1_000_000) }
        val mb = (entry?.desktopSets?.get(d)?.get(apps()) ?: entry?.desktops?.get(d))?.download?.takeIf { it > 0 } ?: return null
        return mbText(mb).replace("About", "Up to")
    }

    /** What the Full apps add to the installed Minimal desktop, MB; null when the index has no figures for it. */
    private fun fullAddsMb(d: String): Long? {
        val sets = entry?.desktopSets?.get(d) ?: return null
        val min = sets["minimal"]?.download ?: return null
        val full = sets["full"]?.download ?: return null
        return (full - min).takeIf { it > 0 }
    }

    /** What Add the Full apps downloads: the running Linux's own dry run when it has answered, else the index's difference (Up to). */
    private fun appsFullText(d: String): String? {
        synchronized(remaining) { remaining[appsKey()] }?.let { return if (it < 1_000_000) "Less than 1 MB to download" else mbText(it / 1_000_000) }
        return fullAddsMb(d)?.let { mbText(it).replace("About", "Up to") }
    }

    private fun renderChoices() {
        choices.removeAllViews()
        val run = DesktopInstall.state as? DesktopInstall.State.Running
        // an app operation refuses the cards with its reason in words; a desktop install only dims them (its card above says why)
        val why = if (run != null && !run.isApp) "Installing ${DesktopNames.of(run.desktop)}${where()}. The choices unlock when it is done." else null
        val appWhy = if (run != null && run.isApp) "${DesktopNames.being(run)}${where()}. Wait until it is done." else null
        // a chosen desktop that is not installed (an unfinished system) is not shown as the current one
        val cur = Compositor.desktop(c.host, c.systemId).takeIf { Compositor.hasDesktop(c.host, c.systemId) } ?: ""
        val opts = listOf(
            SettingsCtx.Opt("xfce", "XFCE", size("xfce")?.let { "Light and quick; works with DeX app windows. $it" } ?: "Light and quick; works with DeX app windows"),
            SettingsCtx.Opt("plasma", "KDE Plasma", size("plasma") ?: "Full KDE desktop, in one window"),
            SettingsCtx.Opt("gnome", "GNOME", size("gnome") ?: "Full GNOME desktop, in one window"),
        ).map { o ->
            val gpu = needsGpu(o.key)
            // the start note only on a card that can be chosen (not one refused for the GPU or an app operation)
            val o2 = if (appWhy != null || gpu != null) o else o.copy(detail = withStart(o.key, o.detail.orEmpty()))
            if (appWhy != null) o2.copy(disabled = appWhy) else if (why != null) o2.copy(busy = why) else gpu?.let { o2.copy(disabled = it) } ?: o2
        }
        c.cards(choices, opts, cur) { d -> choose(d) }
        // the sizes change when the index or the dry run arrives: what a screen reader holds is read again (one text for both)
        choices.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
    }

    /** A desktop not installed yet is downloaded by the running Linux: while this system is stopped its card says so (the note under the cards is easy to miss). */
    private fun withStart(d: String, detail: String): String {
        if (c.isRunning || Compositor.desktopInstalled(c.host, c.systemId, d)) return detail
        val other = Paths.running.takeIf { SessionService.sessionActive && it != c.systemId }
        return if (other != null) "$detail. Not installed: stop ${c.paths.label(other)} first, then start ${c.name} to install it."
        else "$detail. Not installed: start ${c.name} to install it."
    }

    private fun where(): String {
        val r = DesktopInstall.system
        return if (r.isNotEmpty() && r != c.systemId) " in ${c.paths.label(r)}" else ""
    }

    /** Writes the desktop the next session starts and the shell switch. */
    private fun write(d: String, shell: Boolean): Boolean = DesktopInstall.writeDesktop(c.host, c.paths, c.systemId, d, shell)

    private fun pendingCheck() {
        val sess = Compositor.sessionDesktop
        val pending = c.isRunning && sess != null && sess != Compositor.desktopChoice(c.host, c.systemId)
        if (pending) {
            val sh = Compositor.shell(c.host, c.systemId)
            restart.show("${DesktopNames.of(Compositor.desktop(c.host, c.systemId))}${if (sh) " with the Touch shell" else ""} starts after Restart Linux.")
        } else restart.hide()
        restart.block(if ((DesktopInstall.state as? DesktopInstall.State.Running)?.let { mine(it) } == true) "Restart waits until the install has finished." else null)
    }

    /** A card was picked; true when the choice was saved (an install being started keeps the old choice shown). */
    private fun choose(d: String): Boolean {
        if (installing()) return false
        failed = null
        DesktopInstall.clearFailure(c.host, c.systemId)
        if (Compositor.desktopInstalled(c.host, c.systemId, d)) {
            val ok = write(d, c.info()?.shell == true)
            if (!ok) { note("Could not save the choice"); return false }
            note(""); renderShell(); renderApps(); pendingCheck(); renderStatus()
            return true
        }
        if (!c.isRunning) {
            note(if (c.info()?.let { app.kestrel.linux.session.Systems.of(c.host).unfinished(it) } == true)
                "${c.name} has no desktop yet. Finish install on Home installs the one it was made with, or start it and choose here."
            else "Start ${c.name} first: ${DesktopNames.of(d)} is downloaded by the running Linux. Open Home, start it, then choose it here again.")
            return false
        }
        if (!DesktopInstall.start(c.host, c.paths, c.systemId, d, target(d))) { note("${runningNote()} Wait until it is done."); return false }
        note(""); follow()
        return false
    }

    /** Which install is running. */
    private fun runningNote(): String =
        (DesktopInstall.state as? DesktopInstall.State.Running)?.let { "${DesktopNames.being(it)}${where()}." } ?: "A desktop is being installed."

    /** Add the Full apps on a system whose desktop was installed with the Minimal set. */
    private fun renderApps() {
        appsHolder.removeAllViews()
        val d = Compositor.desktop(c.host, c.systemId)
        if (apps() == "full" || !Compositor.hasDesktop(c.host, c.systemId)) return
        val k = c.kit; val t = c.t
        val card = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            background = k.shape(t.surface, 16, t.line3)
            setPadding(c.dp(16), c.dp(16), c.dp(16), c.dp(16))
        }
        card.addView(TextView(c.host).apply { text = "Apps: Minimal"; textSize = 15f; setTextColor(t.text); typeface = android.graphics.Typeface.DEFAULT_BOLD })
        card.addView(k.note("Add more apps: an image viewer, a media player and ${DesktopNames.of(d)}'s own apps (no office suite)." +
            (appsFullText(d)?.let { " $it." } ?: "")), LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(6) })
        val btn = k.outlineButton("Add the Full apps") {
            if (installing()) { note("${runningNote()} Wait until it is done."); return@outlineButton }
            if (!c.isRunning) { note("Start ${c.name} first: the apps are downloaded by the running Linux. Open Home, start it, then add them here."); return@outlineButton }
            failed = null
            DesktopInstall.clearFailure(c.host, c.systemId)
            if (DesktopInstall.start(c.host, c.paths, c.systemId, "apps:full", "apps:full")) { note(""); follow() } else note("${runningNote()} Wait until it is done.")
        }
        // during an install the button is only dimmed, with the reason beside it: no dashed box inside the card
        if (installing()) { btn.isEnabled = false; btn.alpha = 0.45f }
        card.addView(btn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(12) })
        if (installing()) card.addView(k.note("Installing${where()}.").apply { setTextColor(t.muted) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(6) })
        appsHolder.addView(card, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })
    }

    private fun renderShell() {
        shellHolder.removeAllViews()
        val on = c.info()?.shell == true
        val row = c.kit.switchRow("Touch shell",
            "A home screen of big app icons with Home, Apps and Close, instead of the desktop's panel. Works with XFCE, KDE Plasma and GNOME.", on) { v ->
            setShell(c, v, ::note, ::follow, ::renderShell) { pendingCheck() }
        }
        if (installing()) {
            val why = (DesktopInstall.state as? DesktopInstall.State.Running)?.let { if (it.isApp) "${DesktopNames.being(it)}${where()}." else null }
                ?: "Installing ${(DesktopInstall.state as? DesktopInstall.State.Running)?.let { DesktopNames.of(it.desktop) } ?: "a desktop"}${where()}."
            shellHolder.addView(c.kit.disabled(row, why))
        } else shellHolder.addView(row)
    }

    /** Where web and mail links open, for this system; Linux is disabled while the system has no browser of its own. */
    private fun renderLinks() {
        linksHolder.removeAllViews()
        val browser = Systems.hasLinuxBrowser(c.paths.rootfsOf(c.systemId))
        val cur = c.info()?.links ?: "android"
        c.cards(linksHolder, listOf(
            SettingsCtx.Opt("android", "Android", "Links go to the Android app you chose for them"),
            SettingsCtx.Opt("linux", "Linux", "The browser and mail app of ${c.name}",
                disabled = if (browser) null else "No Linux browser is installed"),
        ), if (cur == "linux" && browser) "linux" else "android") { key ->
            c.setSystem { it.copy(links = key) }
            // the running session takes it at once
            if (c.isRunning) Systems.writeLinks(c.paths.run, key)
            true
        }
    }

    private fun mb(b: Long) = "${b / 1_000_000}"

    private fun renderStatus() {
        statusBox.removeAllViews()
        val k = c.kit; val t = c.t
        val s = DesktopInstall.state
        pctView = null; detailView = null; barView = null; activityView = null
        // an app operation is followed on Install apps: here one line says so (and opens it)
        if (s is DesktopInstall.State.Running && mine(s) && s.isApp) {
            statusBox.addView(k.note("${DesktopNames.being(s)} (Install apps).").apply {
                textSize = 14f; setTextColor(t.link)
                minHeight = c.dp(48); gravity = android.view.Gravity.CENTER_VERTICAL
                isClickable = true; isFocusable = true
                contentDescription = "${DesktopNames.being(s)}. Open Install apps"
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                setOnClickListener { c.open("apps") }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(8) })
            return
        }
        if (s is DesktopInstall.State.Running && mine(s)) {
            val name = DesktopNames.of(s.desktop)
            val card = LinearLayout(c.host).apply {
                orientation = LinearLayout.VERTICAL
                background = k.shape(t.warnbg, 16, t.warnline)
                setPadding(c.dp(16), c.dp(16), c.dp(16), c.dp(16))
                isFocusable = true
            }
            card.addView(LinearLayout(c.host).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(TextView(c.host).apply { text = "Installing $name${where()}"; textSize = 15f; setTextColor(t.text); typeface = android.graphics.Typeface.DEFAULT_BOLD }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(c.host).apply { text = "${s.percent}%"; textSize = 15f; setTextColor(t.text); typeface = android.graphics.Typeface.DEFAULT_BOLD; pctView = this })
            })
            val bar = FrameLayout(c.host).apply {
                background = k.shape(t.line, 3)
                barView = this
                contentDescription = "Installing $name, ${s.percent} percent"
                addView(View(c.host).apply { background = k.shape(t.text, 3) }, FrameLayout.LayoutParams(0, c.dp(6)).also { barFill = it })
            }
            card.addView(bar, LinearLayout.LayoutParams(-1, c.dp(6)).apply { topMargin = c.dp(10) })
            bar.post { barFill?.width = bar.width * s.percent / 100; (bar.getChildAt(0)).layoutParams = barFill }
            card.addView(DesktopInstall.activityView(c.host, t, s.activity).also { activityView = it }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })
            card.addView(k.note(detailText(s)).apply { setTextColor(t.muted); detailView = this }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
            when {
                DesktopInstall.cancelling -> card.addView(k.note("Cancelling…").apply { setTextColor(t.text2) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
                s.cancellable -> card.addView(k.outlineButton("Cancel install") { DesktopInstall.cancel(c.paths); follow() },
                    LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
                s.phase == "download" -> card.addView(k.note("This Linux cannot cancel a download; it finishes by itself").apply { setTextColor(t.text2) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
                else -> card.addView(k.note("Finishing; this cannot be cancelled").apply { setTextColor(t.text2) }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
            }
            statusBox.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(8) })
            return
        }
        failed?.let { f ->
            val card = LinearLayout(c.host).apply {
                orientation = LinearLayout.VERTICAL
                background = k.shape(t.surface, 16, t.dangerline)
                setPadding(c.dp(16), c.dp(16), c.dp(16), c.dp(16))
            }
            card.addView(TextView(c.host).apply { text = "Could not install ${DesktopNames.of(f.desktop)}"; textSize = 15f; setTextColor(t.danger); typeface = android.graphics.Typeface.DEFAULT_BOLD; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
            // newer guests send a whole sentence with the MB reached and the log path; older ones a raw apt line
            val stays = "Nothing was changed; ${DesktopNames.of(Compositor.desktop(c.host, c.systemId))} stays your desktop."
            val note = if (f.reason.contains("Details:")) f.reason.substringBefore(" Details:") + " " + stays + " Details:" + f.reason.substringAfter(" Details:")
                else (if (f.done > 0) "It stopped at ${mb(f.done)} MB: " else "") + f.reason.ifBlank { "apt failed" } + " " + stays + " Details are in /var/log/kestrel/desktop-install.log."
            card.addView(k.note(note).apply { setTextColor(t.muted) },
                LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(6) })
            card.addView(k.primaryButton("Try again") {
                failed = null
                DesktopInstall.clearFailure(c.host, c.systemId)
                // the whole request again (`plasma:full` keeps the Full apps); an older record without one falls back to the desktop's name
                val pkg = f.pkg.ifEmpty { if (f.desktop.endsWith("-apps")) "touch" else f.desktop.removeSuffix("-apps") }
                if (c.isRunning && DesktopInstall.start(c.host, c.paths, c.systemId, f.desktop.substringBefore(':'), pkg, adopt = f.desktop == "touch")) follow()
                else { note("Start ${c.name} first, then try again."); renderStatus() }
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
            statusBox.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = c.dp(8) })
        }
    }
    private var barFill: FrameLayout.LayoutParams? = null
    /** The card's package-manager line. */
    private var activityView: TextView? = null

    private fun detailText(s: DesktopInstall.State.Running) = when (s.phase) {
        "download" -> (if (s.total > 0) "Downloading ${mb(s.done)} of ${mb(s.total)} MB. " else "Downloading. ") +
            "It keeps going while Linux runs, also if you leave Kestrel. The choices below unlock when it is done."
        else -> "Installing the packages. It keeps going while Linux runs, also if you leave Kestrel. The choices below unlock when it is done."
    }

    /** Updates the card's figures without rebuilding it (focus and TalkBack position stay). */
    private fun updateProgress(s: DesktopInstall.State.Running) {
        pctView?.text = "${s.percent}%"
        detailView?.text = detailText(s)
        activityView?.let { it.text = s.activity; it.visibility = if (s.activity.isEmpty()) View.GONE else View.VISIBLE }
        barView?.let { b ->
            b.contentDescription = "Installing ${DesktopNames.of(s.desktop)}, ${s.percent} percent"
            barFill?.let { it.width = b.width * s.percent / 100; b.getChildAt(0)?.layoutParams = it }
        }
    }

    private fun redraw() { renderLinks(); renderStatus(); renderChoices(); renderApps(); renderShell(); pendingCheck(); measureRemaining() }

    /** Follows the install (also one started before this screen was recreated). The result is applied by [DesktopInstall]. */
    private fun follow() {
        if (stopped) return
        c.ticker.removeCallbacksAndMessages(null)
        // the shared state is Idle once an operation ends; a desktop install's result waits in its own field until a page shows it
        val s = DesktopInstall.state.let { st -> if (st is DesktopInstall.State.Idle) DesktopInstall.desktopResult ?: st else st }
        val key = when (s) {
            is DesktopInstall.State.Running -> "run/${s.system}/${s.phase}/${s.cancellable}/${DesktopInstall.cancelling}/${s.desktop}"
            is DesktopInstall.State.Done -> "done/${s.system}"
            is DesktopInstall.State.Failed -> "failed/${s.system}"
            DesktopInstall.State.Idle -> "idle"
        }
        when (s) {
            is DesktopInstall.State.Running -> {
                if (key != shownKey || (mine(s) && !s.isApp && pctView == null)) { shownKey = key; redraw() } else if (mine(s) && !s.isApp) updateProgress(s)
                c.ticker.postDelayed({ follow() }, 700)
            }
            is DesktopInstall.State.Done -> {
                if (s.system == c.systemId) {
                    DesktopInstall.acknowledge()
                    if (c.isRunning) {
                        val apps = s.desktop.startsWith("apps")
                        note("${DesktopNames.of(s.desktop).replaceFirstChar { it.uppercase() }} ${if (apps) "are" else "is"} installed. Restart Linux to use ${if (apps) "them" else "it"}.")
                        // the text goes once Linux has restarted (a new session)
                        val session = SessionService.startCount
                        fun clearWhenRestarted() {
                            if (stopped) return
                            if (SessionService.startCount != session || !c.isRunning) note("")
                            else c.ticker.postDelayed({ clearWhenRestarted() }, 1000)
                        }
                        c.ticker.postDelayed({ clearWhenRestarted() }, 1000)
                    }
                }
                shownKey = key; redraw()
                c.ticker.postDelayed({ idleTick() }, IDLE_TICK_MS)
            }
            is DesktopInstall.State.Failed -> {
                if (s.system == c.systemId) { DesktopInstall.acknowledge(); failed = s }
                shownKey = key; redraw()
                c.ticker.postDelayed({ idleTick() }, IDLE_TICK_MS)
            }
            DesktopInstall.State.Idle -> { shownKey = key; redraw(); c.ticker.postDelayed({ idleTick() }, IDLE_TICK_MS) }
        }
    }

    /** While nothing runs: adopts an operation the terminal command started (within 2 s), else looks again later. */
    private fun idleTick() {
        if (stopped) return
        DesktopInstall.observe(c.host, c.paths, c.systemId)
        val result = DesktopInstall.desktopResult
        val mineResult = (result as? DesktopInstall.State.Done)?.system == c.systemId || (result as? DesktopInstall.State.Failed)?.system == c.systemId
        if (DesktopInstall.state != DesktopInstall.State.Idle || mineResult) follow() else c.ticker.postDelayed({ idleTick() }, IDLE_TICK_MS)
    }

    override fun build() {
        val sec = c.bare("Desktop")
        // a first-start install that failed while Settings was closed
        c.info()?.installFailure?.let { f -> failed = DesktopInstall.State.Failed(f.desktop, f.reason, f.done, c.systemId) }
        statusBox = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        sec.addView(statusBox, LinearLayout.LayoutParams(-1, -2))
        notice = c.ui.note("").apply { visibility = View.GONE }
        sec.addView(notice)
        choices = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        sec.addView(choices, LinearLayout.LayoutParams(-1, -2))
        appsHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        sec.addView(appsHolder, LinearLayout.LayoutParams(-1, -2))
        shellHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        sec.addView(shellHolder, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(12) })

        restart = c.restartRow()
        sec.addView(restart.view)
        sec.addView(c.ui.note("KDE Plasma and GNOME run their own window manager inside Kestrel's desktop window, so DeX app windows are off while one runs without the Touch shell. " +
            "Installing a desktop also makes its apps available in XFCE."))
        val links = c.bare("Open web and mail links in")
        linksHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        links.addView(linksHolder, LinearLayout.LayoutParams(-1, -2))
        loadSizes()
        measureRemaining()
        DesktopInstall.observe(c.host, c.paths, c.systemId)
        follow()
    }

    override fun onResume() {
        if (stopped || !::statusBox.isInitialized) return
        DesktopInstall.observe(c.host, c.paths, c.systemId)
        follow()
    }
    override fun onDestroy() { stopped = true; c.ticker.removeCallbacksAndMessages(null) }

    companion object {
        private val cache = HashMap<String, List<ImageIndex.Image>>()
        private const val IDLE_TICK_MS = 2000L

        /**
         * Turns the Touch shell of the edited system on or off (the Desktop page's switch, the Windows
         * page's suggestion). Turning it on where `kestrel-desktopd check touch` would fail (the
         * shell's files are missing: Fedora, Arch) installs what it needs first.
         * [onChange] runs after the switch is saved, [follow] after an install was started.
         */
        fun setShell(c: SettingsCtx, on: Boolean, note: (String) -> Unit, follow: () -> Unit, redraw: () -> Unit, onChange: () -> Unit) {
            val cur = Compositor.desktop(c.host, c.systemId)
            if (on && !Compositor.desktopInstalled(c.host, c.systemId, "touch")) {
                if (!c.isRunning) {
                    note("Start ${c.name} first: the Touch shell is downloaded by the running Linux. Open Home, start it, then turn this on again.")
                } else if (!DesktopInstall.start(c.host, c.paths, c.systemId, "touch", adopt = true)) note(
                    (DesktopInstall.state as? DesktopInstall.State.Running)?.let { DesktopNames.being(it) +
                        (DesktopInstall.system.takeIf { s -> s != c.systemId }?.let { s -> " in ${c.paths.label(s)}" } ?: "") + ". Wait until it is done." } ?: "A desktop is being installed already.")
                else { note("Installing the Touch shell…"); follow() }
                redraw()
                return
            }
            if (DesktopInstall.writeDesktop(c.host, c.paths, c.systemId, cur, on)) note("") else note("Could not save the choice")
            onChange()
        }
    }
}

/** Display names of the desktops. */
object DesktopNames {
    /** "GIMP is being installed" / "removed" / "patched", for the running operation [s] (a desktop is always installed). */
    fun being(s: DesktopInstall.State.Running) = "${of(s.desktop)} ${if (s.isMulti) "are" else "is"} being ${when (s.op) { "remove" -> "removed"; "patch" -> "patched"; else -> "installed" }}"

    fun of(d: String) = if (d.startsWith("app:")) AppCatalog.nameOf(d.removePrefix("app:")) else if (d.startsWith("multi:")) "${DesktopInstall.multiIds(d).size} apps" else when (d.removeSuffix("-apps").substringBefore(':')) { "xfce" -> "XFCE"; "plasma" -> "KDE Plasma"; "gnome" -> "GNOME"; "touch" -> "the Touch shell"; "apps" -> "the Full apps"; "finish" -> "the desktop"; else -> d }
}
