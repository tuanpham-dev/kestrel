package app.kestrel.linux.ui.settings

import android.app.Dialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.Compositor
import app.kestrel.linux.desktop.DesktopActivity
import app.kestrel.linux.input.Haptics
import app.kestrel.linux.session.AppCatalog
import app.kestrel.linux.session.AppCatalog.State
import app.kestrel.linux.session.CatalogCheck
import app.kestrel.linux.session.CatalogStore
import app.kestrel.linux.session.GuestTools
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.ui.DesktopInstall
import app.kestrel.linux.window.GuestApps
import java.io.File
import kotlin.concurrent.thread

/**
 * Settings → Install apps: the catalog's apps, one row each with one button (Install, Patch, Remove, Try again) or none (Not available).
 * An installed bundle entry (one Kestrel download, such as Windows apps) has up to three: Update when a newer one is listed, Open
 * while this system runs, and Remove; before Update or Remove the running Linux is asked whether Windows programs are open.
 * A row's state is read from the system's files, so it is right while Linux is stopped; the buttons work only while Linux runs
 * for this system and nothing else runs ([DesktopInstall]: one operation at a time for the whole app, whoever started it). Progress
 * and results come from [DesktopInstall], which outlives this page; an operation the terminal command started is adopted by
 * [DesktopInstall.observe] on show and on an idle tick.
 *
 * Select mode (several apps at once): long-press an app that is not installed (no Select button; Back or unticking the last one leaves it), tick more, read the size on the install bar under the page
 * ([SettingsUi.dock]), confirm, and one installer operation installs them all ([DesktopInstall.startApps]); the bar then shows the
 * overall progress and each row its own status, from the operation's record ([DesktopInstall.readRecord]). A selection that failed as a
 * whole leaves one message above the rows ([DesktopInstall.multiMessage]).
 */
class InstallAppsPage(c: SettingsCtx) : Page(c) {
    override val title = "Install apps"

    /** Views of a Working row that change in place (focus and TalkBack position stay). */
    private class Live(val status: TextView, val bar: FrameLayout, val fill: FrameLayout.LayoutParams, val activity: TextView)

    private lateinit var topLine: TextView
    private lateinit var rows: LinearLayout
    private var catalog: AppCatalog? = null
    private var states: Map<String, State> = emptyMap()
    private var icons: Map<String, Bitmap> = emptyMap()
    private var distro = ""
    private var loading = false
    private var reload = false
    private var stopped = false
    private var built = false
    private var shownKey = ""
    private var wasRunning = false
    /** The app whose size or removal is being checked: its button reads Checking and every button waits. */
    private var checking: String? = null
    private var dialog: Dialog? = null
    private val live = HashMap<String, Live>()

    // ---- the catalog: New marks, retired rows, the switch
    /** The ids marked New for this visit: kept while the page is open, also when the catalog switches under it. */
    private var marked: Set<String> = emptySet()
    /** [CatalogStore.generation] the rows were read at: when it moves, the catalog was switched and the rows are read again. */
    private var loadedGen = -1
    @Volatile private var applying = false
    private val catalogPrefs get() = c.host.getSharedPreferences("catalog", android.content.Context.MODE_PRIVATE)

    // ---- Select mode
    private var selecting = false
    private val selected = LinkedHashSet<String>()
    private lateinit var selectHint: TextView
    private lateinit var selectNote: TextView
    private lateinit var msgBox: LinearLayout
    private var support = DesktopInstall.Support.UNKNOWN
    /** The record of the multi operation this page follows (the running token only), and its statuses as one key for the redraw. */
    private var rec: DesktopInstall.MultiRecord? = null
    private var recKey = ""
    private var wasMulti = false
    /** Select mode: repaints one row's tick in place (by app id); rebuilt with the rows. */
    private val tickers = HashMap<String, () -> Unit>()
    private var wasBlocked = false

    // the size of the selection: asked 600 ms after the last change, one request counts (a newer one replaces the older's callback)
    private enum class Sz { CHECKING, READY, FAILED }
    private var sz = Sz.CHECKING
    private var szDl = 0L
    private var szApprox = 0L
    private var szGen = 0
    private var szFirstArch = true
    private val szHandler = Handler(Looper.getMainLooper())
    /** The open confirmation's refresh, while one is up. */
    private var confirmRefresh: (() -> Unit)? = null

    // the install bar (built once, in the dock while it shows)
    private lateinit var barView: LinearLayout
    private lateinit var idleBox: LinearLayout
    private lateinit var installBtn: TextView
    private lateinit var runBox: LinearLayout
    private lateinit var runStatus: TextView
    private lateinit var runBar: FrameLayout
    private lateinit var runFill: FrameLayout.LayoutParams
    private lateinit var runActivity: TextView
    private lateinit var runCancel: TextView
    private lateinit var runNote: TextView

    private val phone get() = c.host.resources.configuration.screenWidthDp < 600

    private lateinit var chips: LinearLayout
    /** The category shown (`all` or a key of [AppCatalog.CATEGORIES]); kept while the page is open. */
    private var filter = "all"

    /** The filter chips: All first, then the categories; [focus] is the key whose chip takes the keyboard focus again. */
    private fun drawChips(focus: String?) {
        chips.removeAllViews()
        (listOf("all" to "All") + AppCatalog.CATEGORIES).forEach { (key, label) ->
            val chip = c.kit.chip(label, key == filter) {
                if (filter != key) { filter = key; drawChips(key); render() }
            }.apply { tag = "kestrel-app-chip:$key"; contentDescription = "$label apps" }
            chips.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = c.dp(8) })
            if (key == focus) chip.requestFocus()
        }
    }

    private fun tag(id: String) = "$BUTTON_TAG$id"

    /** The app whose action button had the keyboard focus last: put back on it when the rows are drawn again. Cancel never takes it. */
    private var focusId: String? = null
    /** An operation ended and the files are being read again: the rows may be stale, so their buttons wait. */
    private var refreshing = false
    /** The focus could not go back to [focusId]'s button yet (it is dimmed). */
    private var restorePending = false

    // ---- reading the states (off the main thread)

    private fun load() {
        if (loading) { reload = true; return }
        loading = true
        val sys = c.systemId
        val recorded = c.info()?.distro.orEmpty()
        thread(name = "kestrel-apps-states") {
            // the generation before the read: a switch during it makes the next idle tick read again
            val gen = CatalogStore.of(c.host.applicationContext, c.paths).generation
            val root = c.paths.rootfsOf(sys)
            val cat = try { AppCatalog.forSystem(c.host, c.paths, sys) } catch (_: Exception) { AppCatalog(File("/nonexistent")) }
            val dist = AppCatalog.distroOf(root, recorded)
            val st = cat.apps.associate { it.id to AppCatalog.state(it, root, dist) }
            val guest = GuestApps(c.paths, root)
            val ic = HashMap<String, Bitmap>()
            for (a in cat.apps) {
                // the icon the system itself has wins (its theme); else the one Kestrel ships. A bundle's row always has
                // Kestrel's own: its launcher's icon is the installed bundle's, which an older bundle draws differently
                if (!a.isBundle && DesktopInstall.isInstalled(st[a.id])) {
                    try { a.launchers(dist).firstNotNullOfOrNull { l -> guest.find(l)?.icon }?.let { n -> guest.icon(n) }?.let { ic[a.id] = it } } catch (_: Exception) {}
                }
                if (a.id !in ic) try { cat.iconFile(a)?.let { f -> android.graphics.BitmapFactory.decodeFile(f.path)?.let { ic[a.id] = it } } } catch (_: Exception) {}
            }
            c.onUi {
                loading = false
                if (stopped) return@onUi
                catalog = cat; states = st; icons = ic; distro = dist
                loadedGen = gen
                updateMarks(cat, st, dist)
                // an app that is no longer there to tick (installed or removed meanwhile) loses its tick
                if (selected.retainAll { id -> st[id] == State.NOT_INSTALLED && cat.find(id)?.isBundle != true }) sizeChanged()
                if (reload) { reload = false; load() } else refreshing = false
                render()
            }
        }
    }

    // ---- what blocks the buttons

    private fun where(s: DesktopInstall.State.Running) = if (s.system.isNotEmpty() && s.system != c.systemId) " in ${c.paths.label(s.system)}" else ""

    /** The one line at the top, and the reason every button is off; null when the buttons work. */
    private fun blockReason(): String? {
        (DesktopInstall.state as? DesktopInstall.State.Running)?.let { return "${DesktopNames.being(it)}${where(it)}. Wait until it is done." }
        if (!c.isRunning) return "Start ${c.name} first: apps are installed by the running Linux."
        return null
    }

    private fun topText(): String {
        blockReason()?.let { return it }
        val busy = DesktopInstall.lastBusy
        if (busy.isNotEmpty() && android.os.SystemClock.uptimeMillis() - DesktopInstall.lastBusyAt < 8_000) return "${DesktopInstall.beingInstalled(busy)}. Wait until it is done."
        return ""
    }

    private fun updateTop() {
        val t = topText()
        if (topLine.text.toString() != t) topLine.text = t
        topLine.visibility = if (t.isEmpty()) View.GONE else View.VISIBLE
    }

    // ---- drawing

    private fun tv(text: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(c.host).apply {
        this.text = text; textSize = size; setTextColor(color)
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }

    private fun lp(w: Int, h: Int, top: Int = 0) = LinearLayout.LayoutParams(w, h).apply { topMargin = c.dp(top) }

    private fun render() {
        if (!built) return
        // who has the focus now decides where it goes back to: an action button remembers its app; a view elsewhere means none
        val cur = c.host.currentFocus
        val curTag = cur?.tag as? String
        if (curTag != null && curTag.startsWith(BUTTON_TAG)) focusId = curTag.removePrefix(BUTTON_TAG)
        else if (curTag != null && curTag.startsWith(ROW_TAG)) focusId = curTag.removePrefix(ROW_TAG)
        else if (cur != null && curTag?.startsWith(CANCEL_TAG) != true && !restorePending) focusId = null
        rows.removeAllViews(); live.clear(); tickers.clear()
        updateTop()
        updateSelectUi()
        updateMessage()
        updateBar()
        val cat = catalog
        when {
            cat == null -> rows.addView(c.kit.note("Looking for apps…").apply { setPadding(c.dp(4), c.dp(8), c.dp(4), c.dp(8)) })
            cat.apps.isEmpty() -> rows.addView(c.kit.note("The app list could not be read. Restart Kestrel.").apply { setPadding(c.dp(4), c.dp(8), c.dp(4), c.dp(8)) })
            else -> cat.apps.filter { shown(it) && (filter == "all" || it.category == filter) }.forEachIndexed { i, app ->
                rows.addView(rowView(app, states[app.id] ?: State.NOT_INSTALLED), lp(-1, -2, if (i == 0) 0 else 8))
            }
        }
        focusId?.let { id ->
            // the action button again; while the app works its row holds the focus (never its Cancel button). A button that is
            // dimmed cannot take it: the restore is kept until the buttons work again (the system moved the focus meanwhile)
            val btn = rows.findViewWithTag<View>(tag(id))
            val target = btn ?: rows.findViewWithTag<View>("$ROW_TAG$id")
            val ok = target?.takeIf { it.isFocusable && it.isEnabled }?.requestFocus() == true
            restorePending = !ok && btn != null
        } ?: run { restorePending = false }
    }

    /** What a retired app is: shown only where it is installed (Remove and Patch stay), never offered for Install. */
    private fun shown(app: AppCatalog.App): Boolean {
        if (!app.retired(distro)) return true
        return DesktopInstall.isInstalled(states[app.id])
    }

    /** The app's name as spoken: "Name, New" while its row carries the mark. */
    private fun spoken(app: AppCatalog.App) = if (app.id in marked) "${app.name}, New" else app.name

    /** The name, and after it the New mark (the accent tint) when this visit marks the app. */
    private fun nameLine(app: AppCatalog.App): View {
        val t = c.t
        val name = tv(app.name, 15f, t.text, true).apply { isAccessibilityHeading = false }
        if (app.id !in marked) return name
        name.contentDescription = spoken(app)
        // the mark is the last characters of the name's own text: a name that wraps takes it to its last line, whole
        val sp = android.text.SpannableStringBuilder(app.name).append('\u00A0')
        val end = sp.length
        sp.setSpan(
            NewMarkSpan("New", t.newbg, t.newink, c.dp(11).toFloat() * c.host.resources.configuration.fontScale, c.dp(8).toFloat(), c.dp(7).toFloat(), c.dp(2).toFloat(), c.dp(8).toFloat()),
            end - 1, end, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
        )
        name.text = sp
        return name
    }

    /**
     * The ids this page has ever shown are remembered (the `catalog` preferences, key `seen`); a row whose id is not remembered
     * is marked for this visit, and so is one that appears while the page is open. The first visit ever marks nothing.
     */
    private fun updateMarks(cat: AppCatalog, st: Map<String, State>, dist: String) {
        val shownIds = cat.apps.filter { a ->
            !a.retired(dist) || DesktopInstall.isInstalled(st[a.id])
        }.map { it.id }
        if (shownIds.isEmpty()) return // an unreadable catalog shows nothing and remembers nothing
        val p = catalogPrefs
        val seen = if (p.contains("seen")) p.getStringSet("seen", emptySet())?.toSet().orEmpty() else null
        val r = NewMarks.update(seen, shownIds, marked)
        marked = r.marked
        if (r.seen != seen) p.edit().putStringSet("seen", r.seen).apply()
    }

    private fun tile(app: AppCatalog.App): View {
        val k = c.kit; val t = c.t
        val bmp = icons[app.id]
        val v: View = if (bmp != null) ImageView(c.host).apply {
            setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(c.dp(4), c.dp(4), c.dp(4), c.dp(4))
        } else tv(app.letter, 16f, t.text, true).apply { gravity = Gravity.CENTER }
        v.background = k.shape(t.surface2, 12)
        v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        return v
    }

    /** The row's describing line: the catalog's, the vendor named when the line does not, and Arch's note while the app is not installed. */
    private fun lineOf(app: AppCatalog.App, state: State): String {
        var s = app.line
        if (app.source.isNotEmpty() && !s.contains(app.source)) s += " · from ${app.source}'s repository"
        if (distro == "arch" && state == State.NOT_INSTALLED) s += " · Also updates the system"
        // a bundle's download, before it is installed or updated
        if (app.bundleSize > 0 && (state == State.NOT_INSTALLED || state == State.UPDATE)) s += DesktopInstall.downloadPart(sizeLabel(app.bundleSize))
        return s
    }

    /** The entry's longer description (`about`) under its line, in the muted style; nothing when it has none. */
    private fun addAbout(texts: LinearLayout, app: AppCatalog.App) {
        if (app.about.isEmpty()) return
        texts.addView(tv(app.about, 13f, c.t.muted).apply { setLineSpacing(0f, 1.1f) }, lp(-2, -2, 3))
    }

    private fun mb(b: Long) = "${b / 1_000_000}"

    /** A size for the screen: whole MB below 1 GB, one decimal of GB above. */
    private fun sizeLabel(b: Long) = if (b >= 1_000_000_000) "%.1f\u00a0GB".format(b / 1e9) else "${mb(b)}\u00a0MB"

    private fun statusText(s: DesktopInstall.State.Running): String {
        val what = when (s.phase) {
            DesktopInstall.PHASE_DOWNLOAD -> if (s.total > 0) "Downloading ${mb(s.done)} of ${mb(s.total)}\u00a0MB" else "Downloading"
            DesktopInstall.PHASE_REMOVE -> "Removing"
            DesktopInstall.PHASE_PATCH -> "Applying Kestrel's options"
            // the installer's own text carries the seconds ("Installing (12 s)"); the raw package line is the activity line under the bar
            else -> s.text.takeIf { it.startsWith("Installing") && s.op == "install" } ?: "Installing"
        }
        return if (s.phase == DesktopInstall.PHASE_PATCH) what else "$what · ${s.percent}%"
    }

    private fun statusWord(status: String) = when (status) { "downloading" -> "Downloading"; "installing" -> "Installing"; else -> "Waiting" }

    private fun stateWord(state: State) = when (state) {
        State.INSTALLED -> "Installed"; State.UPDATE -> "Update available"; State.NEEDS_PATCH -> "Needs patch"; State.NOT_AVAILABLE -> "Not available on ${AppCatalog.distroName(distro)}"; State.NOT_INSTALLED -> "Not installed"
    }

    /** Why a row cannot be ticked in Select mode: Select mode only installs, so the other actions happen one app at a time. */
    private fun selectReason(app: AppCatalog.App, state: State) = DesktopInstall.selectReason(state, AppCatalog.distroName(distro), app.isBundle)

    /** A row while Select mode is on: a tickable card for an app that is not installed, a dimmed one for the others. */
    private fun selectRow(app: AppCatalog.App, state: State): View {
        val k = c.kit; val t = c.t
        val tickable = state == State.NOT_INSTALLED && !app.isBundle
        val ticked = app.id in selected
        val failure = DesktopInstall.appFailures["${c.systemId}/${app.id}"]
        fun cardBg(on: Boolean) = k.pressable(k.shape(t.surface, 16, if (on) t.accent else t.line, if (on) 2 else 1), 16)
        val card = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            background = if (tickable) cardBg(ticked) else k.shape(t.surface, 16, t.line)
            setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
        }
        val head = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(tile(app), lp(c.dp(40), c.dp(40)).apply { rightMargin = c.dp(12) })
        val texts = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(nameLine(app))
        texts.addView(tv(lineOf(app, state), 13f, t.muted).apply { setLineSpacing(0f, 1.1f) }, lp(-2, -2, 3))
        addAbout(texts, app)
        head.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        val boxLp = LinearLayout.LayoutParams(c.dp(24), c.dp(24)).apply { leftMargin = c.dp(12) }
        if (tickable) head.addView(k.checkbox(ticked), boxLp)
        // a row that cannot be ticked is dimmed and says why, where the tick box would be, at full strength (readable)
        else {
            for (i in 0 until head.childCount) head.getChildAt(i).alpha = 0.45f
            head.addView(tv(selectReason(app, state), 13f, t.text2), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(12) })
        }
        card.addView(head, lp(-1, -2))
        // a failure sentence of an earlier try stays visible on a row that can be ticked
        if (tickable) failure?.let { f -> card.addView(tv(f.reason, 13f, t.danger).apply { setLineSpacing(0f, 1.1f) }, lp(-1, -2, 10)) }
        if (!tickable) {
            card.isFocusable = false
            card.contentDescription = "${spoken(app)}, ${stateWord(state)}"
            return card
        }
        val blocked = blockReason() != null
        card.tag = "$ROW_TAG${app.id}"
        card.contentDescription = "${spoken(app)}, ${if (ticked) "ticked" else "not ticked"}"
        // a tick repaints this card only (the focus stays, the other rows are not rebuilt)
        tickers[app.id] = {
            val on = app.id in selected
            card.background = cardBg(on)
            head.removeViewAt(head.childCount - 1)
            head.addView(k.checkbox(on), boxLp)
            card.contentDescription = "${spoken(app)}, ${if (on) "ticked" else "not ticked"}"
            card.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_CLICKED)
        }
        card.isFocusable = !blocked
        card.isClickable = !blocked
        if (blocked) card.alpha = 0.6f
        val flip = { toggle(app.id) }
        card.setOnClickListener { flip() }
        // Space toggles as Enter does
        card.setOnKeyListener { _, code, ev ->
            if (code == KeyEvent.KEYCODE_SPACE) { if (ev.action == KeyEvent.ACTION_DOWN && ev.repeatCount == 0) flip(); true } else false
        }
        card.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.CheckBox::class.java.name
                info.isCheckable = true
                info.isChecked = app.id in selected
            }
        }
        return card
    }

    /** A row of an app the running several-apps operation installs: its status from the record (Waiting until the first record is read). */
    private fun multiRow(app: AppCatalog.App, state: State, run: DesktopInstall.State.Running): View {
        val k = c.kit; val t = c.t
        val entry = rec?.apps?.firstOrNull { it.id == app.id }
        val status = entry?.status ?: "waiting"
        val card = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            background = k.shape(t.surface, 16, t.line)
            setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
        }
        val head = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(tile(app), lp(c.dp(40), c.dp(40)).apply { rightMargin = c.dp(12) })
        val texts = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(nameLine(app))
        texts.addView(tv(lineOf(app, state), 13f, t.muted).apply { setLineSpacing(0f, 1.1f) }, lp(-2, -2, 3))
        addAbout(texts, app)
        head.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(head, lp(-1, -2))
        when (status) {
            "installed" -> {
                val b = k.outlineButton("Remove") {}
                b.isEnabled = false; b.alpha = 0.45f; b.minWidth = c.dp(112)
                b.contentDescription = "Remove ${app.name}. ${DesktopNames.being(run)}"
                if (phone) card.addView(b, lp(-1, -2, 12)) else head.addView(b, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(12) })
            }
            "failed" -> {
                card.addView(tv(entry?.sentence?.ifBlank { "The install did not finish." } ?: "The install did not finish.", 13f, t.danger).apply { setLineSpacing(0f, 1.1f) }, lp(-1, -2, 10))
                val b = k.primaryButton("Try again") {}
                b.isEnabled = false; b.alpha = 0.45f; b.minWidth = c.dp(112)
                b.contentDescription = "Try again ${app.name}. ${DesktopNames.being(run)}"
                if (phone) card.addView(b, lp(-1, -2, 12)) else head.addView(b, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(12) })
            }
            "none" -> {}
            else -> {
                val word = tv(statusWord(status), 13f, t.text2)
                head.addView(word, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(12) })
                card.contentDescription = "${spoken(app)}, ${statusWord(status)}"
                card.isFocusable = false
            }
        }
        return card
    }

    private fun rowView(app: AppCatalog.App, state: State): View {
        multiRun()?.takeIf { app.id in it.ids }?.let { return multiRow(app, state, it) }
        if (selecting) return selectRow(app, state)
        val k = c.kit; val t = c.t
        val run = (DesktopInstall.state as? DesktopInstall.State.Running)?.takeIf { it.isApp && it.system == c.systemId && it.desktop == "app:${app.id}" }
        val failure = if (run == null) DesktopInstall.appFailures["${c.systemId}/${app.id}"] else null
        val reason = blockReason()
        val card = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            background = k.shape(t.surface, 16, t.line)
            setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
        }
        val head = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(tile(app), lp(c.dp(40), c.dp(40)).apply { rightMargin = c.dp(12) })
        val texts = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(nameLine(app))
        texts.addView(tv(lineOf(app, state), 13f, t.muted).apply { setLineSpacing(0f, 1.1f) }, lp(-2, -2, 3))
        addAbout(texts, app)
        head.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        card.addView(head, lp(-1, -2))

        // the one control: at the end of the row, vertically centred (long text wraps under the name)
        fun place(btn: View) {
            (btn as? TextView)?.minWidth = c.dp(if (phone) 88 else 112) // one width, so the buttons' edges line up down the list
            head.addView(btn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(12) })
        }
        fun off(b: TextView, label: String, why: String?) {
            b.isEnabled = false; b.alpha = 0.45f
            b.contentDescription = listOfNotNull("$label ${app.name}", why).joinToString(". ")
        }

        if (run != null) {
            card.tag = "$ROW_TAG${app.id}"
            card.isFocusable = true
            card.contentDescription = "${spoken(app)}. ${DesktopNames.being(run)}"
            val status = tv(statusText(run), 13f, t.text2)
            card.addView(status, lp(-2, -2, 12))
            val fill = FrameLayout.LayoutParams(0, c.dp(6))
            val bar = FrameLayout(c.host).apply {
                background = k.shape(t.line, 3)
                contentDescription = "${DesktopNames.being(run)}, ${run.percent} percent"
                addView(View(c.host).apply { background = k.shape(t.text, 3) }, fill)
            }
            card.addView(bar, lp(-1, c.dp(6), 10))
            bar.post { fill.width = bar.width * run.percent / 100; bar.getChildAt(0)?.layoutParams = fill }
            val activity = DesktopInstall.activityView(c.host, t, run.activity)
            card.addView(activity, lp(-1, -2, 8))
            live[app.id] = Live(status, bar, fill, activity)
            when {
                DesktopInstall.cancelling -> card.addView(k.note("Cancelling…").apply { setTextColor(t.text2) }, lp(-2, -2, 10))
                run.cancellable -> place(k.outlineButton("Cancel") { DesktopInstall.cancel(c.paths); follow() }.apply { contentDescription = "Cancel ${app.name}"; tag = "$CANCEL_TAG${app.id}" })
                run.op != "remove" && run.phase != DesktopInstall.PHASE_PATCH ->
                    card.addView(k.note("Cannot be cancelled while installing").apply { setTextColor(t.text2) }, lp(-2, -2, 10))
            }
            return card
        }

        failure?.let { f ->
            card.addView(tv(f.reason, 13f, t.danger).apply {
                setLineSpacing(0f, 1.1f)
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            }, lp(-1, -2, 10))
        }

        val busyHere = checking == app.id
        // an installed bundle: Update (a newer one is listed), Open (this system runs it), Remove
        val bundleSet = if (app.isBundle && !busyHere) DesktopInstall.bundleButtons(state, canOpen) else emptyList()
        if (bundleSet.isNotEmpty()) {
            val box = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
            bundleSet.forEachIndexed { i, label ->
                val btn = when (label) {
                    "Update" -> k.primaryButton(label) { update(app) }
                    "Open" -> k.outlineButton(label) { open(app) }
                    else -> k.outlineButton(label) { removeBundle(app) }
                }
                // the first button keeps the row's tag (the focus goes back to it); the others carry their word
                btn.tag = if (i == 0) tag(app.id) else tag("${app.id}:${label.lowercase()}")
                btn.contentDescription = "$label ${app.name}"
                if (label != "Open" && (reason != null || checking != null || refreshing)) off(btn, label, reason)
                btn.minWidth = c.dp(if (phone) 88 else 112)
                val blp = if (phone) LinearLayout.LayoutParams(0, -2, 1f) else LinearLayout.LayoutParams(-2, -2)
                if (i > 0) blp.leftMargin = c.dp(8)
                box.addView(btn, blp)
            }
            // a phone: under the name, the whole width; a tablet: at the end of the row
            if (phone) card.addView(box, lp(-1, -2, 12)) else head.addView(box, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = c.dp(12) })
            return card
        }
        val label = when {
            busyHere -> "Checking…"
            state == State.NOT_AVAILABLE -> null
            failure != null -> "Try again"
            state == State.NOT_INSTALLED -> "Install"
            state == State.NEEDS_PATCH -> "Patch"
            else -> "Remove"
        }
        if (label != null) {
            val onClick = { act(app, state) }
            // Install, Patch and Try again are solid accent with the white label; Remove is an outline
            val btn = when {
                state == State.INSTALLED && failure == null || busyHere && state == State.INSTALLED -> k.outlineButton(label) { onClick() }
                else -> k.primaryButton(label) { onClick() }
            }
            btn.tag = tag(app.id)
            if (state == State.NOT_INSTALLED && !app.isBundle && !busyHere) selectable(btn, app, android.widget.Button::class.java.name)
            btn.contentDescription = "$label ${app.name}"
            if (reason != null || checking != null || refreshing) off(btn, label, reason)
            place(btn)
        }
        // (a bundle is installed on its own: no long press starts Select mode from its row)
        if (state == State.NOT_INSTALLED && !app.isBundle) selectable(card, app)
        if (state == State.NOT_AVAILABLE) {
            val why = "Not available on ${AppCatalog.distroName(distro)}"
            val box = k.disabled(card, why)
            box.contentDescription = "${spoken(app)}. ${app.line}. $why"
            return box
        }
        return card
    }

    // ---- actions

    private fun act(app: AppCatalog.App, state: State) {
        if (blockReason() != null || checking != null || refreshing) return
        when (state) {
            State.NOT_INSTALLED -> if (distro == "arch") confirmInstallWithSize(app) else go(app, "install")
            State.NEEDS_PATCH -> go(app, "patch")
            State.INSTALLED, State.UPDATE -> if (app.isBundle) removeBundle(app) else checkRemove(app)
            State.NOT_AVAILABLE -> {}
        }
    }

    /** This system runs and its installer knows bundles: an installed bundle's row offers Open (read on the follow tick). */
    private var canOpen = false

    /**
     * Open on a bundle's row: its main launcher through the launch pipe (the window comes forward when it is already open), then
     * the desktop comes in front of Settings so the window is seen (in per-app mode the window is its own and comes up by itself).
     */
    private fun open(app: AppCatalog.App) {
        val id = app.launchers(distro).firstOrNull()
        if (id == null || !c.isRunning || !GuestApps(c.paths).launch(id)) {
            android.widget.Toast.makeText(c.host, "${app.name} could not be opened.", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        if (!Compositor.perAppNow) c.host.startActivity(Intent(c.host, DesktopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Update: the same request as Install, after the question when Windows programs are open. */
    private fun update(app: AppCatalog.App) {
        if (blockReason() != null || checking != null || refreshing) return
        askOpen(app, "Update ${app.name}?") { go(app, "install") }
    }

    /** Remove of a bundle: the question when Windows programs are open (its Continue removes), else the usual confirmation. */
    private fun removeBundle(app: AppCatalog.App) {
        if (blockReason() != null || checking != null || refreshing) return
        askOpen(app, "Remove ${app.name}?", plain = { checkRemove(app) }) { go(app, "remove") }
    }

    /**
     * Asks the running Linux how many Windows programs are open; above 0, or no answer (the count is not known), one question ([title],
     * the count or that some may be open), whose Continue runs [then] (the installer stops the programs itself); none open runs [plain].
     */
    private fun askOpen(app: AppCatalog.App, title: String, plain: (() -> Unit)? = null, then: () -> Unit) {
        val none = plain ?: then
        checking = app.id; render()
        DesktopInstall.windowsOpen(c.paths) { n ->
            c.onUi {
                checking = null
                if (stopped) return@onUi
                render()
                if (n != null && n <= 0) { none(); return@onUi }
                c.kit.confirm(title, DesktopInstall.windowsQuestion(n), "Continue", false) { then() }.also { dialog = it; it.show(); syncHold() }
            }
        }
    }

    private fun go(app: AppCatalog.App, op: String) {
        if (DesktopInstall.startApp(c.host, c.paths, c.systemId, app.id, op)) follow() else { shownKey = ""; follow() }
    }

    /** Arch updates the system with every install: the person is told, with the real size, before a long install starts. */
    private fun confirmInstallWithSize(app: AppCatalog.App) {
        val k = c.kit; val t = c.t
        lateinit var dlg: Dialog
        val body = k.note("Checking the size").apply { setTextColor(t.text2); textSize = 15f }
        val go = k.primaryButton("Install") { dlg.dismiss(); go(app, "install") }.apply { isEnabled = false; alpha = 0.45f }
        val col = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv("Install ${app.name}?", 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(body, lp(-1, -2, 10))
            addView(LinearLayout(c.host).apply {
                gravity = Gravity.END
                addView(k.textButton("Cancel") { dlg.dismiss() })
                addView(go, lp(-2, -2).apply { leftMargin = c.dp(8) })
            }, lp(-1, -2, 20))
        }
        dlg = k.sheet(col)
        dialog = dlg
        dlg.show()
        syncHold()
        DesktopInstall.sizeOf(c.paths, "app:${app.id}") { dl ->
            c.onUi {
                if (stopped || !dlg.isShowing) return@onUi
                val size = dl?.let { b -> " about ${sizeLabel(b)} to download" }
                body.text = "Arch Linux also updates the system with every install" + (size?.let { ":$it." } ?: ".")
                go.isEnabled = true; go.alpha = 1f
            }
        }
    }

    private fun checkRemove(app: AppCatalog.App) {
        checking = app.id; render()
        DesktopInstall.planRemove(c.paths, app.id) { plan ->
            c.onUi {
                checking = null
                if (stopped) return@onUi
                render()
                val k = c.kit
                when (plan) {
                    is DesktopInstall.RemovePlan.Ok ->
                        k.confirm("Remove ${app.name}?", "The app and the packages only it needed are removed. Your files and its settings stay.", "Remove ${app.name}", true) { go(app, "remove") }
                    is DesktopInstall.RemovePlan.Refused -> {
                        val names = plan.pkgs.take(8).joinToString(", ") + if (plan.pkgs.size > 8) " and ${plan.pkgs.size - 8} more" else ""
                        k.notice("${app.name} was not removed", "$names would be removed with it. Remove it in a terminal if you want that.")
                    }
                    DesktopInstall.RemovePlan.Unknown -> k.notice("${app.name} was not removed", "The removal could not be checked. Try again.")
                }.also { dialog = it; it.show(); syncHold() }
            }
        }
    }

    // ---- Select mode, the bar, the confirmation, the message

    private fun multiRun() = (DesktopInstall.state as? DesktopInstall.State.Running)?.takeIf { it.isMulti && it.system == c.systemId }

    private fun selectEnabled() = blockReason() == null && checking == null && !refreshing && support == DesktopInstall.Support.YES

    /** The hint under the chips: how to start Select mode, or how to use and leave it; the note when the installer is too old. */
    private fun updateSelectUi() {
        selectHint.text = if (selecting) "Tap apps to add or remove them. Back leaves select mode." else "Long-press an app to select several"
        selectHint.visibility = if (selecting || selectEnabled()) View.VISIBLE else View.GONE
        selectNote.visibility = if (support == DesktopInstall.Support.OLD && !selecting && c.isRunning) View.VISIBLE else View.GONE
    }

    override val holdsBack: Boolean get() = selecting

    /** Back leaves select mode (and drops the selection); false when the page is not in it. */
    override fun onBack(): Boolean {
        if (!selecting) return false
        leaveSelecting()
        return true
    }

    private fun leaveSelecting() {
        selecting = false; selected.clear(); sizeChanged()
        syncHold()
        shownKey = ""
        render()
        backChanged()
    }

    /** A long press on a row of an app that is not installed: select mode starts with that row ticked. */
    private fun enterSelecting(app: AppCatalog.App) {
        if (selecting || !selectEnabled()) return
        selecting = true
        selected.clear(); selected.add(app.id)
        Haptics.tick(rows, Haptics.Kind.KEY_LOCK)
        syncHold()
        sizeChanged()
        shownKey = ""
        render()
        backChanged()
    }

    /** Long-press and TalkBack's "Select" action on [v]; [base] keeps the view's own class name. */
    private fun selectable(v: View, app: AppCatalog.App, base: String? = null) {
        v.setOnLongClickListener { enterSelecting(app); true }
        v.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (base != null) info.className = base
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(ACTION_SELECT, "Select"))
            }
            override fun performAccessibilityAction(host: View, action: Int, args: android.os.Bundle?): Boolean {
                if (action == ACTION_SELECT) { enterSelecting(app); return true }
                return super.performAccessibilityAction(host, action, args)
            }
        }
    }

    private fun toggle(id: String) {
        if (blockReason() != null) return
        if (!selected.remove(id)) {
            // one operation takes MULTI_MAX apps (startApps refuses more): the tick is refused here, not the selection lost at Install
            if (selected.size >= DesktopInstall.MULTI_MAX) {
                android.widget.Toast.makeText(c.host, "At most ${DesktopInstall.MULTI_MAX} apps at a time", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            selected.add(id)
        }
        if (selected.isEmpty()) { leaveSelecting(); return }
        sizeChanged()
        val paint = tickers[id]
        if (paint != null) paint() else render()
    }

    private fun sizeChanged() {
        szHandler.removeCallbacksAndMessages(null)
        szGen++
        sz = Sz.CHECKING
        if (selected.isEmpty()) { updateBar(); return }
        val ids = selected.toList(); val gen = szGen
        szHandler.postDelayed({ askSize(ids, gen) }, 600)
        updateBar(); confirmRefresh?.invoke()
    }

    /** Asks for the size of [ids] ([gen]: the selection's number; an answer for an older one is dropped). */
    private fun askSize(ids: List<String>, gen: Int, then: (() -> Unit)? = null) {
        val limit = if (distro == "arch" && szFirstArch) 180_000L else 15_000L
        DesktopInstall.sizeOfApps(c.paths, ids, limit) { dl, approx ->
            c.onUi {
                // the long wait holds until one Arch answer has arrived (its first size fetches the lists)
                if (dl != null) szFirstArch = false
                if (stopped || gen != szGen) return@onUi
                if (dl == null) sz = Sz.FAILED else { sz = Sz.READY; szDl = dl; szApprox = approx }
                updateBar(); confirmRefresh?.invoke(); then?.invoke()
            }
        }
    }

    private fun sizeText(): String? = when (sz) {
        Sz.CHECKING -> null
        Sz.FAILED -> null
        Sz.READY -> "${if (szApprox > 0) "about " else ""}${sizeLabel(szDl + szApprox)}"
    }

    private fun installLabel(): String {
        val n = selected.size
        val head = if (n == 1) "Install 1 app" else "Install $n apps"
        return when (sz) { Sz.CHECKING -> "$head · Checking the size"; Sz.FAILED -> head; Sz.READY -> "$head · ${sizeText()}" }
    }

    private fun joinNames(names: List<String>) = when (names.size) {
        0 -> ""; 1 -> names[0]; else -> names.dropLast(1).joinToString(", ") + " and " + names.last()
    }

    /** The bar's two forms are built once: the install button, and the running block (status, bar, activity line, Cancel or its note). */
    private fun buildBar() {
        val k = c.kit; val t = c.t
        installBtn = k.primaryButton("Install") { confirmInstall(selected.toList()) }.apply { tag = "kestrel-app-install-selected" }
        idleBox = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            // a phone: the whole width; a tablet: at most 420 dp, at the right
            if (phone) addView(installBtn, LinearLayout.LayoutParams(-1, -2))
            else addView(installBtn, LinearLayout.LayoutParams(c.dp(420), -2).apply { gravity = Gravity.END })
        }
        runStatus = tv("", 13f, t.text2)
        runFill = FrameLayout.LayoutParams(0, c.dp(6))
        runBar = FrameLayout(c.host).apply {
            background = k.shape(t.line, 3)
            addView(View(c.host).apply { background = k.shape(t.text, 3) }, runFill)
        }
        runActivity = DesktopInstall.activityView(c.host, t, "")
        runCancel = k.outlineButton("Cancel") { DesktopInstall.cancel(c.paths); follow() }.apply { tag = "$CANCEL_TAG-bar"; minWidth = c.dp(112) }
        runNote = k.note("").apply { setTextColor(t.text2) }
        runBox = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            addView(runStatus, lp(-2, -2))
            addView(runBar, lp(-1, c.dp(6), 10))
            addView(runActivity, lp(-1, -2, 8))
            addView(runCancel, lp(-2, -2, 10))
            addView(runNote, lp(-2, -2, 10))
        }
        barView = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(10))
            addView(idleBox, LinearLayout.LayoutParams(-1, -2))
            addView(runBox, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun fillRun(s: DesktopInstall.State.Running) {
        runStatus.text = statusText(s)
        runBar.contentDescription = "${DesktopNames.being(s)}, ${s.percent} percent"
        runBar.post { runFill.width = runBar.width * s.percent / 100; runBar.getChildAt(0)?.layoutParams = runFill }
        runActivity.text = s.activity
        runActivity.visibility = if (s.activity.isEmpty()) View.GONE else View.VISIBLE
        val cancelling = DesktopInstall.cancelling
        runCancel.visibility = if (s.cancellable && !cancelling) View.VISIBLE else View.GONE
        runCancel.contentDescription = "Cancel installing ${DesktopNames.of(s.desktop)}"
        runNote.text = if (cancelling) "Cancelling…" else if (!s.cancellable) "Cannot be cancelled while installing" else ""
        runNote.visibility = if (runNote.text.isEmpty()) View.GONE else View.VISIBLE
    }

    /** Shows or hides the bar in the dock and brings its text up to date. */
    private fun updateBar() {
        if (!built) return
        val run = multiRun()
        val idle = selecting && selected.isNotEmpty() && run == null
        val show = idle || run != null
        if (show && barView.parent == null) c.ui.dock.addView(barView, LinearLayout.LayoutParams(-1, -2))
        if (!show && barView.parent != null) c.ui.dock.removeView(barView)
        idleBox.visibility = if (idle) View.VISIBLE else View.GONE
        runBox.visibility = if (run != null) View.VISIBLE else View.GONE
        if (idle) {
            installBtn.text = installLabel()
            val off = blockReason() != null
            installBtn.isEnabled = !off; installBtn.alpha = if (off) 0.45f else 1f
            installBtn.contentDescription = installLabel() + (blockReason()?.let { ". $it" } ?: "")
        }
        if (run != null) fillRun(run)
    }

    /** "Install N apps?": the names, the size (or that it is being worked out), and Arch's note; Install waits for the size. */
    private fun confirmInstall(ids: List<String>) {
        if (blockReason() != null || ids.isEmpty() || ids.size > DesktopInstall.MULTI_MAX) return
        val cat = catalog ?: return
        val apps = ids.mapNotNull { cat.find(it) }
        if (apps.isEmpty()) return
        val k = c.kit; val t = c.t
        lateinit var dlg: Dialog
        val body = k.note("").apply { setTextColor(t.text2); textSize = 15f }
        val go = k.primaryButton("Install") { dlg.dismiss(); installSelected(apps) }
        val same = ids == selected.toList()
        fun refresh() {
            // the page's own answer holds for its selection; another list (Try again) is asked for here
            val state = if (same) sz else dState
            val txt = when (state) {
                Sz.CHECKING -> "Checking the size"
                Sz.FAILED -> "The size could not be worked out."
                Sz.READY -> ": about ${sizeLabel(if (same) szDl + szApprox else dDl + dApprox)} to download."
            }
            val names = joinNames(apps.map { it.name })
            body.text = (if (state == Sz.READY) "$names$txt" else "$names. $txt") + (if (distro == "arch") " Arch Linux also updates the system with every install." else "")
            val waiting = state == Sz.CHECKING
            go.isEnabled = !waiting; go.alpha = if (waiting) 0.45f else 1f
        }
        confirmRefresh = { refresh() }
        val col = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            addView(tv(if (apps.size == 1) "Install ${apps[0].name}?" else "Install ${apps.size} apps?", 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(body, lp(-1, -2, 10))
            addView(LinearLayout(c.host).apply {
                gravity = Gravity.END
                addView(k.textButton("Cancel") { dlg.dismiss() })
                addView(go, lp(-2, -2).apply { leftMargin = c.dp(8) })
            }, lp(-1, -2, 20))
        }
        dlg = k.sheet(col)
        dialog = dlg
        dlg.setOnDismissListener {
            confirmRefresh = null
            // the answer the page was waiting for is asked again when the dialog took it
            if (selecting && selected.isNotEmpty() && sz == Sz.CHECKING) sizeChanged()
        }
        // one request counts: this one replaces the bar's pending one
        szHandler.removeCallbacksAndMessages(null)
        szGen++
        val gen = szGen
        dState = Sz.CHECKING
        if (same) sz = Sz.CHECKING
        refresh()
        dlg.show()
        syncHold()
        val limit = if (distro == "arch" && szFirstArch) 180_000L else 15_000L
        DesktopInstall.sizeOfApps(c.paths, ids, limit) { dl, approx ->
            c.onUi {
                if (dl != null) szFirstArch = false
                if (stopped || gen != szGen) return@onUi
                if (dl == null) { dState = Sz.FAILED; if (same) sz = Sz.FAILED } else { dState = Sz.READY; dDl = dl; dApprox = approx; if (same) { sz = Sz.READY; szDl = dl; szApprox = approx } }
                updateBar(); refresh()
            }
        }
    }
    // the confirmation's own size, for a list other than the selection
    private var dState = Sz.CHECKING
    private var dDl = 0L
    private var dApprox = 0L

    /** Install was chosen: leave Select mode, then one app goes the way a row does, several as one operation. */
    private fun installSelected(apps: List<AppCatalog.App>) {
        // a refused start (an operation runs, or the list is out of range) keeps the selection for another try
        val ids = apps.map { it.id }
        if (apps.size > 1 && !DesktopInstall.startApps(c.host, c.paths, c.systemId, ids)) {
            android.widget.Toast.makeText(c.host, "Could not start the install. Try again in a moment.", android.widget.Toast.LENGTH_SHORT).show()
            sizeChanged(); updateBar()
            return
        }
        selecting = false; selected.clear(); szHandler.removeCallbacksAndMessages(null); szGen++; sz = Sz.CHECKING
        syncHold()
        shownKey = ""
        scrollToTop()
        if (apps.size == 1) { go(apps[0], "install"); return }
        follow()
    }

    /** The running bar and the top line are at the top: the page goes there when an operation starts, so it stays in view. */
    private fun scrollToTop() { c.ui.scroll.post { c.ui.scroll.smoothScrollTo(0, 0) } }

    private var shownMsg: String? = null

    /** The one message after a selection failed as a whole, above the rows. */
    private fun updateMessage() {
        msgBox.removeAllViews()
        if (DesktopInstall.running) return
        val m = DesktopInstall.multiMessage[c.systemId] ?: return
        val k = c.kit; val t = c.t
        val card = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL
            background = k.shape(t.surface, 16, t.danger)
            setPadding(c.dp(14), c.dp(12), c.dp(14), c.dp(12))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        card.addView(tv(m.sentence, 14f, t.danger).apply { setLineSpacing(0f, 1.1f) }, lp(-1, -2))
        val row = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        row.addView(k.textButton("Dismiss") { DesktopInstall.dismissMessage(c.host, c.systemId); shownKey = ""; follow() }.apply { tag = "kestrel-app-dismiss" })
        row.addView(k.primaryButton("Try again") { tryAgain(m) }.apply { tag = "kestrel-app-try-again" }, lp(-2, -2).apply { leftMargin = c.dp(8) })
        card.addView(row, lp(-1, -2, 12))
        msgBox.addView(card, lp(-1, -2).apply { bottomMargin = c.dp(10) })
        // a message that appears now is brought into view once
        if (shownMsg != m.token) { shownMsg = m.token; msgBox.post { msgBox.requestRectangleOnScreen(android.graphics.Rect(0, 0, msgBox.width, msgBox.height), false) } }
    }

    /** Try again: the message's apps that still are not installed and have no failure of their own; Arch asks first. */
    private fun tryAgain(m: DesktopInstall.MultiMessage) {
        if (blockReason() != null || checking != null || refreshing) return
        val cat = catalog ?: return
        val ids = m.ids.filter { states[it] == State.NOT_INSTALLED && DesktopInstall.appFailures["${c.systemId}/$it"] == null }
        if (ids.isEmpty()) { DesktopInstall.dismissMessage(c.host, c.systemId); shownKey = ""; follow(); return }
        val apps = ids.mapNotNull { cat.find(it) }
        if (distro == "arch") { confirmInstall(ids); return }
        installSelected(apps)
    }

    // ---- following the operation

    private fun updateProgress(s: DesktopInstall.State.Running) {
        if (s.isMulti) { fillRun(s); return }
        val id = s.desktop.removePrefix("app:")
        val l = live[id] ?: return
        l.status.text = statusText(s)
        l.activity.text = s.activity
        l.activity.visibility = if (s.activity.isEmpty()) View.GONE else View.VISIBLE
        l.bar.contentDescription = "${DesktopNames.being(s)}, ${s.percent} percent"
        l.fill.width = l.bar.width * s.percent / 100
        l.bar.getChildAt(0)?.layoutParams = l.fill
    }

    /** Follows the shared operation state (also one started before this page was recreated, or by the terminal command). */
    private fun follow() {
        if (stopped || !built) return
        c.ticker.removeCallbacksAndMessages(null)
        if (!DesktopInstall.running) DesktopInstall.observe(c.host, c.paths, c.systemId)
        DesktopInstall.syncRecord(c.host, c.paths, c.systemId)
        val s = DesktopInstall.state as? DesktopInstall.State.Running
        // the record of a several-apps operation of this system: its token only; the statuses make the rows redraw when one changes
        val ms = multiRun()
        rec = if (ms != null) DesktopInstall.readRecord(c.paths, c.systemId)?.takeIf { it.token == DesktopInstall.activeToken } else null
        recKey = rec?.apps?.joinToString(",") { "${it.id}:${it.status}" }.orEmpty()
        support = if (c.isRunning) DesktopInstall.multiSupport(c.paths, c.systemId) else DesktopInstall.Support.UNKNOWN
        canOpen = c.isRunning && DesktopInstall.bundleSupport(c.paths, c.systemId)
        val msg = DesktopInstall.multiMessage[c.systemId]
        val key = (s?.let { "run/${it.system}/${it.desktop}/${it.op}/${it.phase}/${it.cancellable}/${DesktopInstall.cancelling}" } ?: "idle/${DesktopInstall.lastBusy}") +
            "/${c.isRunning}/$canOpen/${DesktopInstall.appFailures.size}/$support/$recKey/${msg?.token}/$selecting"
        // an operation ended: the files tell the new states
        if (wasRunning && s == null) { wasRunning = false; refreshing = true; load() }
        if (s != null) wasRunning = true
        if (wasMulti && ms == null) wasMulti = false
        if (ms != null) wasMulti = true
        // the page can be used again: a size asked while the installer was busy is asked again
        val blocked = blockReason() != null
        if (wasBlocked && !blocked && selecting && selected.isNotEmpty() && sz != Sz.READY) sizeChanged()
        wasBlocked = blocked
        if (key != shownKey) { shownKey = key; render() } else if (s != null) updateProgress(s)
        updateTop()
        catalogTick()
        c.ticker.postDelayed({ follow() }, if (s != null) 700 else 2000)
    }

    override fun build() {
        val sec = c.bare("Install apps")
        // single pane: the toolbar already says it
        if (phone) c.ui.page.removeViewAt(c.ui.page.indexOfChild(sec) - 1)
        sec.addView(c.kit.note("Popular apps, set up to run in Kestrel. Installed apps open from the desktop's menu, the Touch shell and Linux apps.")
            .apply { setPadding(0, c.dp(4), 0, c.dp(10)) })
        topLine = c.kit.note("").apply {
            textSize = 14f; setTextColor(c.t.text2)
            setPadding(0, c.dp(4), 0, c.dp(12))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        sec.addView(topLine, LinearLayout.LayoutParams(-1, -2))
        chips = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL }
        // at phone width the chips scroll sideways
        // the scroller spans the page's width with the side padding inside it, so chips leave the edge, not a cut line
        sec.clipChildren = false
        c.ui.page.clipChildren = false; c.ui.page.clipToPadding = false
        // the chips scroll under their own width
        sec.addView(android.widget.HorizontalScrollView(c.host).apply {
            isHorizontalScrollBarEnabled = false
            // a fading edge at the right (and the left once scrolled) so the cut reads as scrolling; the side space is the
            // chips' own padding, not the scroller's, so the fade sits at the screen edge and nothing shows beyond it
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(c.dp(24))
            addView(chips.apply { setPadding(c.dp(16), 0, c.dp(8), 0) })
        }, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = -c.dp(16); rightMargin = -c.dp(16); bottomMargin = c.dp(4) })
        selectHint = c.kit.note("Long-press an app to select several").apply { setPadding(0, c.dp(4), 0, c.dp(8)); visibility = View.GONE }
        sec.addView(selectHint, LinearLayout.LayoutParams(-1, -2))
        selectNote = c.kit.note("Restart Linux to install several apps at once.").apply { setTextColor(c.t.text2); setPadding(0, 0, 0, c.dp(8)); visibility = View.GONE }
        sec.addView(selectNote, LinearLayout.LayoutParams(-1, -2))
        drawChips(null)
        msgBox = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        sec.addView(msgBox, LinearLayout.LayoutParams(-1, -2))
        buildBar()
        rows = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        sec.addView(rows, LinearLayout.LayoutParams(-1, -2))
        // a theme or font change recreates the activity: Select mode and the ticks stay (only leaving the page clears them)
        kept?.takeIf { it.system == c.systemId }?.let { k ->
            marked = k.marked
            selecting = k.selecting; selected.addAll(k.ids)
            if (selecting) backChanged()
        }
        kept = null
        built = true
        render()
        if (selecting && selected.isNotEmpty()) sizeChanged()
        paused = false
        syncHold()
        catalogOpened()
        load()
        follow()
    }

    override fun onResume() {
        if (stopped || !built) return
        paused = false
        syncHold()
        DesktopInstall.syncRecord(c.host, c.paths, c.systemId)
        catalogOpened()
        load()
        shownKey = ""
        follow()
    }

    override fun onPause() { paused = true; syncHold() }

    @Volatile private var paused = false

    /** The page is in Select mode or a confirmation of this page is open: a new catalog waits. Off when the page is paused or left. */
    private fun holding(): Boolean = !stopped && !paused && (selecting || dialog?.isShowing == true)

    /**
     * Sets [CatalogCheck.hold] from the page's state (UI thread only, at each transition and on the tick, so a closed dialog is seen
     * within a tick); when the hold ends, a pending catalog is applied off the main thread.
     */
    private fun syncHold() {
        val h = holding()
        if (CatalogCheck.hold == h) return
        CatalogCheck.setHold(h)
        if (!h) CatalogCheck.tryApplyAsync()
    }

    /** The page was opened or came back: the kept catalogs are verified (never deleting what a running Linux started on), then a check runs when it is due. */
    private fun catalogOpened() {
        val app = c.host.applicationContext
        // building and resuming both call this on an open: one prepare runs, and a second one within a few seconds is skipped
        synchronized(Keep) {
            if (openRunning || System.currentTimeMillis() - openedEnd < OPEN_AGAIN_MS) return
            openRunning = true
        }
        thread(name = "kestrel-catalog-open") {
            try {
                try {
                    val tools = GuestTools(app, c.paths).ensure(inUse = setOfNotNull(SessionService.toolsDir?.name))
                    CatalogStore.of(app, c.paths).prepare(tools)
                } catch (e: Exception) { CatalogStore.log("page: prepare failed ($e)") }
                CatalogCheck.maybeCheck(app)
            } finally {
                synchronized(Keep) { openRunning = false; openedEnd = System.currentTimeMillis() }
            }
        }
    }

    /** The idle tick: applies a pending catalog and reads the rows again when the catalog was switched (the scroll position stays: the same views are refilled). */
    private fun catalogTick() {
        syncHold()
        val app = c.host.applicationContext
        val store = CatalogStore.of(app, c.paths)
        if (store.pending != 0L && !applying) {
            applying = true
            thread(name = "kestrel-catalog-apply") {
                try { CatalogCheck.tryApply(app) } finally { applying = false }
            }
        }
        if (!loading && catalog != null && store.generation != loadedGen) load()
    }

    /** Drops the Select mode kept for a configuration change (the section shown is not this page). */
    object Keep {
        fun clear() {
            kept = null
            // a hold kept across the recreate has no page to end it
            if (CatalogCheck.hold) { CatalogCheck.setHold(false); CatalogCheck.tryApplyAsync() }
        }
    }

    private companion object {
        /** Select mode as the page left it for a configuration change (the next page of the same system takes it). */
        class Kept(val system: String, val selecting: Boolean, val ids: List<String>, val marked: Set<String>)
        var kept: Kept? = null
        @Volatile var openRunning = false
        @Volatile var openedEnd = 0L
        const val OPEN_AGAIN_MS = 5_000L
        const val BUTTON_TAG = "kestrel-app-button:"
        const val CANCEL_TAG = "kestrel-app-cancel:"
        const val ROW_TAG = "kestrel-app-row:"
        /** TalkBack's custom action id for a long press: "Select". */
        val ACTION_SELECT = View.generateViewId()
    }

    override fun onDestroy() {
        stopped = true
        c.ticker.removeCallbacksAndMessages(null)
        szHandler.removeCallbacksAndMessages(null)
        // recreated for a configuration change: the next page keeps the selection; leaving the page clears it
        // (the marks of this visit also survive a recreate; Select mode keeps holding a new catalog across it)
        val recreating = c.host.isChangingConfigurations
        kept = if (recreating) Kept(c.systemId, selecting, selected.toList(), marked) else null
        val keepHold = recreating && selecting
        selecting = false; selected.clear()
        if (!keepHold && CatalogCheck.hold) { CatalogCheck.setHold(false); CatalogCheck.tryApplyAsync() }
        try { if (::barView.isInitialized) c.ui.dock.removeView(barView) } catch (_: Exception) {}
        try { dialog?.dismiss() } catch (_: Exception) {}
    }
}

/** The "New" mark's rule as a pure function (unit tested). */
internal object NewMarks {
    class Result(val seen: Set<String>, val marked: Set<String>)

    /**
     * [seen]: every id ever shown, null when it was never written (the first visit ever: all [shown] ids are remembered, none is marked).
     * Otherwise an id of [shown] not in [seen] is marked, and joins [seen]; ids already [marked] in this visit stay marked.
     */
    fun update(seen: Set<String>?, shown: List<String>, marked: Set<String>): Result {
        if (seen == null) return Result(shown.toSet(), marked)
        val fresh = shown.filter { it !in seen }
        return Result(seen + shown, marked + fresh)
    }
}
