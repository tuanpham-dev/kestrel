package app.kestrel.linux.home

import app.kestrel.linux.BuildConfig
import app.kestrel.linux.session.GuestDesktop
import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import app.kestrel.linux.Compositor
import app.kestrel.linux.create.CreateService
import app.kestrel.linux.create.CreatingActivity
import app.kestrel.linux.create.WizardActivity
import app.kestrel.linux.desktop.DesktopActivity
import app.kestrel.linux.ext.PcShare
import app.kestrel.linux.install.Installer
import app.kestrel.linux.session.Maintenance
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.RootMode
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.session.SystemInfo
import app.kestrel.linux.session.Supervisor
import app.kestrel.linux.session.Systems
import app.kestrel.linux.ui.DesktopInstall
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.SettingsActivity
import app.kestrel.linux.ui.Theme
import java.io.File
import kotlin.concurrent.thread

/**
 * Home: one card per Linux system with its state and actions, the
 * overflow menu (Settings, Remove system), the empty state and the storage footer. Kestrel's
 * launcher activity: with a Linux session running it opens the desktop instead. A card
 * grid on a tablet, one column under 600 dp.
 */
class HomeActivity : Activity() {
    private lateinit var paths: Paths
    private lateinit var k: Kit
    private lateinit var t: Theme.Tokens
    private val ui = Handler(Looper.getMainLooper())
    private var content: FrameLayout? = null
    private var dialog: Dialog? = null

    /** Disk use per system ID, in bytes, measured in the background (the footer, and what Remove frees). */
    private var sizes: Map<String, Long> = emptyMap()
    private var measured = false
    private var measuring = false

    private val observer: (Supervisor.State) -> Unit = { ui.post { render() } }
    /** The extension started, changed or ended: the card's state line follows. */
    private val extensionEvents: (String, String) -> Unit = { _, _ -> render() }
    /** Ticks only while a creation runs here (its progress is in the metadata); the last one shows the end. */
    private var ticking = false
    private val tick = object : Runnable {
        override fun run() {
            render()
            if (CreateService.anyRunning()) ui.postDelayed(this, 1000) else ticking = false
        }
    }

    private fun ensureTick() {
        if (!ticking && CreateService.anyRunning()) { ticking = true; ui.removeCallbacks(tick); ui.postDelayed(tick, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        readDebugExtras(intent)
        if (SessionService.sessionActive && !debugStay && fromLauncher(intent)) { openLauncherTarget(); return }
        paths = Paths(this)
        Theme.listen(this) { render(true) }
        // swaps the app was killed in the middle of come back first, and orphaned metadata goes
        // (not while a backup, install, restore or creation works: one shared guard with the desktop)
        thread(name = "kestrel-home-recover") { if (Installer.recoverAtStart(paths)) ui.post { render() } }
        render()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        readDebugExtras(intent)
        if (::paths.isInitialized) render()
        if (SessionService.sessionActive && !debugStay && fromLauncher(intent)) openLauncherTarget()
    }

    /** A running session opens its desktop; while Finish install runs it has none to show, so Creating opens. */
    private fun openLauncherTarget() {
        val finishing = CreateService.runningSystem(this)?.takeIf { it.create == null }
        if (finishing == null) { openDesktop(); return }
        startActivity(Intent(this, CreatingActivity::class.java).putExtra("id", finishing.id).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    /** Only the launcher icon sends a running session to its desktop; the quick menu's header and Settings open Home itself. */
    private fun fromLauncher(i: Intent?) = i?.action == Intent.ACTION_MAIN

    override fun onStart() {
        super.onStart()
        if (!::paths.isInitialized) return
        SessionService.observe(observer)
        PcShare.instance.addListener(extensionEvents)
        render()
        measure()
        ui.removeCallbacks(tick); ticking = false
        ensureTick()
    }

    override fun onStop() {
        if (::paths.isInitialized) SessionService.unobserve(observer)
        PcShare.instance.removeListener(extensionEvents)
        ui.removeCallbacks(tick); ticking = false
        dialog?.dismiss(); dialog = null
        super.onStop()
    }

    /**
     * Home leaves the stack when it opens the desktop: the desktop's quick menu opens Home again
     * (singleTask), which would otherwise clear the desktop out of the task, and Back from that
     * Home must return to the desktop.
     */
    private fun openDesktop() {
        // while the extension shows the desktop, the system opens the extension's page
        val ext = PcShare.instance
        val target = ext.page?.takeIf { ext.sharing } ?: DesktopActivity::class.java
        startActivity(Intent(this, target).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    // ---- model

    private enum class S { Creating, Interrupted, Installing, Unfinished, Starting, Running, Stopping, Stopped, Failed }

    private class Card(val info: SystemInfo, val state: S, val reason: String? = null, val log: String? = null, val startAgain: Boolean = false)

    /** A debuggable build can show the empty state without touching the systems: intent extra `empty`. */
    private var debugEmpty = false
    /** Extra `stay`: Home is shown even while a session runs (to look at the Running card). */
    private var debugStay = false
    private fun readDebugExtras(i: Intent?) {
        debugStay = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && i?.getBooleanExtra("stay", false) == true
        debugEmpty = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0 && i?.getBooleanExtra("empty", false) == true
    }

    /** What a card shows that comes from files (passwd, the desktop file, root mode's marker): read off the UI thread. */
    private data class Facts(val subtitle: String, val root: Boolean, val others: String, val user: String, val intr: String?, val rootNote: String?)

    private class Snap(val cards: List<Card>, val facts: Map<String, Facts>, val free: Long, val total: Long)

    private var facts: Map<String, Facts> = emptyMap()
    private var freeBytes = 0L
    private var totalBytes = 1L
    private var gen = 0
    private var shown: String? = null
    /** The Creating line and bar of each card being created, updated in place while the rest of the screen stays. */
    private val progressViews = HashMap<String, Pair<TextView, ProgressBar?>>()

    private fun load(): Snap {
        // the active system gone (removed by hand, or removed here): another installed one takes its place
        if (!paths.isInstalled() && !SessionService.sessionActive) paths.installed().firstOrNull()?.let { paths.select(it) }
        val list = cards()
        val f = list.associate { c ->
            val i = c.info
            i.id to if (c.making) Facts(computeSubtitle(i), false, "", "", null, null) else Facts(
                computeSubtitle(i), RootMode.enabled(this, i.id), otherDesktops(i), paths.desktopUser(i.id), computeInterrupted(i), computeRootNote(i),
            )
        }
        return Snap(list, f, paths.files.usableSpace, paths.files.totalSpace.coerceAtLeast(1))
    }

    private fun cards(): List<Card> {
        if (debugEmpty) return emptyList()
        val st = SessionService.state
        val on = SessionService.stateSystem
        val systems = Systems.of(this)
        val list = systems.list()
        return list.map { i ->
            val own = on == i.id
            when {
                // an unfinished creation nobody runs (the process was ended meanwhile) is Interrupted
                i.create != null -> if (CreateService.interrupted(i)) Card(i, S.Interrupted) else Card(i, S.Creating, reason = i.create.error.takeIf { !CreateService.isRunning(i.id) })
                // Finish install runs: Installing desktop, whatever its headless session says
                CreateService.isRunning(i.id) -> Card(i, S.Installing)
                own && st is Supervisor.State.Starting -> Card(i, S.Starting)
                // what Linux says about its desktop (session-state): none is an unfinished system, failed shows its reason;
                // no answer (an older bundle) leaves the card as before
                own && st is Supervisor.State.Running && GuestDesktop.read(paths) == GuestDesktop.None -> Card(i, S.Unfinished)
                own && st is Supervisor.State.Running && GuestDesktop.read(paths) is GuestDesktop.Failed ->
                    Card(i, S.Failed, (GuestDesktop.read(paths) as GuestDesktop.Failed).reason)
                own && st is Supervisor.State.Running -> Card(i, S.Running)
                own && st is Supervisor.State.Stopping -> Card(i, S.Stopping)
                own && st is Supervisor.State.Failed -> Card(i, S.Failed, st.reason, st.log)
                // the chosen desktop is not installed: Finish install, not Start
                systems.unfinished(i) -> Card(i, S.Unfinished)
                // the system a failed switch stopped offers to start again
                else -> Card(i, S.Stopped, startAgain = switchedFrom == i.id && st is Supervisor.State.Failed && on != i.id)
            }
        }
    }

    private val Card.making get() = state == S.Creating || state == S.Interrupted || state == S.Installing
    /** A creation that stopped (failed or interrupted): nothing runs for it, so its card offers Remove. */
    private val Card.stoppedCreation get() = state == S.Interrupted || (state == S.Creating && reason != null)

    private fun anyRunning(c: List<Card>) = c.any { it.state == S.Running || it.state == S.Starting || it.state == S.Stopping || it.state == S.Installing }

    // ---- screen

    /** Loads the model on a background thread, then shows it if it changed (a signature check, like the Creating screen). */
    private fun render(force: Boolean = false) {
        if (!::paths.isInitialized || isFinishing || isDestroyed) return
        if (force) shown = null
        val g = ++gen
        thread(name = "kestrel-home-load") {
            val snap = try { load() } catch (e: Exception) { null }
            if (snap != null) ui.post { if (g == gen) apply(snap) }
        }
    }

    private fun apply(snap: Snap) {
        if (isFinishing || isDestroyed) return
        t = Theme.tokens(this)
        val sig = listOf(
            snap.cards.map { c ->
                // a creation's byte counts are updated in place below, not by rebuilding the card
                val i = c.info.copy(create = c.info.create?.copy(done = 0, total = if (c.info.create.total > 0) 1 else 0))
                "$i|${c.state}|${c.reason}|${c.log}|${c.startAgain}"
            },
            snap.facts, sizes, measured, snap.free shr 20, resources.configuration.screenWidthDp, t.dark, t.accent, debugEmpty,
        ).joinToString("#")
        if (sig == shown && content != null) {
            for (c in snap.cards) if (c.making) progressViews[c.info.id]?.let { (line, bar) ->
                line.text = creatingLine(c.info)
                bar?.progress = permille(c.info)
            }
            ensureTick()
            return
        }
        shown = sig
        facts = snap.facts; freeBytes = snap.free; totalBytes = snap.total
        progressViews.clear()
        val scrollY = (content?.let { findScroll(it) })?.scrollY ?: 0
        k = Kit(this, t)
        val phone = resources.configuration.screenWidthDp < 600
        val list = snap.cards
        window.setBackgroundDrawable(ColorDrawable(t.bg))
        val px = if (phone) 16 else 40
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(header(phone))

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            if (phone) setPadding(k.dp(px), k.dp(8), k.dp(px), k.dp(104)) // the button's real height is added below
            else setPadding(k.dp(px), k.dp(36), k.dp(px), k.dp(28))
        }
        if (phone) body.addView(text("Linux systems", 28f, t.text, true), lp(-2, -2).apply { topMargin = k.dp(4); bottomMargin = k.dp(14) })
        else body.addView(titleRow(), lp(-1, -2).apply { bottomMargin = k.dp(24) })

        if (list.isEmpty()) {
            body.addView(emptyState(phone), LinearLayout.LayoutParams(-1, 0, 1f))
        } else {
            val run = anyRunning(list)
            if (phone) {
                for (c in list) body.addView(phoneCard(c, run), lp(-1, -2).apply { bottomMargin = k.dp(14) })
            } else {
                val cols = if (resources.configuration.screenWidthDp >= 1000) 3 else 2
                list.chunked(cols).forEach { row ->
                    body.addView(LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        isBaselineAligned = false
                        for (i in 0 until cols) {
                            if (i < row.size) addView(card(row[i], run), LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = k.dp(20) })
                            else addView(View(this@HomeActivity), LinearLayout.LayoutParams(0, 0, 1f).apply { leftMargin = k.dp(20) })
                        }
                    }, lp(-1, -2).apply { bottomMargin = k.dp(20) })
                }
                body.addView(addAnother(), lp(-1, -2).apply { bottomMargin = k.dp(4) })
            }
        }
        if (list.isNotEmpty() || !phone) body.addView(View(this), LinearLayout.LayoutParams(-1, 0, if (list.isEmpty()) 0f else 1f))
        body.addView(footer(phone), lp(-1, -2).apply { topMargin = k.dp(if (phone) 6 else 20); if (phone) bottomMargin = k.dp(16) })  // the New system button floats over the bottom: the storage line stays clear of it

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body, ViewGroup.LayoutParams(-1, -2))
        }
        col.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        val root = FrameLayout(this)
        root.addView(col, FrameLayout.LayoutParams(-1, -1))
        if (phone) root.addView(fab().also { f ->
            // the last card clears the button: list bottom padding = the button's height + its margin + a gap
            f.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
                val want = (bottom - top) + k.dp(24 + 16)
                if (body.paddingBottom != want) body.setPadding(body.paddingLeft, body.paddingTop, body.paddingRight, want)
            }
        }, FrameLayout.LayoutParams(-2, k.dp(56), Gravity.BOTTOM or Gravity.END).apply { rightMargin = k.dp(16); bottomMargin = k.dp(24) })
        root.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            WindowInsets.CONSUMED
        }
        content = root
        setContentView(root)
        if (scrollY > 0) root.post { findScroll(root)?.scrollTo(0, scrollY) }
        ensureTick()
        window.insetsController?.setSystemBarsAppearance(
            if (t.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
    }

    private fun findScroll(v: View): ScrollView? {
        if (v is ScrollView) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findScroll(v.getChildAt(i))?.let { return it }
        return null
    }

    private fun header(phone: Boolean): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (phone) setPadding(k.dp(16), k.dp(16), k.dp(16), k.dp(8))
        else {
            setPadding(k.dp(40), k.dp(20), k.dp(40), k.dp(20))
            background = LayerBottomLine(t.divider, k.dp(1))
        }
        addView(View(this@HomeActivity).apply { background = Ui.Logo(t.accent, t.text) }, lp(k.dp(if (phone) 28 else 32), k.dp(if (phone) 28 else 32)).apply { rightMargin = k.dp(if (phone) 10 else 12) })
        addView(text("Kestrel", if (phone) 22f else 24f, t.text, true).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(Ui.iconButton(k, Ui.Icon.Kind.GEAR, "Settings", 48, 22, t.chip, t.text2) { startActivity(Intent(this@HomeActivity, SettingsActivity::class.java)) })
    }

    private fun titleRow(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.BOTTOM
        addView(LinearLayout(this@HomeActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Linux systems", 34f, t.text, true).apply { isAccessibilityHeading = true })
            addView(text("Each system keeps its own files, apps and desktop. One runs at a time.", 15f, t.muted), lp(-2, -2).apply { topMargin = k.dp(6) })
        }, LinearLayout.LayoutParams(0, -2, 1f))
        addView(Ui.pill(k, "New system", Ui.Kind.Primary, 48, 22, Ui.Icon.Kind.PLUS) { newSystem() })
    }

    private fun fab(): View = Ui.pill(k, "New system", Ui.Kind.Primary, 56, 22, Ui.Icon.Kind.PLUS) { newSystem() }.apply {
        elevation = k.dpf(6)
    }

    private fun openCreating(i: SystemInfo) = startActivity(Intent(this, CreatingActivity::class.java).putExtra("id", i.id))

    private fun newSystem() {
        // one creation at a time: say which one runs
        CreateService.runningSystem(this)?.let { notice("A system is being created", "“${it.name}” is being created. Start another when it has finished."); return }
        startActivity(Intent(this, WizardActivity::class.java))
    }

    private fun emptyState(phone: Boolean): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(k.dp(if (phone) 8 else 0), 0, k.dp(if (phone) 8 else 0), k.dp(if (phone) 80 else 40))
        addView(View(this@HomeActivity).apply { background = Ui.Logo(t.accent, t.text) }, lp(k.dp(if (phone) 64 else 72), k.dp(if (phone) 64 else 72)))
        addView(text("No Linux system yet", if (phone) 22f else 26f, t.text, true).apply { gravity = Gravity.CENTER; isAccessibilityHeading = true }, lp(-2, -2).apply { topMargin = k.dp(14) })
        addView(text(
            if (phone) "Pick a distribution and a desktop; Kestrel downloads, checks and sets it up. About 400 MB for Debian with XFCE."
            else "Pick a distribution and a desktop; Kestrel downloads it, checks it and sets it up. About 400 MB for Debian with XFCE.",
            15f, t.muted,
        ).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.3f) }, LinearLayout.LayoutParams(if (phone) -1 else k.dp(460), -2).apply { topMargin = k.dp(14) })
        if (!phone) addView(Ui.pill(k, "Create your first system", Ui.Kind.Primary, 52, 26, null, 16f) { newSystem() }, lp(-2, -2).apply { topMargin = k.dp(14) })
    }

    private fun addAnother(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(k.dp(24), k.dp(22), k.dp(24), k.dp(22))
        background = RippleDrawable(ColorStateList.valueOf((t.text and 0xFFFFFF) or 0x22000000), k.shape(0, 20, t.line2, 2, dash = true), k.shape(-1, 20))
        isClickable = true; isFocusable = true
        contentDescription = "Add another system. " + HomeText.ADD_ANOTHER
        setOnClickListener { newSystem() }
        addView(View(this@HomeActivity).apply {
            background = LayerIcon(k.shape(t.surface2, 22), Ui.Icon(Ui.Icon.Kind.PLUS, t.accent, k.dp(20)))
        }, lp(k.dp(44), k.dp(44)).apply { rightMargin = k.dp(16) })
        addView(LinearLayout(this@HomeActivity).apply {
            orientation = LinearLayout.VERTICAL
            addView(text("Add another system", 15f, t.text, true))
            addView(text(HomeText.ADD_ANOTHER, 13f, t.muted), lp(-2, -2).apply { topMargin = k.dp(2) })
        })
    }

    // ---- cards

    private fun distroLabel(i: SystemInfo): String = Ui.distroLabel(i)

    private fun desktopName(d: String) = when (d) { "plasma" -> "KDE Plasma"; "gnome" -> "GNOME"; else -> "XFCE" }

    private fun subtitle(i: SystemInfo): String = facts[i.id]?.subtitle ?: distroLabel(i)

    private fun computeSubtitle(i: SystemInfo): String {
        val desktop = desktopName(Compositor.desktop(this, i.id)) + if (i.shell) " · Touch shell" else ""
        return distroLabel(i) + " · " + desktop
    }

    private fun tile(i: SystemInfo, size: Int, radius: Int, sp: Float): View {
        val d = i.distro.lowercase()
        val (bg, ink) = when {
            d.startsWith("debian") -> t.tintD to t.inkD
            d.startsWith("ubuntu") -> t.tintU to t.inkU
            d.startsWith("fedora") -> t.tintF to t.inkF
            d.startsWith("arch") -> t.tintA to t.inkA
            else -> t.surface2 to t.text2
        }
        // the distribution's logo on a white tile; one without a logo keeps its letter
        val logo = Ui.distroLogo(i.distro)
        if (logo != 0) return Ui.logoTile(k, logo, size, 9, radius)
        val letter = (distroLabel(i).firstOrNull() ?: i.name.firstOrNull() ?: '?').uppercaseChar().toString()
        return text(letter, sp, ink, true).apply {
            gravity = Gravity.CENTER
            background = k.shape(bg, radius)
            layoutParams = lp(k.dp(size), k.dp(size))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun pillLabel(c: Card, interrupted: Boolean): View {
        val (label, fill, ink, line) = when (c.state) {
            S.Running -> Quad(PcShare.instance.runningLabel?.takeIf { PcShare.instance.sharing } ?: "Running", t.okbg, t.ok, 0)
            S.Starting -> Quad("Starting…", t.pill, t.text3, 0)
            S.Stopping -> Quad("Stopping…", t.pill, t.text3, 0)
            S.Failed -> Quad("Failed to start", t.surface2, t.danger, t.dangerline)
            S.Interrupted -> Quad("Interrupted", t.warnbg, t.text2, t.warnline)
            S.Installing -> Quad("Installing desktop", t.sel, t.text, 0)
            S.Unfinished -> Quad("Not finished", t.warnbg, t.text2, t.warnline)
            S.Creating -> if (c.reason != null) Quad("Creating failed", t.surface2, t.danger, t.dangerline) else Quad("Creating", t.sel, t.text, 0)
            S.Stopped -> if (interrupted) Quad("Interrupted", t.warnbg, t.text2, t.warnline) else Quad("Stopped", t.pill, t.text3, 0)
        }
        return text(label, 12f, ink, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(k.dp(10), k.dp(5), k.dp(10), k.dp(5))
            background = k.shape(fill, 12, line)
            if (c.state == S.Running) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ink); setSize(k.dp(7), k.dp(7)) }, null, null, null)
                compoundDrawablePadding = k.dp(6)
            }
        }
    }

    private data class Quad(val a: String, val b: Int, val c: Int, val d: Int)

    private fun interrupted(i: SystemInfo): String? = facts[i.id]?.intr

    private fun computeInterrupted(i: SystemInfo): String? = when {
        RootMode.converting(this, i.id) ->
            "A switch " + (if (RootMode.pendingToRoot(this, i.id)) "to" else "from") + " root mode is waiting. It finishes at the next start."
        i.pendingDesktop != null -> "Installing ${desktopName(i.pendingDesktop)} is waiting. It finishes at the next start."
        // the chosen desktop is not installed yet
        Systems.of(this).unfinished(i) -> "${desktopName(Compositor.desktop(this, i.id))} is not installed yet. Finish install downloads it" +
            (if (i.apps == "full") " with the Full apps." else ".") + (i.installFailure?.let { " The last try stopped: ${it.reason}" } ?: "")
        else -> null
    }

    /** Root was asked for in the wizard and refused, and the system still runs in normal mode. */
    private fun rootNote(i: SystemInfo): String? = facts[i.id]?.rootNote

    private fun computeRootNote(i: SystemInfo): String? =
        if (i.rootRefused && !RootMode.enabled(this, i.id)) "Created in normal mode: Android refused root access when this system was created." else null

    private fun otherDesktops(i: SystemInfo): String {
        val cur = Compositor.desktop(this, i.id)
        val names = listOf("xfce", "plasma", "gnome").filter { it != cur && Compositor.desktopInstalled(this, i.id, it) }.map { desktopName(it) }
        return if (names.isEmpty()) "None" else names.joinToString(", ")
    }

    private fun detail(label: String, value: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(text(label, 13f, t.muted2))
        addView(text(value, 13f, t.text), lp(-2, -2).apply { topMargin = k.dp(2) })
    }

    private fun card(c: Card, anyRun: Boolean): View {
        val i = c.info
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(k.dp(24), k.dp(24), k.dp(24), k.dp(24))
            val line = when (c.state) { S.Running -> t.okline; S.Failed -> t.dangerline; else -> t.line3 }
            background = k.shape(t.surface, 20, line)
        }
        val intr = interrupted(i)
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tile(i, 48, 14, 20f), lp(k.dp(48), k.dp(48)).apply { rightMargin = k.dp(12) })
            addView(LinearLayout(this@HomeActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(i.name, 18f, t.text, true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(text(subtitle(i), 13f, t.muted), lp(-2, -2).apply { topMargin = k.dp(2) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillLabel(c, intr != null), lp(-2, -2).apply { leftMargin = k.dp(8) })
        })
        if (c.making) {
            col.addView(creatingBlock(i), lp(-1, -2).apply { topMargin = k.dp(18) })
        } else {
            col.addView(android.widget.GridLayout(this).apply {
                columnCount = 2
                fun add(v: View, cIdx: Int, r: Int) = addView(v, android.widget.GridLayout.LayoutParams(
                    android.widget.GridLayout.spec(r), android.widget.GridLayout.spec(cIdx, 1f),
                ).apply { width = 0; setMargins(0, if (r == 0) 0 else k.dp(10), if (cIdx == 0) k.dp(16) else 0, 0) })
                val f = facts[i.id]
                // no root mode in the Google Play variant: no Mode detail there
                var n = 0
                fun slot(v: View) { add(v, n % 2, n / 2); n++ }
                if (!BuildConfig.PLAY) slot(detail("Mode", if (f?.root == true) "Root" else "Normal (no root)"))
                slot(detail("Graphics", if (i.gpu) "GPU" else "Software"))
                slot(detail("Other desktops", f?.others ?: "None"))
                slot(detail("User", f?.user ?: "kestrel"))
            }, lp(-1, -2).apply { topMargin = k.dp(18) })
            val note = when {
                c.state == S.Failed -> listOfNotNull(c.reason, c.log?.let { "Log: $it" }).joinToString("\n")
                intr != null -> intr
                else -> rootNote(i)
            }
            if (note != null) col.addView(text(note, 13f, if (c.state == S.Failed) t.danger else t.text2).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(14) })
        }
        col.addView(actions(c, anyRun, false), lp(-1, -2).apply { topMargin = k.dp(18) })
        return col
    }

    private fun phoneCard(c: Card, anyRun: Boolean): View {
        val i = c.info
        val full = c.state != S.Stopped || interrupted(i) != null || rootNote(i) != null
        if (!full) {
            // "Switch to this" is a wide button: beside it the name has little room, so it goes below the name (Start stays beside it)
            val below = anyRun
            val head = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(tile(i, 44, 13, 18f), lp(k.dp(44), k.dp(44)).apply { rightMargin = k.dp(10) })
                addView(LinearLayout(this@HomeActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(text(i.name, 16f, t.text, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                    // only the name is ellipsized: the subtitle wraps, so the state stays readable
                    addView(text(subtitle(i) + " · Stopped", 13f, t.muted), lp(-2, -2).apply { topMargin = k.dp(2) })
                }, LinearLayout.LayoutParams(0, -2, 1f))
                if (!below) addView(actions(c, anyRun, true), lp(-2, -2).apply { leftMargin = k.dp(8) })
            }
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(k.dp(14), k.dp(12), if (below) k.dp(14) else k.dp(8), k.dp(12))
                background = k.shape(t.surface, 20, t.line3)
                addView(head, lp(-1, -2))
                if (below) addView(actions(c, anyRun, false), lp(-1, -2).apply { topMargin = k.dp(10) })
            }
        }
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(k.dp(18), k.dp(18), k.dp(18), k.dp(18))
            background = k.shape(t.surface, 20, when (c.state) { S.Running -> t.okline; S.Failed -> t.dangerline; else -> t.line3 })
        }
        val intr = interrupted(i)
        col.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(tile(i, 44, 13, 18f), lp(k.dp(44), k.dp(44)).apply { rightMargin = k.dp(12) })
            addView(LinearLayout(this@HomeActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(text(i.name, 17f, t.text, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
                addView(text(subtitle(i), 13f, t.muted), lp(-2, -2).apply { topMargin = k.dp(2) })
            }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(pillLabel(c, intr != null), lp(-2, -2).apply { leftMargin = k.dp(8) })
        })
        if (c.making) col.addView(creatingBlock(i), lp(-1, -2).apply { topMargin = k.dp(14) })
        val note = when {
            c.state == S.Failed -> listOfNotNull(c.reason, c.log?.let { "Log: $it" }).joinToString("\n")
            intr != null -> intr
            else -> rootNote(i)
        }
        if (note != null) col.addView(text(note, 13f, if (c.state == S.Failed) t.danger else t.text2).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(12) })
        col.addView(actions(c, anyRun, false), lp(-1, -2).apply { topMargin = k.dp(14) })
        return col
    }

    /** Creating's progress line: the step, and MB done of the total; the card links to the Creating screen. */
    private fun creatingLine(i: SystemInfo): String {
        val cr = i.create ?: return CreateService.installProgress(i.id).first
        return when {
            cr.error != null && !CreateService.isRunning(i.id) -> CreateService.reason(cr.error)
            CreateService.interrupted(i) -> "Interrupted: Kestrel was ended while creating this system. Open it to try again."
            else -> when (cr.stage) {
                "download" -> "Downloading ${cr.done / 1_000_000} of ${cr.total / 1_000_000} MB"
                "manifest" -> "Checking Kestrel's signature"
                "verify" -> "Downloading ${cr.done / 1_000_000} of ${cr.total / 1_000_000} MB"
                "unpack" -> "Unpacking ${cr.done / 1_000_000} of ${cr.total / 1_000_000} MB"
                "setup" -> "Setting up"
                else -> "Starting to create"
            }
        }
    }

    /** The creation's or Install the desktop's progress, 0 to 1000. */
    private fun permille(i: SystemInfo): Int {
        val cr = i.create ?: return CreateService.installProgress(i.id).second.coerceAtLeast(0)
        return if (cr.total > 0) (cr.done * 1000 / cr.total).toInt().coerceIn(0, 1000) else 0
    }

    private fun creatingBlock(i: SystemInfo): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val cr = i.create
        val failed = cr?.error != null && !CreateService.isRunning(i.id)
        val line = text(creatingLine(i), 13f, if (failed) t.danger else t.text2)
        addView(line)
        if (i.rootRefused) addView(text("Root was refused: this system is created in normal mode.", 13f, t.text2), lp(-2, -2).apply { topMargin = k.dp(6) })
        var bar: ProgressBar? = null
        if (!failed && (cr == null || cr.total > 0)) {
            bar = ProgressBar(this@HomeActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; progress = permille(i)
                progressTintList = ColorStateList.valueOf(t.text)
                progressBackgroundTintList = ColorStateList.valueOf(t.divider)
                progressBackgroundTintMode = android.graphics.PorterDuff.Mode.SRC_IN
            }
            addView(bar, lp(-1, k.dp(6)).apply { topMargin = k.dp(10) })
        }
        progressViews[i.id] = line to bar
    }

    /** The buttons of a card: per state, with the overflow button (not while creating or running). */
    private fun actions(c: Card, anyRun: Boolean, compact: Boolean): View {
        val i = c.info
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val h = 48
        fun dim(v: View): View = v.apply { isEnabled = false; alpha = 0.45f; isClickable = false }
        when (c.state) {
            S.Running -> {
                row.addView(Ui.pill(k, "Open", Ui.Kind.Primary, h, 24) { openDesktop() }, LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(Ui.pill(k, "Stop", Ui.Kind.Outline, h, 24) { askStop(i) }, lp(if (compact || resources.configuration.screenWidthDp < 600) k.dp(96) else 0, -2).apply { leftMargin = k.dp(10); if (width == 0) weight = 1f })
            }
            S.Starting, S.Stopping -> {
                val a = if (c.state == S.Starting) "Open" else "Start"
                row.addView(dim(Ui.pill(k, a, Ui.Kind.Primary, h, 24) {}), LinearLayout.LayoutParams(0, -2, 1f))
                row.addView(dim(Ui.pill(k, "Stop", Ui.Kind.Outline, h, 24) {}), lp(k.dp(96), -2).apply { leftMargin = k.dp(10) })
            }
            S.Creating, S.Interrupted -> {
                val failed = c.reason != null
                val label = if (c.state == S.Creating && !failed) "Show progress" else "Open to try again"
                row.addView(Ui.pill(k, label, if (c.state == S.Creating && !failed) Ui.Kind.Outline else Ui.Kind.Primary, h, 24, null, 15f, "$label: ${i.name}") { openCreating(i) }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            S.Installing -> {
                row.addView(Ui.pill(k, "Show progress", Ui.Kind.Outline, h, 24, null, 15f, "Show progress: ${i.name}") { openCreating(i) }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            S.Unfinished -> {
                // Start is not offered: the system has no desktop to start
                val label = "Finish install"
                row.addView(Ui.pill(k, label, Ui.Kind.Primary, h, 24, null, 15f, "$label: ${i.name}") { finishInstall(i) }, if (compact) lp(-2, -2) else LinearLayout.LayoutParams(0, -2, 1f))
            }
            S.Failed -> {
                row.addView(Ui.pill(k, "Try again", Ui.Kind.Primary, h, 24) { startNow(i) }, LinearLayout.LayoutParams(0, -2, 1f))
            }
            S.Stopped -> {
                val label = when {
                    anyRun -> "Switch to this"
                    c.startAgain -> "Start again"
                    else -> "Start"
                }
                val kind = if (anyRun) Ui.Kind.Outline else Ui.Kind.Primary
                val go: () -> Unit = if (anyRun) ({ askSwitch(i) }) else ({ startNow(i) })
                val b = Ui.pill(k, label, kind, h, 24, null, 15f, "$label ${i.name}", go)
                row.addView(b, if (compact) lp(-2, -2) else LinearLayout.LayoutParams(0, -2, 1f))
            }
        }
        if ((!c.making || c.stoppedCreation) && c.state != S.Running) {
            row.addView(Ui.iconButton(k, Ui.Icon.Kind.DOTS, "More for ${i.name}", 48, 18, if (compact) 0 else 0, t.text2, outline = !compact) { more(c) },
                lp(-2, -2).apply { leftMargin = k.dp(if (compact) 0 else 10) })
        } else if (c.state == S.Running) {
            // Remove is absent on the running system, so is the menu's only other entry's own place: Settings
            row.addView(Ui.iconButton(k, Ui.Icon.Kind.DOTS, "More for ${i.name}", 48, 18, 0, t.text2, outline = true) { more(c) },
                lp(-2, -2).apply { leftMargin = k.dp(10) })
        }
        return row
    }

    private fun footer(phone: Boolean): View = LinearLayout(this).apply {
        orientation = if (phone) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        gravity = if (phone) Gravity.START else Gravity.CENTER_VERTICAL
        val total = totalBytes
        val free = freeBytes
        val used = sizes.values.sum()
        val frac = if (!measured) 0f else (used.toFloat() / total).coerceIn(0f, 1f)
        val bar = FrameLayout(this@HomeActivity).apply {
            background = k.shape(t.divider, 3)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            addView(View(this@HomeActivity).apply { setBackgroundColor(0xFF5C6B78.toInt()) },
                FrameLayout.LayoutParams(0, k.dp(6)).also { barFill = it; it.width = 0 })
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        bar.post { barFill?.width = (bar.width * frac).toInt().let { w -> if (frac > 0f) w.coerceAtLeast(k.dp(4)) else 0 }; bar.getChildAt(0).layoutParams = barFill }
        addView(bar, if (phone) lp(-1, k.dp(6)) else lp(k.dp(240), k.dp(6)).apply { rightMargin = k.dp(14) })
        addView(text(
            (if (measured) "${gb(used)} used" else "… used") + " · ${gb(free)} free" + if (phone) "" else " on this tablet",
            13f, t.muted,
        ), if (phone) lp(-2, -2).apply { topMargin = k.dp(8) } else lp(-2, -2))
    }

    private var barFill: FrameLayout.LayoutParams? = null

    private fun gb(b: Long) = if (b >= 10_000_000_000L) "${Math.round(b / 1e9)} GB" else if (b >= 1_000_000_000L) "%.1f GB".format(b / 1e9) else "${b / 1_000_000} MB"

    // ---- actions

    /** Finish install: asks to stop a running system first, then shows Creating's step 5. */
    private fun finishInstall(i: SystemInfo) {
        if (Maintenance.active) { notice("Backup or restore running", "A backup or restore is running. Finish install when it has finished."); return }
        CreateService.askFinish(this, i) { openCreating(i); render() }
    }

    private fun startNow(i: SystemInfo) {
        if (Maintenance.active) { notice("Backup or restore running", "A backup or restore is running. Start Linux when it has finished."); return }
        if (!paths.select(i.id)) { notice("Cannot start ${i.name}", "This system cannot be started: its files are missing."); return }
        switchedFrom = null
        openDesktop()
    }

    private fun askStop(i: SystemInfo) {
        val stop = {
            thread(name = "kestrel-home-stop") { SessionService.stopAndWait(this) }
            ui.postDelayed({ render() }, 200)
        }
        // a desktop install in Linux is asked about, then cancelled or waited for; that question replaces this one
        if (DesktopInstall.running) { DesktopInstall.guardStop(this) { stop() }; return }
        show(k.confirm("Stop ${i.name}?", "Linux apps in ${i.name} close. Save your work in them first; files you saved stay.", "Stop ${i.name}", false) { stop() })
    }

    private fun askSwitch(target: SystemInfo) {
        val from = SessionService.stateSystem?.let { Systems.of(this).get(it) }
        val fromName = from?.name ?: "Linux"
        val switch = {
            thread(name = "kestrel-home-switch") {
                val stopped = SessionService.stopAndWait(this)
                ui.post {
                    if (!stopped) { notice("Linux did not stop", "Linux did not stop within 45 seconds. Try again."); return@post }
                    // the system that was stopped offers Start again if the target fails
                    switchedFrom = from?.id
                    if (paths.select(target.id)) openDesktop()
                }
            }
            Unit
        }
        if (DesktopInstall.running) { DesktopInstall.guardStop(this) { switch() }; return }
        show(k.confirm(
            "Switch to ${target.name}?",
            "$fromName stops first: its Linux apps close, so save your work in them. Then ${target.name} starts.",
            "Stop $fromName and switch", false,
        ) { switch() })
    }

    private fun more(c: Card) {
        val i = c.info
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(text(i.name, 20f, t.text, true).apply { isAccessibilityHeading = true }, lp(-1, -2).apply { bottomMargin = k.dp(8) })
        lateinit var dlg: Dialog
        fun row(label: String, danger: Boolean, go: () -> Unit) = k.menuItem(label, danger) { dlg.dismiss(); go() }.apply { gravity = Gravity.START or Gravity.CENTER_VERTICAL; minHeight = k.dp(52) }
        // a system still being created has no Settings (it is never started or selected)
        // the extension's row: the running system with a desktop, while the extension is not on already
        val ext = PcShare.instance
        val extLabel = ext.startLabel
        if (extLabel != null && c.state == S.Running && !ext.sharing && Compositor.hasDesktop(this, i.id)) col.addView(row(extLabel, false) { ext.start(this) }, lp(-1, -2))
        if (!c.making) col.addView(row("Settings", false) { startActivity(Intent(this, SettingsActivity::class.java).putExtra("system", i.id)) }, lp(-1, -2))
        // Remove is absent on the running system and on one being created
        val busy = c.state == S.Running || c.state == S.Starting || c.state == S.Stopping || (c.making && !c.stoppedCreation)
        if (!busy) col.addView(row("Remove system", true) { askRemove(i) }, lp(-1, -2))
        dlg = k.sheet(col)
        show(dlg)
    }

    private fun askRemove(i: SystemInfo) {
        if (Maintenance.active || Installer.isWorking(i.id)) { notice("Cannot remove now", "A backup, restore or install is running. Remove systems when it is done."); return }
        thread(name = "kestrel-home-remove-size") {
            val bytes = sizes[i.id] ?: (du(paths.rootfsOf(i.id)) + du(paths.stateOf(i.id)))
            ui.post {
                show(k.confirm(
                    "Remove ${i.name}?",
                    "Its files, home folder and installed apps are deleted, freeing about ${gb(bytes)}. This cannot be undone. Other systems are not touched.",
                    "Remove system", true,
                ) { remove(i) })
            }
        }
    }

    private fun remove(i: SystemInfo) {
        // only a system whose session is starting, running or stopping is blocked; one that Failed to start is Stopped first
        if (SessionService.stateSystem == i.id) {
            val st = SessionService.state
            if (st is Supervisor.State.Starting || st is Supervisor.State.Running || st is Supervisor.State.Stopping) {
                notice("Cannot remove ${i.name} now", "${i.name} is ${if (st is Supervisor.State.Stopping) "stopping" else if (st is Supervisor.State.Starting) "starting" else "running"}. Stop it first, then remove it.")
                return
            }
            if (st is Supervisor.State.Failed && !SessionService.clearFailed()) {
                notice("Cannot remove ${i.name} now", "Linux is still shutting down after the failure. Try again in a moment.")
                return
            }
        }
        // the active system, stopped: the first remaining one by name becomes active (an install refuses the active one)
        if (paths.system == i.id) {
            val next = Systems.of(this).list().filter { it.id != i.id && it.create == null && Paths.isSystem(paths.rootfsOf(it.id)) }.minByOrNull { it.name.lowercase() }
            if (next != null) paths.select(next.id)
            else getSharedPreferences("systems", MODE_PRIVATE).edit().putString("current", if (i.id == Paths.DEFAULT) "sys-none" else Paths.DEFAULT).commit()
        }
        if (Installer.remove(paths, i.id)) { sizes = sizes - i.id; measure(); render() }
        else notice("Could not remove ${i.name}", "Its files could not be removed. Try again when Linux is stopped.")
    }

    // ---- storage footer

    /** Disk use per system, in the background (the footer's figure, and what Remove tells it frees). */
    private fun measure() {
        if (measuring) return
        measuring = true
        thread(name = "kestrel-home-measure") {
            val ids = Systems.of(this).list().map { it.id }
            val r = ids.associateWith { du(paths.rootfsOf(it)) + du(paths.stateOf(it)) + du(File(paths.files, "download/$it")) }
            measuring = false
            ui.post { sizes = r; measured = true; render() }
        }
    }

    private fun du(f: File): Long {
        if (!f.exists()) return 0
        return try {
            // root mode: root's directories are closed to the app
            val out = if (f.path.startsWith(paths.files.path) && RootMode.suPresent() && RootMode.enabled(this, f.name.removePrefix("state-")))
                RootMode.su("/system/bin/du -sk '" + f.path.replace("'", "'\\''") + "' 2>/dev/null", 120).second
            else ProcessBuilder("/system/bin/du", "-sk", f.path).redirectErrorStream(false).start().let { p -> p.inputStream.bufferedReader().readText().also { p.waitFor() } }
            (out.trim().split(Regex("\\s+")).firstOrNull()?.toLongOrNull() ?: 0) * 1024
        } catch (_: Exception) { 0 }
    }

    // ---- small things

    private fun notice(title: String, body: String) {
        lateinit var dlg: Dialog
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(text(body, 15f, t.text2).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(10) })
            addView(LinearLayout(this@HomeActivity).apply {
                gravity = Gravity.END
                addView(k.textButton("OK") { dlg.dismiss() })
            }, lp(-1, -2).apply { topMargin = k.dp(20) })
        }
        dlg = k.sheet(col)
        show(dlg)
    }

    private fun show(d: Dialog) { dialog?.dismiss(); dialog = d; d.show() }

    private fun text(s: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        typeface = android.graphics.Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
        includeFontPadding = false
    }

    private fun lp(w: Int, h: Int) = LinearLayout.LayoutParams(w, h)

    /** A hairline along the bottom edge only. */
    private class LayerBottomLine(private val color: Int, private val px: Int) : Drawable() {
        private val p = Paint().apply { this.color = this@LayerBottomLine.color } // not `color = color`: that would read the paint's own black
        override fun draw(c: Canvas) { c.drawRect(bounds.left.toFloat(), (bounds.bottom - px).toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), p) }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** [back] with [icon] centred on it. */
    private class LayerIcon(private val back: Drawable, private val icon: Drawable) : Drawable() {
        override fun onBoundsChange(b: android.graphics.Rect) {
            back.bounds = b
            val w = icon.intrinsicWidth; val h = icon.intrinsicHeight
            icon.setBounds(b.centerX() - w / 2, b.centerY() - h / 2, b.centerX() + w / 2, b.centerY() + h / 2)
        }
        override fun draw(c: Canvas) { back.draw(c); icon.draw(c) }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    companion object {
        /** The system a switch stopped: it offers Start again when the switch's target fails to start. */
        @Volatile var switchedFrom: String? = null
    }
}

/**
 * Drawing shared by Home and the wizard: the logo, the line icons, and the pill
 * buttons. All of it takes its colours from the caller's tokens.
 */
internal object Ui {
    enum class Kind { Primary, Outline }

    /** The drawable of a distribution's logo (by its distro id), or 0 for one without (it keeps its letter tile). */
    fun distroLogo(distro: String): Int {
        val d = distro.lowercase()
        return when {
            d.startsWith("debian") -> app.kestrel.linux.R.drawable.logo_debian
            d.startsWith("ubuntu") -> app.kestrel.linux.R.drawable.logo_ubuntu
            d.startsWith("fedora") -> app.kestrel.linux.R.drawable.logo_fedora
            d.startsWith("arch") -> app.kestrel.linux.R.drawable.logo_arch
            else -> 0
        }
    }

    /** The drawable of a desktop's logo (`xfce`, `plasma`, `gnome`). */
    fun desktopLogo(desktop: String): Int = when (desktop) {
        "xfce" -> app.kestrel.linux.R.drawable.logo_xfce
        "plasma" -> app.kestrel.linux.R.drawable.logo_plasma
        "gnome" -> app.kestrel.linux.R.drawable.logo_gnome
        else -> 0
    }

    /** A logo on a white rounded tile ([sizeDp] square, [padDp] around the logo, [radiusDp] corners). */
    fun logoTile(k: app.kestrel.linux.ui.Kit, res: Int, sizeDp: Int, padDp: Int, radiusDp: Int): View {
        val a = k.a
        return android.widget.ImageView(a).apply {
            setImageResource(res)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setPadding(k.dp(padDp), k.dp(padDp), k.dp(padDp), k.dp(padDp))
            background = k.shape(0xFFFFFFFF.toInt(), radiusDp)
            layoutParams = LinearLayout.LayoutParams(k.dp(sizeDp), k.dp(sizeDp))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    /** A round white tile with the logo, [sizeDp] wide with [padDp] around it: a desktop chip's start icon. */
    fun roundLogo(k: app.kestrel.linux.ui.Kit, res: Int, sizeDp: Int, padDp: Int): android.graphics.drawable.Drawable {
        val bg = android.graphics.drawable.GradientDrawable().apply { shape = android.graphics.drawable.GradientDrawable.OVAL; setColor(0xFFFFFFFF.toInt()) }
        val logo = k.a.getDrawable(res)!!.mutate()
        return android.graphics.drawable.LayerDrawable(arrayOf(bg, logo)).apply {
            setLayerSize(0, k.dp(sizeDp), k.dp(sizeDp))
            setLayerSize(1, k.dp(sizeDp - 2 * padDp), k.dp(sizeDp - 2 * padDp))
            setLayerInset(1, k.dp(padDp), k.dp(padDp), k.dp(padDp), k.dp(padDp))
        }
    }

    /** "Debian 13", "Fedora 45", ... from the system's distro id and version; its own name when the distribution is not one of the four. */
    fun distroLabel(i: SystemInfo): String {
        val d = i.distro.lowercase()
        val name = when {
            d.startsWith("debian") -> "Debian"
            d.startsWith("ubuntu") -> "Ubuntu"
            d.startsWith("fedora") -> "Fedora"
            d.startsWith("arch") -> "Arch Linux ARM"
            else -> return i.name
        }
        // an image's own distro id carries the version (debian-13-trixie), os-release's VERSION_ID is its own
        val v = i.version.ifBlank { Regex("-([0-9][0-9.]*)").find(d)?.groupValues?.get(1) ?: "" }
        return if (v.isBlank()) name else "$name $v"
    }

    /** A pill button: [h] dp high (48: the touch target), fully rounded, accent fill or outlined. */
    fun pill(
        k: Kit, label: String, kind: Kind, h: Int, padDp: Int, icon: Icon.Kind? = null, sp: Float = 15f,
        description: String? = null, onClick: () -> Unit,
    ): TextView = TextView(k.a).apply {
        text = label; textSize = sp
        val ink = if (kind == Kind.Primary) k.t.onaccent else k.t.text
        setTextColor(ink)
        typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        includeFontPadding = false
        gravity = Gravity.CENTER
        minHeight = k.dp(h)
        setPadding(k.dp(padDp), 0, k.dp(padDp), 0)
        maxLines = 1
        val face = if (kind == Kind.Primary) k.shape(k.t.accent, h / 2) else k.shape(0, h / 2, k.t.line2)
        background = RippleDrawable(ColorStateList.valueOf((k.t.text and 0xFFFFFF) or 0x22000000), face, k.shape(-1, h / 2))
        if (icon != null) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(Icon(icon, ink, k.dp(if (h >= 56) 20 else 18)), null, null, null)
            compoundDrawablePadding = k.dp(8)
        }
        isClickable = true; isFocusable = true
        contentDescription = description ?: label
        accessibilityDelegate = buttonRole()
        setOnClickListener { onClick() }
    }

    fun buttonRole() = object : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = android.widget.Button::class.java.name
        }
    }

    /**
     * A round icon button [size] dp across ([glyph] dp icon). [fill] 0 draws none; [outline] draws a
     * `line2` ring. [label] is the TalkBack name.
     */
    fun iconButton(k: Kit, icon: Icon.Kind, label: String, size: Int, glyph: Int, fill: Int, ink: Int, outline: Boolean = false, onClick: () -> Unit): View {
        return android.widget.ImageView(k.a).apply {
            setImageDrawable(Icon(icon, ink, k.dp(glyph)))
            scaleType = android.widget.ImageView.ScaleType.CENTER
            val face = k.shape(fill, size / 2, if (outline) k.t.line2 else 0)
            val ripple = RippleDrawable(ColorStateList.valueOf((k.t.text and 0xFFFFFF) or 0x22000000), face, k.shape(-1, size / 2))
            // keyboard focus: the same 2 dp ring in the text colour as the kit's other controls
            val ring = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), k.shape(0, size / 2, k.t.text, 2))
                addState(intArrayOf(), k.shape(0, size / 2))
            }
            background = android.graphics.drawable.LayerDrawable(arrayOf(ripple, ring))
            minimumWidth = k.dp(size); minimumHeight = k.dp(size)
            isClickable = true; isFocusable = true
            contentDescription = label
            accessibilityDelegate = buttonRole()
            setOnClickListener { onClick() }
        }
    }

    /** The kestrel mark: the bird in the accent colour over the prompt, on its 108 grid. */
    class Logo(private val bird: Int, private val prompt: Int) : Drawable() {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 8f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        private val wingL = Path().apply { moveTo(53f, 37f); lineTo(20f, 20f); lineTo(30f, 38f); lineTo(46f, 47f); close() }
        private val wingR = Path().apply { moveTo(57f, 37f); lineTo(90f, 20f); lineTo(80f, 38f); lineTo(64f, 47f); close() }
        private val body = Path().apply {
            moveTo(55f, 26f); cubicTo(60.5f, 26f, 63f, 31.5f, 62.5f, 38f); lineTo(61f, 51f); lineTo(55f, 57f); lineTo(49f, 51f); lineTo(47.5f, 38f)
            cubicTo(47f, 31.5f, 49.5f, 26f, 55f, 26f); close()
        }
        private val chevron = Path().apply { moveTo(24f, 68f); lineTo(38f, 77f); lineTo(24f, 86f) }
        private val bar = Path().apply { moveTo(48f, 86f); lineTo(80f, 86f) }
        override fun draw(c: Canvas) {
            val s = minOf(bounds.width(), bounds.height()) / 108f
            c.save(); c.translate(bounds.left.toFloat(), bounds.top.toFloat()); c.scale(s, s)
            fill.color = bird
            c.drawPath(wingL, fill); c.drawPath(wingR, fill); c.drawPath(body, fill)
            line.color = prompt
            c.drawPath(chevron, line); c.drawPath(bar, line)
            c.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** The line icons (24 grid): drawn here so they take the token colours and need no files. */
    class Icon(private val kind: Kind, ink: Int, private val px: Int) : Drawable() {
        enum class Kind { GEAR, PLUS, DOTS, BACK, WARN, INFO, LOCK }

        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ink; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        override fun getIntrinsicWidth() = px
        override fun getIntrinsicHeight() = px

        // the gear (Home, desktop) and the back chevron (wizard, Settings)
        private val gear = app.kestrel.linux.ui.SvgPath.parse("M12 9a3 3 0 1 0 0 6 3 3 0 0 0 0-6z M19.4 15a1.7 1.7 0 0 0 .3 1.8l.1.1a2 2 0 1 1-2.8 2.8l-.1-.1a1.7 1.7 0 0 0-1.8-.3 1.7 1.7 0 0 0-1 1.5V21a2 2 0 1 1-4 0v-.1a1.7 1.7 0 0 0-1.1-1.5 1.7 1.7 0 0 0-1.8.3l-.1.1a2 2 0 1 1-2.8-2.8l.1-.1a1.7 1.7 0 0 0 .3-1.8 1.7 1.7 0 0 0-1.5-1H3a2 2 0 1 1 0-4h.1a1.7 1.7 0 0 0 1.5-1.1 1.7 1.7 0 0 0-.3-1.8l-.1-.1a2 2 0 1 1 2.8-2.8l.1.1a1.7 1.7 0 0 0 1.8.3H9a1.7 1.7 0 0 0 1-1.5V3a2 2 0 1 1 4 0v.1a1.7 1.7 0 0 0 1 1.5 1.7 1.7 0 0 0 1.8-.3l.1-.1a2 2 0 1 1 2.8 2.8l-.1.1a1.7 1.7 0 0 0-.3 1.8V9a1.7 1.7 0 0 0 1.5 1H21a2 2 0 1 1 0 4h-.1a1.7 1.7 0 0 0-1.5 1z")
        private val chevron = app.kestrel.linux.ui.SvgPath.parse("M15 18l-6-6 6-6")

        override fun draw(c: Canvas) {
            val s = px / 24f
            c.save(); c.translate(bounds.left.toFloat() + (bounds.width() - px) / 2f, bounds.top.toFloat() + (bounds.height() - px) / 2f); c.scale(s, s)
            p.style = Paint.Style.STROKE
            when (kind) {
                Kind.PLUS -> { p.strokeWidth = 2.2f; c.drawLine(12f, 5f, 12f, 19f, p); c.drawLine(5f, 12f, 19f, 12f, p) }
                Kind.DOTS -> { p.style = Paint.Style.FILL; for (x in listOf(5f, 12f, 19f)) c.drawCircle(x, 12f, 1.8f, p) }
                Kind.BACK -> { p.strokeWidth = 2f; c.drawPath(chevron, p) }
                Kind.GEAR -> { p.strokeWidth = 1.8f; c.drawPath(gear, p) }
                Kind.WARN -> { p.strokeWidth = 2f; c.drawCircle(12f, 12f, 9f, p); c.drawLine(12f, 7f, 12f, 13f, p); c.drawPoint(12f, 16.5f, p) }
                Kind.INFO -> { p.strokeWidth = 1.8f; c.drawCircle(12f, 12f, 9f, p); c.drawLine(12f, 8f, 12f, 13f, p); c.drawPoint(12f, 16f, p) }
                Kind.LOCK -> {
                    p.strokeWidth = 2f
                    c.drawRoundRect(5f, 11f, 19f, 21f, 2f, 2f, p)
                    c.drawArc(8f, 4f, 16f, 12f, 180f, 180f, false, p)
                    c.drawLine(8f, 8f, 8f, 11f, p); c.drawLine(16f, 8f, 16f, 11f, p)
                }
            }
            c.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
