package app.kestrel.linux.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.session.SystemInfo
import app.kestrel.linux.session.Systems
import app.kestrel.linux.ui.DesktopInstall
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.SettingsActivity
import app.kestrel.linux.ui.SettingsUi
import app.kestrel.linux.ui.Theme
import kotlin.concurrent.thread

/**
 * What a Settings page needs: the activity, the system it edits, the building blocks and
 * the per-system helpers. One per [SettingsActivity].
 */
class SettingsCtx(val host: SettingsActivity, val systemId: String, val ui: SettingsUi, val kit: Kit, val t: Theme.Tokens) {
    val paths = Paths(host)
    val prefs = host.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    val ticker = Handler(Looper.getMainLooper())

    fun dp(v: Int) = kit.dp(v)
    fun info(): SystemInfo? = Systems.of(host).get(systemId)

    /** The edited system's name, as the header shows it. */
    val name: String get() = info()?.name?.takeIf { it.isNotBlank() } ?: paths.label(systemId)

    /** Changes the edited system's own values. */
    fun setSystem(change: (SystemInfo) -> SystemInfo) { Systems.of(host).update(systemId, change) }

    /** The edited system is the one Linux starts next; the global preferences the previous release reads follow it only. */
    val isActive: Boolean get() = systemId == paths.system

    /** Linux is running on the edited system: its changes wait for a restart. */
    val isRunning: Boolean get() = SessionService.sessionActive && Paths.running == systemId

    fun onUi(block: () -> Unit) = host.runOnUiThread(block)

    /** Opens another section (the host's list). */
    fun open(section: String) = host.show(section)

    /** Home, the list of systems. */
    fun openHome() {
        host.startActivity(Intent(host, app.kestrel.linux.home.HomeActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        host.finish()
    }

    /** A section whose children are bare cards, no wrapping card: a title, then [content]'s cards with gaps. */
    fun bare(title: String): LinearLayout = ui.section(title).also {
        it.background = null
        it.setPadding(0, 0, 0, 0)
        // the title starts at the cards' left edge
        (ui.page.getChildAt(ui.page.childCount - 2) as? TextView)?.setPadding(0, dp(20), dp(20), dp(8))
    }

    /**
     * One option of [cards]; [disabled] is the reason it cannot be chosen (the disabled pattern).
     * [busy] is for a choice held while an install runs: the card is dimmed and does not react, with no
     * second box around it, because the install card above already says why; TalkBack still reads [busy].
     */
    data class Opt(val key: String, val title: String, val detail: String?, val disabled: String? = null, val busy: String? = null)

    /**
     * Radio cards (the Kit's) for one of several options. Picking one redraws the group and calls
     * [onPick]; [onPick] returns false to refuse it (the group keeps its selection).
     */
    fun cards(parent: ViewGroup, options: List<Opt>, current: String, onPick: (String) -> Boolean): LinearLayout {
        val col = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL }
        var selected = current
        fun fill() {
            col.removeAllViews()
            options.forEach { o ->
                val card = kit.radioCard(o.title, o.detail, null, o.key == selected) {
                    if (o.key != selected && onPick(o.key)) { selected = o.key; fill() }
                }
                if (o.busy != null) card.apply {
                    isEnabled = false; isClickable = false; isFocusable = false; alpha = 0.5f
                    contentDescription = "${o.title}. ${o.busy}"
                }
                col.addView(if (o.disabled != null) kit.disabled(card, o.disabled) else card,
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (col.childCount == 0) 0 else dp(8) })
            }
        }
        fill()
        parent.addView(col, LinearLayout.LayoutParams(-1, -2))
        return col
    }

    /**
     * "Takes effect after Restart Linux", with the button, hidden until [show] says a value of the
     * running system changed.
     */
    fun restartRow(): RestartRow = RestartRow(this)
}

/** The "after Restart Linux" note and its button. */
class RestartRow(private val c: SettingsCtx) {
    private val label: TextView = c.kit.note("").apply { setTextColor(c.t.text2) }
    private val button = c.kit.primaryButton("Restart Linux now") { restart() }
    val view = LinearLayout(c.host).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setPadding(c.dp(4), c.dp(12), c.dp(4), c.dp(4))
        addView(label)
        addView(button, LinearLayout.LayoutParams(-2, -2).apply { topMargin = c.dp(10) })
    }

    /** Shows [text] with the button while Linux runs on this system; nothing otherwise (a stopped system reads the value at its next start). */
    fun show(text: String) {
        if (!c.isRunning) { view.visibility = View.GONE; return }
        label.text = text
        view.visibility = View.VISIBLE
    }

    fun hide() { view.visibility = View.GONE }

    /** Disables the button with [why], or enables it again when null (an install is running). */
    fun block(why: String?) {
        button.isEnabled = why == null
        button.alpha = if (why == null) 1f else 0.5f
        if (why != null) { label.text = why; if (c.isRunning) view.visibility = View.VISIBLE }
    }

    private fun restart() {
        DesktopInstall.guardStop(c.host) {
            button.isEnabled = false
            label.text = "Restarting Linux…"
            thread {
                val stopped = SessionService.stopAndWait(c.host)
                c.onUi {
                    if (!stopped) { button.isEnabled = true; label.text = "Linux did not stop within 45 seconds; try again." }
                    else {
                        c.host.startActivity(Intent(c.host, app.kestrel.linux.desktop.DesktopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                        c.host.finish()
                    }
                }
            }
        }
    }
}

/** A section's page. [build] fills `c.ui.page`. */
abstract class Page(val c: SettingsCtx) {
    abstract val title: String
    abstract fun build()
    open fun onResume() {}
    open fun onPause() {}
    open fun onDestroy() {}
    /** Whether the page has something to undo on Back (Install apps' select mode); call [backChanged] when it changes. */
    open val holdsBack: Boolean get() = false
    /** Back was pressed: true when the page used it (it left a mode), false to go back as usual. */
    open fun onBack(): Boolean = false
    protected fun backChanged() { (c.host as? SettingsActivity)?.updateBack() }
    open fun onPermission(code: Int, granted: Boolean) {}
    open fun onResult(code: Int, resultCode: Int, data: Intent?) {}
}
