package app.kestrel.linux.window

import android.app.Activity
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.widget.FrameLayout
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SessionService
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme
import kotlin.concurrent.thread

/**
 * The launcher window: the Linux system's apps as a grid with a search field, drawn
 * with Kestrel's tokens and kit (light, dark, switching live); a tap
 * starts one (in its own window in DeX) and closes the launcher, a long press pins it to the
 * Android home screen or taskbar. Pinned shortcuts
 * come back here with [EXTRA_APP] and start the app without showing the grid.
 */
class AppsActivity : Activity() {
    private lateinit var apps: GuestApps
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        apps = GuestApps(Paths(this))
        val id = intent.getStringExtra(EXTRA_APP)
        if (id != null) {
            // a pinned shortcut: stay in front until the app's window appears (Android lets a
            // foreground app open windows; Linux may still be starting), at most 20 s
            starting = id
            showStarting()
            Theme.listen(this) { showStarting() }
            val before = AppWindows.count()
            start(id)
            val until = android.os.SystemClock.uptimeMillis() + 20_000
            val check = object : Runnable {
                override fun run() {
                    if (isFinishing) return
                    if (AppWindows.count() > before || android.os.SystemClock.uptimeMillis() > until) finish()
                    else main.postDelayed(this, 300)
                }
            }
            main.postDelayed(check, 300)
            return
        }
        title = "Linux apps"
        build()
        Theme.listen(this) { build() }
        thread(name = "kestrel-apps-scan") {
            val found = apps.list().map { it to apps.iconFor(it) as android.graphics.Bitmap? }
            main.post { if (!isDestroyed) { all = found; refill() } }
        }
    }

    private var starting: String? = null
    /** The scanned apps (null until the scan ends) and the search text, kept across a theme change. */
    private var all: List<Pair<GuestApps.App, android.graphics.Bitmap?>>? = null
    private var query = ""
    private var shown: List<Pair<GuestApps.App, android.graphics.Bitmap?>> = emptyList()
    private lateinit var tk: Theme.Tokens
    private lateinit var kit: Kit
    private var grid: GridView? = null
    private var empty: TextView? = null
    private var emptyBox: View? = null
    private var installEmpty: View? = null

    /** The root, with the system bars' insets as padding and their icons dark or light to suit the theme. */
    private fun frame(content: View): View {
        window.setBackgroundDrawable(ColorDrawable(tk.bg))
        val root = FrameLayout(this).apply {
            addView(content, FrameLayout.LayoutParams(-1, -1))
            setOnApplyWindowInsetsListener { v, ins ->
                val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
                WindowInsets.CONSUMED
            }
        }
        return root
    }

    /**
     * Dark or light system bar icons. Only after setContentView: before it the window has no decor view yet and
     * `window.insetsController` throws, which ended the process and landed on Android's home.
     */
    private fun barIcons() {
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window.insetsController?.setSystemBarsAppearance(if (tk.dark) 0 else light, light)
    }

    private fun showStarting() {
        tk = Theme.tokens(this); kit = Kit(this, tk)
        val msg = TextView(this).apply {
            text = "Starting ${starting.orEmpty()}…"; textSize = 18f; setTextColor(tk.text)
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(kit.dp(24), kit.dp(24), kit.dp(24), kit.dp(24))
        }
        setContentView(frame(msg))
        barIcons()
    }

    /** The launcher's screen from the current tokens: a title, the search field and the grid of apps. */
    private fun build() {
        tk = Theme.tokens(this); kit = Kit(this, tk)
        val phone = resources.configuration.screenWidthDp < 600
        val px = kit.dp(if (phone) 16 else 40)
        val g = GridView(this).apply {
            numColumns = GridView.AUTO_FIT
            columnWidth = kit.dp(112)
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            clipToPadding = false
            selector = ColorDrawable(0)
            setPadding(px - kit.dp(6), kit.dp(8), px - kit.dp(6), kit.dp(24))
            verticalSpacing = 0
            setOnItemClickListener { _, _, pos, _ -> shown.getOrNull(pos)?.let { launchAndClose(it.first.id) } }
            setOnItemLongClickListener { _, _, pos, _ -> shown.getOrNull(pos)?.let { pin(it.first, it.second) }; true }
        }
        grid = g
        val field = kit.field("Search", "Search apps")
        val input = kit.fieldInput(field).apply {
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
            setText(query)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(e: android.text.Editable?) { query = e?.toString() ?: ""; refill() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            // Go on the keyboard starts the only (or first) match
            setOnEditorActionListener { _, _, ev ->
                // a hardware Enter calls this on its down and its up: once
                if ((ev == null || ev.action == android.view.KeyEvent.ACTION_DOWN) && !isFinishing) shown.firstOrNull()?.let { launchAndClose(it.first.id) }
                true
            }
        }
        val none = kit.note("").apply { gravity = Gravity.CENTER; textSize = 15f }
        empty = none
        // the same link in the empty state ("No Linux apps are installed"), under its text
        val installNone = kit.primaryButton("Install apps") { openInstallApps() }
        installEmpty = installNone
        val noneBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
            addView(none, LinearLayout.LayoutParams(-1, -2))
            addView(installNone, LinearLayout.LayoutParams(-2, -2).apply { topMargin = kit.dp(8) })
        }
        emptyBox = noneBox
        val head = TextView(this).apply {
            text = "Linux apps"; textSize = if (phone) 28f else 34f; setTextColor(tk.text)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false; isAccessibilityHeading = true
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // the field does not take the focus by itself (no keyboard each time the launcher opens)
            isFocusableInTouchMode = true
            // the title and the link to Install apps; the title wraps rather than clip when the link needs the room
            addView(LinearLayout(this@AppsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(head, LinearLayout.LayoutParams(0, -2, 1f))
                addView(kit.outlineButton("Install apps") { openInstallApps() }.apply { contentDescription = "Install apps: opens Install apps in Settings" }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = kit.dp(12) })
            }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(px, kit.dp(if (phone) 20 else 32), px, kit.dp(14)) })
            addView(field, LinearLayout.LayoutParams(-1, -2).apply { setMargins(px, 0, px, kit.dp(4)) })
            addView(FrameLayout(this@AppsActivity).apply {
                addView(g, FrameLayout.LayoutParams(-1, -1))
                addView(noneBox, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { setMargins(px, 0, px, 0) })
            }, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        setContentView(frame(page))
        barIcons()
        page.requestFocus()
        refill()
    }

    /** Shows the apps that match the search text (all of them before anything is typed). */
    private fun refill() {
        val list = all
        val t = query.trim().lowercase()
        shown = when {
            list == null -> emptyList()
            t.isEmpty() -> list
            else -> list.filter { (a, _) -> a.name.lowercase().contains(t) || a.id.lowercase().contains(t) }
        }
        grid?.adapter = Adapter(shown)
        empty?.apply {
            text = if (list == null) "Looking for apps…" else if (t.isEmpty()) "No Linux apps are installed." else "No app matches “${query.trim()}”."
        }
        emptyBox?.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        installEmpty?.visibility = if (list != null && t.isEmpty()) View.VISIBLE else View.GONE
    }

    override fun onResume() {
        super.onResume()
        AppWindows.retryPending(this)
    }

    /** The Install apps page of the running system (Settings), and this screen closes. */
    private fun openInstallApps() {
        val paths = Paths(this)
        startActivity(Intent(this, app.kestrel.linux.ui.SettingsActivity::class.java)
            .putExtra("system", Paths.running ?: paths.system).putExtra("section", "apps"))
        finish()
    }

    /** Starts the app and closes the launcher (its window comes up on its own). */
    private fun launchAndClose(id: String) {
        start(id)
        finish()
    }

    /** Starts the session if needed, then the app (the launcher service comes up with the session). */
    private fun start(id: String) {
        SessionService.start(this)
        val ctx = applicationContext
        thread(name = "kestrel-launch") {
            val g = GuestApps(Paths(ctx))
            // up to 20 s for a session that is still starting
            val ok = (0 until 40).any { i -> g.launch(id) || run { Thread.sleep(500); false } }
            if (!ok) main.post { Toast.makeText(ctx, "Linux is not running: could not start $id", Toast.LENGTH_LONG).show() }
        }
    }

    private fun pin(app: GuestApps.App, icon: android.graphics.Bitmap?) {
        val sm = getSystemService(ShortcutManager::class.java)
        if (!sm.isRequestPinShortcutSupported) {
            Toast.makeText(this, "This launcher cannot pin shortcuts", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(this, AppsActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_APP, app.id)
        val info = ShortcutInfo.Builder(this, "app:${app.id}")
            .setShortLabel(app.name)
            .setIcon(icon?.let { Icon.createWithBitmap(it) } ?: Icon.createWithResource(this, android.R.drawable.sym_def_app_icon))
            .setIntent(intent)
            .build()
        sm.requestPinShortcut(info, null)
    }

    private inner class Adapter(val items: List<Pair<GuestApps.App, android.graphics.Bitmap?>>) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(p: Int) = items[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val tile = (convert as? FrameLayout) ?: FrameLayout(this@AppsActivity).apply {
                setPadding(kit.dp(6), kit.dp(6), kit.dp(6), kit.dp(6))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(kit.dp(8), kit.dp(14), kit.dp(8), kit.dp(12))
                    val mask = kit.shape(-1, 16)
                    background = RippleDrawable(ColorStateList.valueOf((tk.text and 0x00FFFFFF) or 0x22000000), kit.shape(tk.surface, 16, tk.line), mask)
                    addView(ImageView(context), LinearLayout.LayoutParams(kit.dp(48), kit.dp(48)))
                    addView(TextView(context).apply {
                        gravity = Gravity.CENTER; maxLines = 2; textSize = 13f; setTextColor(tk.text)
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                    }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = kit.dp(8) })
                }, FrameLayout.LayoutParams(-1, -2))
            }
            val box = tile.getChildAt(0) as LinearLayout
            val (app, icon) = items[p]
            (box.getChildAt(0) as ImageView).apply {
                if (icon != null) setImageBitmap(icon) else setImageResource(android.R.drawable.sym_def_app_icon)
            }
            (box.getChildAt(1) as TextView).text = app.name
            return tile
        }
    }

    companion object {
        const val EXTRA_APP = "app"
    }
}
