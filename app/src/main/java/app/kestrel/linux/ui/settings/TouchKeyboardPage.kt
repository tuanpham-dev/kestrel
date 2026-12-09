package app.kestrel.linux.ui.settings

import app.kestrel.linux.desktop.QuickActions
import android.database.ContentObserver
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.content.Intent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.input.PcPrefs
import app.kestrel.linux.input.TouchpadSettings.Key as PadKey

/**
 * Settings → Touch and keyboard (shared by all systems): direct touch or trackpad, pointer
 * speed, shortcuts, the key row, the Key mappings row (its page is [KeyMappingsPage]) and Alt+Tab capture.
 */
class TouchKeyboardPage(c: SettingsCtx) : Page(c) {
    override val title = "Touch and keyboard"

    private var keyCapture: android.widget.Button? = null
    private var keyCaptureNote: TextView? = null

    /** The shortcut capture's state, again when coming back from Android's accessibility settings. */
    private fun showKeyCapture() {
        val on = app.kestrel.linux.input.KeyCapture.enabled(c.host)
        keyCaptureNote?.text = if (on) "On: with a physical keyboard, Alt+Tab and Android's other shortcuts go to Linux while Kestrel is in front (in Samsung DeX, Alt+Tab stays DeX's own switcher)."
            else "Off. Needed for Alt+Tab where Android still takes it (outside Samsung DeX, or on other devices), and in Samsung DeX for the Meta shortcuts (Meta+E and the like): open Accessibility, then Installed apps → Kestrel keyboard shortcuts, and turn it on."
    }

    /** Draws the Keyboard height choice again (a height dragged on the keyboard while this page was away). */
    private var heightRender: (() -> Unit)? = null

    override fun onResume() { showKeyCapture(); heightRender?.invoke() }

    /**
     * The sentence for a system with KDE Plasma or GNOME in one window, or null for any other: full support
     * (the helper inside the desktop is on for this distribution and kind) or the reduced set.
     */
    private fun nestedNote(): String? {
        val d = app.kestrel.linux.Compositor.desktop(c.host, c.systemId)
        val info = c.info() ?: return null
        if ((d != "plasma" && d != "gnome") || info.shell) return null
        val root = c.paths.rootfsOf(c.systemId)
        val viewer = d == "gnome" && app.kestrel.linux.session.Systems.gnomeViewer(root)
        // KDE's receiver needs the clipboard tool and the X11 property tool in the system (a system made before them has none)
        val tools = d != "plasma" || (listOf("usr/bin/wl-paste", "usr/bin/xprop").all { java.io.File(root, it).let { f -> f.exists() || java.nio.file.Files.isSymbolicLink(f.toPath()) } })
        return NestedTouch.note(d, info.distro, viewer, tools)
    }

    override fun build() {
        val prefs = c.prefs
        val ui = c.ui

        // ── Touch ──────────────────────────────────────────────────────────
        val touch = c.bare("Touch")
        val speedHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        // what the gestures are, under the choice made; the three-finger parts follow the switch below
        val phone = c.host.resources.configuration.screenWidthDp < 600
        fun speed(trackpad: Boolean) {
            speedHolder.removeAllViews()
            val kbd = prefs.getBoolean("kbd_gestures", true)
            val mouse = prefs.getBoolean(app.kestrel.linux.input.MouseChord.PREF, true)
            if (!trackpad) {
                speedHolder.addView(ui.note(TouchHelp.direct(phone, kbd, c.info()?.shell == true, mouse)))
                return
            }
            val row = ui.slider(
                "Pointer speed", 0, 10, ((prefs.getFloat("pointer_speed", 1f) - 0.5f) / 0.25f).toInt().coerceIn(0, 10),
                { p -> "%.2f".format(java.util.Locale.ROOT, 0.5f + p * 0.25f).trimEnd('0').trimEnd('.') + "×" },
            ) { p -> prefs.edit().putFloat("pointer_speed", 0.5f + p * 0.25f).apply() }
            // pointer speed applies to trackpad mode only; under Direct touch it is not shown
            speedHolder.addView(row)
            speedHolder.addView(ui.note(TouchHelp.trackpad(kbd, mouse)))
        }
        // a phone words the two choices shorter than the tablet
        c.cards(touch, listOf(
            SettingsCtx.Opt("direct", "Direct touch", if (phone) "Tap where you want. A tap clicks; two quick taps double-click." else "Tap where you want, like a phone app. A tap clicks; two quick taps double-click."),
            SettingsCtx.Opt("trackpad", "Trackpad", if (phone) "The screen works like a touchpad: precise for small buttons." else "The screen works like a laptop touchpad: precise for small buttons and menus, on the desktop and in app windows"),
        ), prefs.getString(QuickActions.PREF_TOUCH, "direct")!!) { key -> prefs.edit().putString(QuickActions.PREF_TOUCH, key).apply(); speed(key == "trackpad"); true }
        if (!phone) touch.addView(ui.note("Switch quickly: hold three fingers on the desktop, or open Quick actions from the handle on the right edge."), LinearLayout.LayoutParams(-1, -2))
        touch.addView(speedHolder, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })
        speed(prefs.getString(QuickActions.PREF_TOUCH, "direct") == "trackpad")
        // inside KDE Plasma or GNOME, which of the two cases this system is in
        nestedNote()?.let { touch.addView(ui.note(it), LinearLayout.LayoutParams(-1, -2)) }
        // apps that have their own touch choice (quick panel → Touch in <app>); Reset puts them back to automatic
        val perApp = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        fun perAppRow() {
            perApp.removeAllViews()
            val n = app.kestrel.linux.input.TouchChoices.count(c.host, c.systemId)
            if (n == 0) { perApp.visibility = View.GONE; return }
            perApp.visibility = View.VISIBLE
            val card = c.kit.card()
            card.addView(c.kit.titled("Touch per app", "$n ${if (n == 1) "app" else "apps"} in ${c.name} ${if (n == 1) "has its" else "have their"} own choice").apply { setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(4)) })
            ui.button(card, "Reset", null) {
                app.kestrel.linux.input.TouchChoices.reset(c.host, c.systemId)
                if (c.isRunning) app.kestrel.linux.Compositor.setTouchChoices(app.kestrel.linux.input.TouchChoices.wire(c.host, c.systemId))
                perAppRow()
            }
            perApp.addView(card)
        }
        perAppRow()
        touch.addView(perApp, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })
        // the S Pen's two switches, on by default and shared by all systems
        val pen = c.kit.card()
        ui.switch(pen, "Ignore fingers while the S Pen is near", "Your palm can rest on the screen. Two fingers still scroll and zoom.",
            prefs.getBoolean("pen_palm", true)) { on -> prefs.edit().putBoolean("pen_palm", on).apply() }
        ui.switch(pen, "Hover with the S Pen", "Off: Linux hears the pen only when it touches.",
            prefs.getBoolean("pen_hover", true)) { on -> prefs.edit().putBoolean("pen_hover", on).apply() }
        touch.addView(pen, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })
        // the same switch as the quick panel's button
        val keep = c.kit.card()
        ui.switch(keep, "Keep pointer in Linux", app.kestrel.linux.input.PointerKeep.LINE,
            prefs.getBoolean(QuickActions.PREF_POINTER_KEEP, false)) { on -> prefs.edit().putBoolean(QuickActions.PREF_POINTER_KEEP, on).apply() }
        ui.switch(keep, "Hold both mouse buttons for Quick actions", "Hold the left and right buttons of a mouse together for half a second to open the quick panel. Not while a Linux app holds the pointer.",
            prefs.getBoolean(app.kestrel.linux.input.MouseChord.PREF, true)) { on ->
            prefs.edit().putBoolean(app.kestrel.linux.input.MouseChord.PREF, on).apply()
            speed(prefs.getString(QuickActions.PREF_TOUCH, "direct") == "trackpad")
        }
        touch.addView(keep, LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(8) })

        // ── Hardware touchpad: while a Linux app holds the pointer ───
        buildHardwarePad()

        // ── Keyboard ───────────────────────────────────────────────────────
        val keyboard = ui.section("Keyboard")
        // Android's keyboard or the PC keyboard; the PC keyboard's own settings show only while it is chosen
        val kindHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        val pcHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        val extraHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        val extraNote = ui.note("The extra keys row belongs to Android's keyboard.")
        fun showKind(pc: Boolean) {
            pcHolder.visibility = if (pc) View.VISIBLE else View.GONE
            extraHolder.visibility = if (pc) View.GONE else View.VISIBLE
            extraNote.visibility = if (pc) View.VISIBLE else View.GONE
        }
        val pcNow = PcPrefs.isPc(prefs)
        kindHolder.addView(c.kit.titled("Keyboard", "Shared by all systems. A PC keyboard sends real keys: shortcuts, games and terminals work the same everywhere.").apply { setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(8)) })
        kindHolder.addView(options(listOf("Android's keyboard", "PC keyboard"), if (pcNow) 1 else 0) { i ->
            prefs.edit().putString(PcPrefs.KIND, if (i == 1) PcPrefs.KIND_PC else PcPrefs.KIND_ANDROID).apply()
            showKind(i == 1)
        }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(c.dp(16), 0, c.dp(16), c.dp(12)) })
        keyboard.addView(kindHolder)
        // the height; the split halves, on a tablet only
        pcHolder.addView(c.kit.titled("Keyboard height", "Applies at once to an open keyboard").apply { setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(8)) })
        // a preset sets both orientations; a height dragged with the keyboard's handle shows no preset selected
        val heightHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        fun renderHeight() {
            heightHolder.removeAllViews()
            val heights = app.kestrel.linux.input.PcResize.PRESETS
            val sel = app.kestrel.linux.input.PcResize.settingsIndex(prefs.getString(PcPrefs.HEIGHT_P, null), prefs.getString(PcPrefs.HEIGHT_L, null),
                prefs.getString(PcPrefs.HEIGHT, PcPrefs.DEFAULT_HEIGHT))
            heightHolder.addView(options(listOf("Small", "Medium", "Large"), sel) { i ->
                prefs.edit().putString(PcPrefs.HEIGHT, heights[i]).putString(PcPrefs.HEIGHT_P, heights[i]).putString(PcPrefs.HEIGHT_L, heights[i]).apply()
                renderHeight()
            }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(c.dp(16), 0, c.dp(16), c.dp(if (sel < 0) 4 else 12)) })
            if (sel < 0) heightHolder.addView(c.ui.note("Custom: set with the handle on the keyboard's top edge. Pick a size to use it in both orientations."))
        }
        renderHeight()
        heightRender = ::renderHeight
        pcHolder.addView(heightHolder)
        if (app.kestrel.linux.input.PcLayouts.isTablet(c.host)) {
            ui.switch(pcHolder, "Split the keys in landscape", "Two halves at the screen edges for thumb typing, in windows 900 dp wide or more.",
                prefs.getBoolean(PcPrefs.SPLIT, false)) { on -> prefs.edit().putBoolean(PcPrefs.SPLIT, on).apply() }
        }
        // the enlarged key over a pressed character key
        ui.switch(pcHolder, "Key preview", "Show a larger copy of a letter, digit or symbol key above your finger while you press it.",
            prefs.getBoolean(PcPrefs.PREVIEW, true)) { on -> prefs.edit().putBoolean(PcPrefs.PREVIEW, on).apply() }
        keyboard.addView(pcHolder)
        ui.switch(keyboard, "Keyboard shortcuts go to Linux", "The Windows (Meta) key, Alt+Tab and other shortcuts reach Linux apps instead of Android (Samsung devices)",
            prefs.getBoolean("system_keys", true)) { on -> prefs.edit().putBoolean("system_keys", on).apply() }
        val hwHolder = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL; visibility = if (prefs.getBoolean(QuickActions.PREF_KEY_ROW, true)) View.VISIBLE else View.GONE }
        ui.switch(extraHolder, "Extra keys above the keyboard", "Esc, Tab, Ctrl, Alt, Shift, Super, arrows, Home/End, Page Up/Down and F1–F12 while Android's keyboard is open. Tap a modifier for the next key; tap it twice quickly, or hold it, to lock it, and tap it again to release",
            prefs.getBoolean(QuickActions.PREF_KEY_ROW, true)) { on -> prefs.edit().putBoolean(QuickActions.PREF_KEY_ROW, on).apply(); hwHolder.visibility = if (on) View.VISIBLE else View.GONE }
        // with a hardware keyboard connected the row stays away unless this is on (not shown while the row itself is off)
        ui.switch(hwHolder, "Show the extra keys with a hardware keyboard", "Off: the row is hidden while a keyboard is connected, so it never covers the bottom of Linux. It also needs “Extra keys above the keyboard” on",
            prefs.getBoolean("key_row_hw", false)) { on -> prefs.edit().putBoolean("key_row_hw", on).apply() }
        extraHolder.addView(hwHolder)
        keyboard.addView(extraHolder)
        keyboard.addView(extraNote)
        showKind(pcNow)
        // the keyboard's pop-up and the three-finger gestures, on by default and shared by all systems
        ui.switch(keyboard, "Open the keyboard when a text field is tapped", "When off, swipe up with three fingers to show it, down to hide it.",
            prefs.getBoolean(QuickActions.PREF_IME_AUTO, true)) { on -> prefs.edit().putBoolean(QuickActions.PREF_IME_AUTO, on).apply() }
        ui.switch(keyboard, "Three-finger keyboard gestures", "Swipe up or down to show or hide the keyboard; hold for quick actions.",
            prefs.getBoolean("kbd_gestures", true)) { on ->
            prefs.edit().putBoolean("kbd_gestures", on).apply()
            speed(prefs.getString(QuickActions.PREF_TOUCH, "direct") == "trackpad")
        }
        // Key mappings: the row names the first two
        val maps = app.kestrel.linux.input.KeyMappings.list(c.host)
        val names = app.kestrel.linux.input.KeyNames
        val summary = if (maps.isEmpty()) "No mappings: every key reaches Linux as itself"
            else maps.take(2).joinToString(", ") { "${names.source(it.from)} → ${names.target(it.to)}" } + if (maps.size > 2) " and ${maps.size - 2} more" else ""
        ui.button(keyboard, "Key mappings", summary) { c.open("keys") }
        // Alt+Tab and the rest of Android's own shortcuts: only through an accessibility service (the Google Play variant has none)
        if (!app.kestrel.linux.BuildConfig.PLAY) {
            keyCapture = ui.button(keyboard, "Alt+Tab and every other shortcut", null) {
                c.host.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            keyCaptureNote = ui.note(keyboard, "")
            showKeyCapture()
        }

        // ── When the keyboard opens: per system ──────────────────────
        val opens = c.bare("When the keyboard opens")
        c.cards(opens, listOf(
            SettingsCtx.Opt("resize", "Resize the desktop", if (phone) "The desktop ends above the keyboard." else "The desktop ends above the keyboard and the extra keys, and the text cursor stays in view."),
            SettingsCtx.Opt("zoom", "Zoom out", if (phone) "The whole desktop shrinks to fit above the keyboard." else "The whole desktop is scaled down to fit above the keyboard and the extra keys. Nothing is resized or hidden."),
            SettingsCtx.Opt("lift", "Lift the picture", if (phone) "The desktop slides up only as far as the text cursor needs." else "The desktop keeps its size and slides up only as far as the text cursor needs; its top may go out of view."),
        ), c.info()?.keyboardMode ?: "lift") { key -> c.setSystem { it.copy(keyboardMode = key) }; true }
        ui.note(opens, "Applies to ${c.name} the next time the keyboard opens.")
    }

    /**
     * Settings → Hardware touchpad in games and 3D apps: the pad's four settings, each "same as Android" where the app
     * can read Android's value, or chosen here. Where it cannot be read the row says so and offers only On / Off.
     */
    private fun buildHardwarePad() {
        val ctx = c.host
        val book = app.kestrel.linux.input.TouchpadSettings.of(ctx)
                val android = app.kestrel.linux.input.TouchpadSettings.ANDROID
        val card = c.ui.section("Hardware touchpad in games and 3D apps")
        c.ui.note(card, "Applies while a game or 3D app holds the pointer. A physical press on the pad always clicks. Also used while the pointer is kept in Linux.")
        fun changed() = app.kestrel.linux.input.TouchpadSettings.refresh(ctx)
        val unreadable = "Android's setting cannot be read on this device"
        // a change of Android's setting shows in the rows at once (split screen with Android's own settings)
        val renders = ArrayList<() -> Unit>()
        padObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { renders.forEach { it() } }
        }.also { ctx.contentResolver.registerContentObserver(Settings.System.CONTENT_URI, true, it) }

        fun onOff(title: String, key: PadKey, extra: String? = null) {
            val holder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(c.dp(16), c.dp(10), c.dp(16), c.dp(8)) }
            fun render() {
                holder.removeAllViews()
                val r = book.row(key)
                holder.addView(c.kit.titled(title, null))
                val keys = ArrayList<String>(); val labels = ArrayList<String>()
                if (r.readable) { keys += android; labels += "Same as Android (${if (r.androidValue?.trim() == "1") "on" else "off"})" }
                keys += "on"; labels += "On"; keys += "off"; labels += "Off"
                // chosen "same as Android", no longer readable: the default is what applies
                val shown = if (r.lost) key.default else r.choice
                holder.addView(options(labels, keys.indexOf(shown).coerceAtLeast(0)) { i -> book.set(key, keys[i]); changed(); render() },
                    LinearLayout.LayoutParams(-1, -2).apply { topMargin = c.dp(6) })
                if (!r.readable) holder.addView(c.ui.note(unreadable))
                if (extra != null) holder.addView(c.ui.note(extra))
            }
            render()
            renders += ::render
            card.addView(holder)
        }
        onOff("Tap to click", PadKey.TAP)
        // Android has tap dragging of its own only from Android 15 (API 35); before that only Kestrel's applies
        onOff("Tap dragging", PadKey.DRAG,
            if (Build.VERSION.SDK_INT >= 35) "Works while the pointer is kept in Linux. At other times Android's Tap dragging setting applies."
            else "Works only while the pointer is kept in Linux. This Android version has no tap dragging of its own.")
        onOff("Natural scrolling", PadKey.NATURAL)

        // pointer speed: positions 0 to 10 are 0.5x to 3x
        val speedHolder = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        fun speedLabel(p: Int) = "%.2f".format(java.util.Locale.ROOT, 0.5f + p * 0.25f).trimEnd('0').trimEnd('.') + "×"
        fun renderSpeed() {
            speedHolder.removeAllViews()
            val r = book.row(PadKey.SPEED)
            val followAndroid = r.choice == android && r.readable
            if (r.readable) {
                val step = r.androidValue?.trim()?.toIntOrNull()
                val sw = c.ui.switch(speedHolder, "Speed: same as Android",
                    if (step != null) "Android's speed is ${"%.2f".format(java.util.Locale.ROOT, app.kestrel.linux.input.TouchpadSettings.speedOf(step))}×" else null,
                    followAndroid) { on ->
                    book.set(PadKey.SPEED, if (on) android else (book.effective().speed.coerceIn(0.5f, 3f)).toString())
                    changed(); renderSpeed()
                }
            }
            if (!followAndroid) {
                val v = if (r.lost || r.choice == android) 1f else r.choice.toFloatOrNull() ?: 1f
                speedHolder.addView(c.ui.slider("Speed", 0, 10, ((v.coerceIn(0.5f, 3f) - 0.5f) / 0.25f).toInt().coerceIn(0, 10), { p -> speedLabel(p) }) { p ->
                    book.set(PadKey.SPEED, (0.5f + p * 0.25f).toString()); changed()
                })
            }
            if (!r.readable) speedHolder.addView(c.ui.note(unreadable))
        }
        renderSpeed()
        renders += ::renderSpeed
        card.addView(speedHolder)
    }

    /**
     * The kit's segmented control for this page, made for large fonts (Q.F5): each segment is at least 48 dp tall and grows
     * with the font size, its label wraps instead of shrinking, and it is announced as a selectable option.
     */
    private fun options(labels: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout {
        val row = c.kit.segmented(labels, selected, onPick)
        val fs = c.host.resources.configuration.fontScale.coerceAtLeast(1f)
        for (i in 0 until row.childCount) {
            val seg = row.getChildAt(i) as? TextView ?: continue
            seg.minHeight = (c.dp(48) * fs).toInt()
            seg.setPadding(c.dp(12), c.dp(6), c.dp(12), c.dp(6))
            seg.maxLines = 3
            seg.layoutParams = LinearLayout.LayoutParams(0, -1, 1f)
            val on = i == selected
            seg.contentDescription = labels[i]
            seg.accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.RadioButton::class.java.name
                    info.isCheckable = true; info.isChecked = on
                }
            }
        }
        return row
    }

    private var padObserver: ContentObserver? = null

    override fun onDestroy() {
        padObserver?.let { c.host.contentResolver.unregisterContentObserver(it) }
        padObserver = null
    }
}

/**
 * Where the helper inside a nested desktop is switched on: the measured pairs, the
 * same table as `NESTED_HELPER` in `kestrel-plasma` and `kestrel-gnome`. Any other pair, and a KDE system without the
 * helper's tools, keeps the reduced set.
 */
object NestedTouch {
    private val PLASMA = setOf("debian", "fedora", "arch")
    private val GNOME_VIEWER = setOf("ubuntu", "fedora", "arch")
    private val GNOME_NESTED = setOf("debian")

    /** [desktop] is `plasma` or `gnome`; [viewer]: GNOME in Mutter's viewer window; [tools]: the helper's programs are installed. */
    fun full(desktop: String, distro: String, viewer: Boolean, tools: Boolean = true): Boolean = tools && family(distro).let { f -> when (desktop) {
        "plasma" -> f in PLASMA
        "gnome" -> f in (if (viewer) GNOME_VIEWER else GNOME_NESTED)
        else -> false
    } }

    /** The scripts' name for a system's os-release ID: Arch Linux ARM's `archarm` is `arch`. */
    private fun family(distro: String) = if (distro == "archarm") "arch" else distro

    fun name(desktop: String) = if (desktop == "plasma") "KDE Plasma" else "GNOME"

    fun note(desktop: String, distro: String, viewer: Boolean, tools: Boolean = true): String {
        val n = name(desktop)
        return if (full(desktop, distro, viewer, tools)) "Gestures work per app inside $n."
        else "Inside $n, the touch choice applies to the whole desktop, Back cannot close menus, and there is no Copy / Paste bubble."
    }
}

/** The gesture lists of Settings → Touch and keyboard. */
object TouchHelp {
    private const val ARROW = " \u2192 "
    private val MOUSE = "Mouse, left and right held" to "quick actions"

    /** Direct touch as a list, one "gesture → action" per line; [phone] words it shorter, [kbd] is "Three-finger keyboard gestures", [shell] the Touch shell being on. */
    fun direct(phone: Boolean, kbd: Boolean, shell: Boolean, mouse: Boolean = false): String {
        val parts = if (phone) mutableListOf("Tap" to "click", "Two taps" to "double click", "Hold" to "right-click", "Hold, then drag" to "select or move", "Two fingers" to "scroll and zoom")
        else mutableListOf("Tap" to "click", "Two quick taps" to "double click", "Press and hold" to "right-click", "Hold, then drag" to "select or move (X11 and Wine apps)",
            "Two fingers" to "scroll and zoom (X11 and Wine apps, or the app's own)")
        if (kbd) parts += listOf("Three fingers up or down" to "show or hide the keyboard", "Three fingers held" to "quick actions")
        if (mouse) parts += MOUSE
        val text = parts.joinToString("\n") { it.first + ARROW + it.second }
        return if (shell) "$text\nFrom the bottom edge: swipe up for Home, swipe up and hold for Apps. Android's Back goes back in Linux." else text
    }

    /** Trackpad as a list, with the three-finger swipes and hold while their switch is on. */
    fun trackpad(kbd: Boolean, mouse: Boolean = false): String {
        val parts = mutableListOf("One finger" to "move the pointer", "Tap" to "click", "Two-finger tap" to "right click", "Three-finger tap" to "middle click",
            "Two fingers" to "scroll", "Tap, then touch and move" to "drag")
        if (kbd) parts += listOf("Three fingers up or down" to "show or hide the keyboard", "Three fingers held" to "quick actions")
        if (mouse) parts += MOUSE
        return parts.joinToString("\n") { it.first + ARROW + it.second } + "\nThe S Pen and a mouse keep working as usual."
    }
}
