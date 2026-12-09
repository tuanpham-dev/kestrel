package app.kestrel.linux.ui

import app.kestrel.linux.BuildConfig
import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.Systems
import app.kestrel.linux.ui.settings.AboutPage
import app.kestrel.linux.ui.settings.DesktopPage
import app.kestrel.linux.ui.settings.DisplayPage
import app.kestrel.linux.ui.settings.InstallAppsPage
import app.kestrel.linux.ui.settings.KeyMappingsPage
import app.kestrel.linux.ui.settings.LicensesPage
import app.kestrel.linux.ui.settings.Page
import app.kestrel.linux.ui.settings.RootPage
import app.kestrel.linux.ui.settings.SettingsCtx
import app.kestrel.linux.ui.settings.SoundPage
import app.kestrel.linux.ui.settings.SystemsPage
import app.kestrel.linux.ui.settings.TouchKeyboardPage
import app.kestrel.linux.ui.settings.WindowsPage

/**
 * Settings: a two-pane host of section pages. From 600 dp the section list and the
 * page sit side by side; narrower, the list replaces the page, with a back control. It edits one
 * system's values: the intent extra `system` (a Home card's Settings), else the active system,
 * and names it in the header. Each section's code is a page class in `ui/settings`.
 */
class SettingsActivity : Activity() {
    /** [parent]: a page opened from another one (not in the list); it highlights and goes back to its parent. */
    private class Section(val key: String, val title: String, val parent: String? = null, val make: (SettingsCtx) -> Page)

    private val sections = listOf(
        Section("systems", "Linux systems") { SystemsPage(it) },
        Section("desktop", "Desktop") { DesktopPage(it) },
        Section("apps", "Install apps") { InstallAppsPage(it) },
        Section("windows", "Windows") { WindowsPage(it) },
        Section("touch", "Touch and keyboard") { TouchKeyboardPage(it) },
        Section("keys", "Key mappings", parent = "touch") { KeyMappingsPage(it) },
        Section("display", "Display") { DisplayPage(it) },
        Section("sound", "Sound") { SoundPage(it) },
        Section("root", "Root mode") { RootPage(it) },
        Section("about", "About") { AboutPage(it) },
        Section("licenses", "Open-source licences", parent = "about") { LicensesPage(it) },
    // the Google Play variant has no Root mode
    ).filterNot { BuildConfig.PLAY && it.key == "root" }

    private companion object {
        /** Line icons on the 24 grid (stroke 1.8, like Home's gear). */
        val ICONS = mapOf(
            "systems" to "M12 3l9 5-9 5-9-5 9-5z M3 12.5l9 5 9-5 M3 17l9 5 9-5",
            "desktop" to "M5 4h14a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z M8 21h8 M12 17v4",
            "apps" to "M4 4h6v6H4z M14 4h6v6h-6z M4 14h6v6H4z M14 14h6v6h-6z",
            "windows" to "M5 4h14a2 2 0 0 1 2 2v12a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2z M3 9h18",
            "touch" to "M5 6h14a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2z M7 10h.01 M11 10h.01 M15 10h.01 M7 14h10",
            "display" to "M12 8a4 4 0 1 0 0 8 4 4 0 0 0 0-8z M12 2v2 M12 20v2 M4.9 4.9l1.4 1.4 M17.7 17.7l1.4 1.4 M2 12h2 M20 12h2 M4.9 19.1l1.4-1.4 M17.7 6.3l1.4-1.4",
            "sound" to "M11 5L6 9H3v6h3l5 4V5z M15.5 8.5a5 5 0 0 1 0 7 M18.5 5.5a9 9 0 0 1 0 13",
            "root" to "M4 17l6-5-6-5 M12 19h8",
            "about" to "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18z M12 11v5 M12 8h.01",
        )
    }

    private lateinit var ctx: SettingsCtx
    private lateinit var kit: Kit
    private lateinit var title: TextView
    private lateinit var subtitle: TextView
    private lateinit var navList: LinearLayout
    private lateinit var content: FrameLayout
    private var wide = false
    private var current: String? = null
    private var page: Page? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val paths = Paths(this)
        val asked = intent.getStringExtra("system")
        val id = asked?.takeIf { Paths.validName(it) && Systems.of(this).get(it) != null } ?: paths.system
        val ui = SettingsUi(this)
        val t = Theme.tokens(this)
        kit = Kit(this, t)
        ctx = SettingsCtx(this, id, ui, kit, t)
        wide = resources.configuration.screenWidthDp >= 600
        current = savedInstanceState?.getString("section") ?: intent.getStringExtra("section") ?: if (wide) "desktop" else null

        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        title = TextView(this).apply { textSize = if (wide) 26f else 22f; setTextColor(t.text); typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL); isAccessibilityHeading = true }
        subtitle = TextView(this).apply { textSize = 14f; setTextColor(t.muted) }
        // the wizard's back control: a round 48 dp button with the chevron (a chip fill from 600 dp, none on a phone)
        val back = app.kestrel.linux.home.Ui.iconButton(kit, app.kestrel.linux.home.Ui.Icon.Kind.BACK, "Back", 48, 22, if (wide) t.chip else 0, t.text2) { onBackPressed() }
        backButton = back
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(if (wide) 40 else 8), dp(if (wide) 20 else 12), dp(if (wide) 40 else 16), dp(if (wide) 20 else 8))
            addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(LinearLayout(this@SettingsActivity).apply {
                orientation = LinearLayout.VERTICAL
                addView(title); addView(subtitle)
            }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
        }

        navList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        content = FrameLayout(this)
        val navScroll = ScrollView(this).apply { addView(navList); isVerticalScrollBarEnabled = false }

        val body = if (wide) LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(navScroll.apply { setPadding(dp(16), dp(12), dp(16), dp(12)) }, LinearLayout.LayoutParams(dp(260), -1))
            addView(View(this@SettingsActivity).apply { setBackgroundColor(t.divider) }, LinearLayout.LayoutParams(dp(1), -1))
            addView(ui.root, LinearLayout.LayoutParams(0, -1, 1f))
        } else FrameLayout(this).apply {
            addView(navScroll.apply { setPadding(dp(16), dp(8), dp(16), dp(24)) })
            addView(ui.root)
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(t.bg)
            // edge to edge: content clears the system bars and cutout
            setOnApplyWindowInsetsListener { v, ins ->
                val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsets.CONSUMED
            }
            addView(header)
            addView(View(this@SettingsActivity).apply { setBackgroundColor(t.divider) }, LinearLayout.LayoutParams(-1, dp(1)))
            addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        })
        this.navScroll = navScroll
        // the bars' background agrees with their icons: where the window does not draw behind the bars (a wide screen), the window's own
        // background and the bar colours are the theme's, so light icons never sit on a dark bar or the other way round
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(t.bg))
        @Suppress("DEPRECATION") run { window.statusBarColor = t.bg; window.navigationBarColor = t.bg }
        // bar icons follow the Kestrel theme, not Android's
        window.insetsController?.setSystemBarsAppearance(
            if (t.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
        showCurrent()
    }

    private lateinit var navScroll: View
    private lateinit var backButton: View

    /** The keyboard order: Back, the section list, then the page's controls (Tab and Shift+Tab walk it; the system's search skips the page). */
    private fun focusOrder(): List<View> {
        val out = ArrayList<View>()
        fun hasFocusableDescendant(g: android.view.ViewGroup): Boolean = (0 until g.childCount).any {
            val c = g.getChildAt(it)
            c.visibility == View.VISIBLE && ((c.isFocusable && c.isEnabled) || (c is android.view.ViewGroup && hasFocusableDescendant(c)))
        }
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            // a scroller that only takes focus after its children (a chip row's HorizontalScrollView) is no stop of its own:
            // it hands focus to a child, and Shift+Tab from that child would land on it and be sent back
            val container = v is android.view.ViewGroup && v.descendantFocusability == android.view.ViewGroup.FOCUS_AFTER_DESCENDANTS && hasFocusableDescendant(v)
            if (v.isFocusable && v.isEnabled && !container) out.add(v)
            if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        out.add(backButton)
        if (navScroll.visibility == View.VISIBLE) walk(navList)
        if (ctx.ui.root.visibility == View.VISIBLE) { walk(ctx.ui.page); walk(ctx.ui.dock) }
        return out
    }

    override fun dispatchKeyEvent(e: android.view.KeyEvent): Boolean {
        if (e.keyCode == android.view.KeyEvent.KEYCODE_TAB && e.action == android.view.KeyEvent.ACTION_DOWN && (e.modifiers and (android.view.KeyEvent.META_ALT_ON or android.view.KeyEvent.META_CTRL_ON)) == 0) {
            val order = focusOrder()
            val at = order.indexOfFirst { it.isFocused }
            if (at >= 0) {
                // a view that does not take the focus (or leaves it where it was) is passed over: the next one is tried
                val step = if (e.isShiftPressed) -1 else 1
                for (i in 1 until order.size) {
                    val next = order[((at + step * i) % order.size + order.size) % order.size]
                    if (next.requestFocus() && next.isFocused) return true
                }
            }
        }
        return super.dispatchKeyEvent(e)
    }

    /** Opens section [key] (also called by a page that points at another). */
    fun show(key: String) {
        current = key
        showCurrent()
    }

    private fun showCurrent() {
        val key = current
        val sec = sections.firstOrNull { it.key == key }
        page?.onDestroy(); page = null
        // Select mode kept for a configuration change comes back only to the page it was left in
        if (sec?.key != "apps") InstallAppsPage.Keep.clear()
        ctx.ui.page.removeAllViews()
        ctx.ui.dock.removeAllViews()
        // the section list
        navList.removeAllViews()
        val d = resources.displayMetrics.density
        for (s in sections.filter { it.parent == null }) {
            val on = wide && s.key == (sec?.parent ?: sec?.key)
            navList.addView(TextView(this).apply {
                text = s.title; textSize = if (wide) 14f else 16f
                val ink = if (on) kit.t.text else kit.t.text3
                setTextColor(ink)
                // a line icon per section, in the line-icon style
                ICONS[s.key]?.let { setCompoundDrawablesRelativeWithIntrinsicBounds(PathIcon(it, ink, (22 * d).toInt()), null, null, null); compoundDrawablePadding = (14 * d).toInt() }
                typeface = android.graphics.Typeface.create(if (on) "sans-serif-medium" else "sans-serif", android.graphics.Typeface.NORMAL)
                gravity = Gravity.CENTER_VERTICAL
                minHeight = (48 * d).toInt()
                setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
                background = kit.pressable(kit.shape(if (on) kit.t.surface2 else 0, 12), 12)
                isClickable = true; isFocusable = true
                isSelected = on
                setOnClickListener { show(s.key) }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (4 * d).toInt() })
        }
        if (sec == null) {
            // narrow, no page open: the list
            title.text = "Settings"
            subtitle.text = ctx.name
            ctx.ui.root.visibility = View.GONE
            navScroll.visibility = View.VISIBLE
            updateBack()
            return
        }
        title.text = if (wide) "Settings" else sec.title
        subtitle.text = if (wide) ctx.name else "Settings: ${ctx.name}"
        ctx.ui.root.visibility = View.VISIBLE
        navScroll.visibility = if (wide) View.VISIBLE else View.GONE
        page = sec.make(ctx).also { it.build() }
        ctx.ui.scroll.scrollTo(0, 0)
        updateBack()
    }

    /** A Home card's Settings for another system while this is open (singleTask): starts over on that system. */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // a link to a section (Linux apps → Install apps) wins over the section that was open: the recreated activity restores `current`
        intent.getStringExtra("section")?.let { current = it }
        recreate()
    }

    /** The window was resized across 600 dp (DeX, split screen): the other layout. */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if ((newConfig.screenWidthDp >= 600) != wide) recreate()
    }

    /** The back gesture on a phone returns from a page to the list (from Android 13; onBackPressed is not called at this targetSdk, and below it carries Back). */
    private val backCb: app.kestrel.linux.BackCallback? =
        if (android.os.Build.VERSION.SDK_INT >= 33) app.kestrel.linux.BackCallback(this) { if (page?.onBack() == true) updateBack() else goBack() } else null
    private fun parentOf(key: String?) = sections.firstOrNull { it.key == key }?.parent
    private fun goBack() { current = parentOf(current); showCurrent() }
    private var backOn = false
    internal fun updateBack() {
        val want = page?.holdsBack == true || current != null && (!wide || parentOf(current) != null)
        if (want == backOn) return
        backOn = want
        if (android.os.Build.VERSION.SDK_INT >= 33) { if (want) backCb?.register() else backCb?.unregister() }
    }

    // the key path below Android 13; the callback above carries Back from 13
    @Suppress("GestureBackNavigation")
    override fun onBackPressed() {
        if (page?.onBack() == true) { updateBack(); return }
        if (current != null && (!wide || parentOf(current) != null)) goBack() else super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        current?.let { outState.putString("section", it) }
    }

    override fun onPause() {
        super.onPause()
        page?.onPause()
    }

    override fun onResume() {
        super.onResume()
        page?.onResume()
    }

    override fun onDestroy() {
        page?.onDestroy()
        ctx.ticker.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    @Deprecated("Activity result API not used in this plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        page?.onResult(requestCode, resultCode, data)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        page?.onPermission(requestCode, grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED)
    }
}
