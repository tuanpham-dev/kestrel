package app.kestrel.linux.create

import app.kestrel.linux.BuildConfig
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import app.kestrel.linux.create.ImageIndex.Image
import app.kestrel.linux.home.Ui
import app.kestrel.linux.session.Creating
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.RootText
import app.kestrel.linux.session.RootMode
import app.kestrel.linux.session.SystemInfo
import app.kestrel.linux.session.Systems
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme
import kotlin.concurrent.thread

/**
 * The new-system wizard: one scrolling form (Name, Distribution,
 * Desktop, Apps, Your Linux account, Display, Graphics, Root mode) with a summary beside it (tablet) or
 * above Create system (phone, under 600 dp... the phone layout takes over under 840 dp).
 *
 * Create system validates, asks for root when Root mode is chosen, writes the choices
 * (all but the password) into the new system's `meta.create`, hands the password to
 * [PasswordHolder] and starts [CreateService].
 *
 * A debuggable build also reads the intent extras `free_mb` (free space to pretend), `no_root`
 * (root as if absent) and `index_url` (the image source), so the states the device itself cannot
 * show can be checked.
 */
class WizardActivity : Activity() {
    private lateinit var paths: Paths
    private lateinit var k: Kit
    private lateinit var t: Theme.Tokens
    private val ui = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null

    // ---- the form's state
    private var name = ""
    private var user = "kestrel"
    // the password fields' content as arrays, so it can be overwritten; never a String of ours
    private var pass = CharArray(0)
    private var pass2 = CharArray(0)
    private var distro = 0
    private var desktop = "xfce"
    private var apps = "minimal"
    /** The name the wizard filled in: while the field holds it or nothing, the choices keep it up to date. */
    private var filledName = ""
    private var shell = false
    private var custom = false
    private var step = 3
    private var gpu = true
    private val gpuDetection by lazy { app.kestrel.linux.ui.settings.GpuDetection.read(this) }
    private var root = false

    private var images: List<Image>? = null
    /** The Google Play variant: the complete XFCE image (a pack of its own); the list's one image is the base image. */
    private var packXfce: Image? = null
    private var loadFailed = false
    private var loading = false
    private var base = ""
    private var creating = false

    // ---- views that change while the form is open
    private lateinit var scroll: ScrollView
    private lateinit var nameField: View
    private lateinit var userField: View
    private lateinit var passField: View
    private lateinit var pass2Field: View
    private lateinit var distroBox: LinearLayout
    private lateinit var desktopBox: LinearLayout
    private lateinit var appsBox: LinearLayout
    private lateinit var displayBox: LinearLayout
    private lateinit var summaryBox: LinearLayout
    private lateinit var phoneSummary: TextView
    private lateinit var createBtns: List<TextView>
    private lateinit var createWhy: List<TextView>
    private var distroError: TextView? = null

    private val debug get() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
    private fun extra(n: String): String? = if (debug) intent?.getStringExtra(n) else null

    private val wide get() = resources.configuration.screenWidthDp >= 840
    private val phoneSmall get() = resources.configuration.screenWidthDp < 600

    /** Android's own scale as a step of the picker (100 to 300 % in 25 % steps). */
    private val androidStep: Int get() = (Math.round(resources.displayMetrics.density.coerceIn(1f, 3f) * 4) - 4).coerceIn(0, 8)
    private fun pct(s: Int) = 100 + 25 * s

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        paths = Paths(this)
        step = androidStep
        // (the Google Play variant has one image source and ignores the extra)
        base = extra("index_url")?.takeIf { !BuildConfig.PLAY }?.let { if (it.endsWith("/")) it else "$it/" } ?: ImageIndex.source(this)
        Theme.listen(this) { build() }
        build()
        loadIndex()
    }

    override fun onStop() {
        dialog?.dismiss(); dialog = null
        super.onStop()
    }

    // ---- data

    private fun loadIndex() {
        loading = true; loadFailed = false
        refreshDistro()
        val b = base
        thread(name = "kestrel-wizard-index") {
            val found = try {
                if (BuildConfig.PLAY) fromPacks(app.kestrel.linux.packs.Packs.get(applicationContext)?.images().orEmpty())
                else ImageIndex.load(b).sortedBy { order(it) }
            } catch (_: Exception) { null }
            ui.post {
                if (isFinishing || isDestroyed) return@post
                loading = false
                images = found?.takeIf { it.isNotEmpty() }
                loadFailed = images == null
                if (images != null) { distro = distro.coerceIn(0, images!!.size - 1) }
                refreshAll()
            }
        }
    }

    /**
     * The Play variant's one Debian entry from its two packs: the base image (the desktops Plasma and GNOME install from
     * Debian) with XFCE added at no download or install size, because the complete XFCE image holds it ([packXfce]).
     */
    private fun fromPacks(list: List<Image>): List<Image> {
        val base = list.firstOrNull { it.url == "pack:debian_base" } ?: return emptyList()
        packXfce = list.firstOrNull { it.url == "pack:debian_xfce" }
        if (packXfce == null) return listOf(base)
        val none = mapOf("minimal" to ImageIndex.DesktopSize(0, 0), "full" to ImageIndex.DesktopSize(0, 0))
        return listOf(base.copy(desktopSets = base.desktopSets + ("xfce" to none)))
    }

    /** The image to install for [d]: the complete XFCE image for XFCE in the Play variant, else [i]. */
    private fun pick(i: Image, d: String): Image = if (BuildConfig.PLAY && d == "xfce") packXfce ?: i else i

    /** XFCE comes ready-made: its image holds the desktop and the app set (Play variant). */
    private fun readyMade(d: String = desktop) = BuildConfig.PLAY && d == "xfce" && packXfce != null

    /** The display order: Debian, Ubuntu, Fedora, Arch Linux ARM; anything else after them. */
    private fun order(i: Image) = listOf("debian", "ubuntu", "fedora", "arch").indexOfFirst { i.distro.lowercase().startsWith(it) }.let { if (it < 0) 9 else it }

    private fun image(): Image? = images?.getOrNull(distro)

    private fun free(): Long = extra("free_mb")?.toLongOrNull()?.times(1_000_000) ?: paths.files.usableSpace

    private fun rootAvailable() = extra("no_root") == null && RootMode.suPresent()

    private fun family(i: Image) = i.distro.lowercase().let { d -> listOf("debian", "ubuntu", "fedora", "arch").firstOrNull { d.startsWith(it) } ?: "" }

    private fun describe(i: Image) = when (family(i)) {
        "debian" -> "Stable; Kestrel’s main system"
        "ubuntu" -> "Ubuntu’s apps and PPAs (no snaps)"
        "fedora" -> "Newest packages, dnf"
        "arch" -> "Rolling release, pacman"
        else -> ""
    }

    private fun desktopName(d: String) = when (d) { "plasma" -> "KDE Plasma"; "gnome" -> "GNOME"; else -> "XFCE" }

    private fun mbText(mb: Long) = if (mb >= 1000) "%.1f GB".format(mb / 1000.0) else "$mb MB"
    private fun bytesText(b: Long) = if (b >= 10_000_000_000L) "${Math.round(b / 1e9)} GB" else if (b >= 1_000_000_000L) "%.1f GB".format(b / 1e9) else "${(b + 999_999) / 1_000_000} MB"

    /** The desktops [i]'s index offers, in the display order; XFCE alone when the index lists none (a single image directory). */
    private fun offered(i: Image): List<String> = offeredDesktops(i.desktopSets.keys)

    /** MB the desktop [d] with the app set [a] adds to [i] (download, installed); null when the index does not say. */
    private fun setSize(i: Image, d: String, a: String) = i.desktopSets[d]?.get(a)

    /** Bytes [i] needs free with [d], [a] and the shell: the download, the unpacked image, the desktop's download and installed size. */
    private fun need(i: Image, d: String, a: String, withShell: Boolean): Long {
        val s = setSize(i, d, a)
        val sh = if (withShell) i.desktops["touch"] else null
        val p = pick(i, d)
        return p.size + p.unpacked + ((s?.download ?: 0) + (s?.installed ?: 0) + (sh?.download ?: 0) + (sh?.installed ?: 0)) * 1_000_000
    }

    /** Why [d] with the app set [a] does not fit in the free space; null when it fits. */
    private fun lockReason(i: Image, d: String, a: String): String? {
        val need = need(i, d, a, false)
        return if (need > free()) "${desktopName(d)} needs ${bytesText(need)} free; ${bytesText(free())} is free." else null
    }

    private fun shellLock(i: Image): String? {
        val s = i.desktops["touch"] ?: return null
        val need = need(i, desktop, apps, false) + (s.download + s.installed) * 1_000_000
        return if (need > free()) "The Touch shell needs ${bytesText(need)} free; ${bytesText(free())} is free." else null
    }

    /** The download in MB: the image, the chosen desktop with its app set, and the shell. */
    private fun downloadMb(): Long? {
        val i = image() ?: return null
        val d = setSize(i, desktop, apps)?.download ?: 0L
        val s = if (shell) i.desktops["touch"]?.download ?: 0L else 0L
        return pick(i, desktop).size / 1_000_000 + d + s
    }

    private fun distroName(i: Image) = when (family(i)) { "debian" -> "Debian"; "ubuntu" -> "Ubuntu"; "fedora" -> "Fedora"; "arch" -> "Arch Linux"; else -> i.label }

    /** Fills the Name from the distribution and desktop while it is empty or still the text filled in before. */
    private fun autofillName() {
        if (!::nameField.isInitialized) return
        val i = image() ?: return
        val input = k.fieldInput(nameField)
        val taken = try { Systems.of(this).list().map { it.name } } catch (_: Exception) { emptyList() }
        val suggestion = NameFill.suggest(distroName(i), desktopName(desktop), taken)
        val cur = input.text.toString()
        val next = NameFill.next(cur, filledName, suggestion)
        // what the field holds is what counts: a name the person typed stays, and so does its absence of a fill
        if (next != cur) input.setText(next)
        if (next == suggestion) filledName = suggestion
    }

    // ---- building the screen

    private fun text(s: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s; textSize = size; setTextColor(color)
        typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
        includeFontPadding = false
    }

    private fun lp(w: Int, h: Int) = LinearLayout.LayoutParams(w, h)
    private fun col() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun readFields() {
        if (!::nameField.isInitialized) return
        name = k.fieldInput(nameField).text.toString()
        user = k.fieldInput(userField).text.toString()
        pass.fill('\u0000'); pass2.fill('\u0000')
        pass = charsOf(k.fieldInput(passField))
        pass2 = charsOf(k.fieldInput(pass2Field))
    }

    private fun charsOf(e: EditText): CharArray = e.text.let { CharArray(it.length).also { c -> android.text.TextUtils.getChars(it, 0, it.length, c, 0) } }

    private fun build() {
        readFields()
        t = Theme.tokens(this)
        k = Kit(this, t)
        window.setBackgroundDrawable(ColorDrawable(t.bg))
        val w = wide
        val px = if (w) 40 else 16

        // the form
        val form = col().apply { setPadding(0, 0, 0, 0) }
        fun section(v: View) = form.addView(v, lp(-1, -2).apply { topMargin = if (form.childCount == 0) 0 else k.dp(if (w) 28 else 26) })

        nameField = k.field("Name", null).also { f ->
            val input = k.fieldInput(f)
            input.setText(name)
            input.minHeight = k.dp(52)
            input.filters = arrayOf(InputFilter.LengthFilter(40))
            input.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            input.hint = "Debian work"
            input.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            input.setOnFocusChangeListener { _, _ -> }
            input.addTextChangedListener(refreshOnChange { k.setError(nameField, null) })
            restyleLabel(f, true)
        }
        section(col().apply {
            addView(nameField)
            if (w) addView(text("Shown on the home screen and in Android's recent apps.", 13f, t.muted), lp(-2, -2).apply { topMargin = k.dp(10) })
        })

        distroBox = col()
        section(col().apply {
            addView(label("Distribution", null))
            addView(distroBox, lp(-1, -2).apply { topMargin = k.dp(12) })
        })

        desktopBox = col()
        section(col().apply {
            addView(label("Desktop", if (w) "You can switch later in Settings" else null, if (w) null else "Desktop · can switch later"))
            addView(desktopBox, lp(-1, -2).apply { topMargin = k.dp(12) })
        })

        appsBox = col()
        section(col().apply {
            addView(label("Apps", if (w) "Add the rest later in Settings" else null, if (w) null else "Apps · add more later"))
            addView(appsBox, lp(-1, -2).apply { topMargin = k.dp(12) })
        })

        userField = k.field("User name", null).also { f ->
            val i = k.fieldInput(f)
            i.setText(user)
            i.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            i.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            i.addTextChangedListener(refreshOnChange { k.setError(userField, null) })
            restyleLabel(f, false)
        }
        passField = k.field("Password", null).also { f ->
            val i = k.fieldInput(f)
            i.setText(pass, 0, pass.size); i.hint = "Optional"
            i.isSaveEnabled = false
            i.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            i.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            i.addTextChangedListener(refreshOnChange { k.setError(pass2Field, null) })
            restyleLabel(f, false)
        }
        pass2Field = k.field("Repeat password", null).also { f ->
            val i = k.fieldInput(f)
            i.setText(pass2, 0, pass2.size)
            i.isSaveEnabled = false
            i.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            i.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
            i.addTextChangedListener(refreshOnChange { k.setError(pass2Field, null) })
            restyleLabel(f, false)
        }
        section(col().apply {
            addView(label("Your Linux account", null))
            if (w) addView(LinearLayout(this@WizardActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                weightSum = 3f
                addView(userField, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = k.dp(6) })
                addView(passField, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = k.dp(6); rightMargin = k.dp(6) })
                addView(pass2Field, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = k.dp(6) })
            }, lp(-1, -2).apply { topMargin = k.dp(12) })
            else for (f in listOf(userField, passField, pass2Field)) addView(f, lp(-1, -2).apply { topMargin = k.dp(10) })
            addView(text(
                if (w) "Without a password, sudo asks for none (Android's lock screen guards the device)." else "Without a password, sudo asks for none.",
                13f, t.muted,
            ).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(if (w) 12 else 10) })
        })

        displayBox = col()
        section(col().apply {
            addView(label("Display", if (w) "Adjustable later" else null, if (w) null else "Display · adjustable later"))
            addView(displayBox, lp(-1, -2).apply { topMargin = k.dp(if (w) 12 else 10) })
        })

        val gfx = col().apply {
            addView(label("Graphics", null))
            addView(k.radioCard("GPU", app.kestrel.linux.ui.settings.GpuWording.wizardCard(gpuDetection, w), null, gpu) { gpu = true; refreshOptions() }, lp(-1, -2).apply { topMargin = k.dp(12) })
            addView(k.radioCard("Software", if (w) "Slower; for troubleshooting a driver problem" else "Slower; for troubleshooting", null, !gpu) { gpu = false; refreshOptions() }, lp(-1, -2).apply { topMargin = k.dp(12) })
        }
        gfxBox = gfx
        rootBox = col()
        // the Google Play variant has no Root mode: Graphics alone
        if (w && !BuildConfig.PLAY) section(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            addView(gfx, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = k.dp(8) })
            addView(rootBox, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = k.dp(8) })
        }) else { section(gfx); if (!BuildConfig.PLAY) section(rootBox) }
        refreshOptions()

        scroll = ScrollView(this).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setVerticalScrollBarEnabled(false)
            addView(form, ViewGroup.LayoutParams(-1, -2))
        }

        // the summary and Create system: beside the form (tablet), or in a bar under it (phone)
        summaryBox = col()
        phoneSummary = text("", 12f, t.muted).apply { gravity = Gravity.CENTER }
        val root = col()
        root.addView(header(w))
        if (w) {
            scroll.setPadding(k.dp(40), k.dp(32), k.dp(32), k.dp(32)); scroll.clipToPadding = false
            root.addView(LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(scroll, LinearLayout.LayoutParams(0, -1, 1f))
                addView(aside(), LinearLayout.LayoutParams(k.dp(340), -2).apply { topMargin = k.dp(32); rightMargin = k.dp(40) })
            }, lp(-1, 0).apply { weight = 1f })
        } else {
            scroll.setPadding(k.dp(px), k.dp(20), k.dp(px), k.dp(24)); scroll.clipToPadding = false
            root.addView(scroll, lp(-1, 0).apply { weight = 1f })
            root.addView(phoneBar(), lp(-1, -2))
        }
        val frame = FrameLayout(this)
        frame.addView(root, FrameLayout.LayoutParams(-1, -1))
        frame.setOnApplyWindowInsetsListener { v, ins ->
            val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = ins.getInsets(WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, maxOf(b.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
        setContentView(frame)
        window.insetsController?.setSystemBarsAppearance(
            if (t.dark) 0 else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
            WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
        )
        refreshAll()
    }

    private lateinit var gfxBox: LinearLayout
    private lateinit var rootBox: LinearLayout

    /** Re-draws the summary when a field changes (the text itself is read at Create). */
    private fun refreshOnChange(extra: () -> Unit) = object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) { extra() }
        override fun afterTextChanged(s: android.text.Editable?) {}
    }

    private fun restyleLabel(field: View, section: Boolean) {
        val l = (field as ViewGroup).getChildAt(0) as TextView
        if (section) {
            l.isAllCaps = true; l.letterSpacing = 0.046f
            l.textSize = if (wide) 13f else 12f
            l.setTextColor(t.label)
            (l.layoutParams as LinearLayout.LayoutParams).bottomMargin = k.dp(2)
        } else {
            l.typeface = Typeface.create("sans-serif", Typeface.NORMAL); l.setTextColor(t.text2)
        }
    }

    /** A section heading: capitals in the label colour, with an optional quiet remark beside it (tablet). */
    private fun label(title: String, remark: String?, single: String? = null): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.BOTTOM
        addView(text((single ?: title).uppercase(), if (wide) 13f else 12f, t.label, true).apply {
            letterSpacing = 0.046f
            isAccessibilityHeading = true
            contentDescription = single ?: title
        })
        if (remark != null) addView(text(remark, 13f, t.muted), lp(-2, -2).apply { leftMargin = k.dp(10) })
    }

    private fun header(w: Boolean): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (w) { setPadding(k.dp(40), k.dp(20), k.dp(40), k.dp(20)) } else setPadding(k.dp(8), k.dp(12), k.dp(8), k.dp(12))
        background = object : Drawable() {
            val p = Paint().apply { color = t.divider }
            override fun draw(c: Canvas) { c.drawRect(bounds.left.toFloat(), (bounds.bottom - k.dp(1)).toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), p) }
            override fun setAlpha(a: Int) {}
            override fun setColorFilter(cf: ColorFilter?) {}
            @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        addView(Ui.iconButton(k, Ui.Icon.Kind.BACK, "Back to Linux systems", 48, 22, if (w) t.chip else 0, t.text2) { finish() }, lp(k.dp(48), k.dp(48)).apply { rightMargin = k.dp(if (w) 12 else 8) })
        addView(text("New system", if (w) 26f else 22f, t.text, true).apply { isAccessibilityHeading = true })
    }

    private fun aside(): View = col().apply {
        setPadding(k.dp(24), k.dp(24), k.dp(24), k.dp(24))
        background = k.shape(t.surface, 20, t.line3)
        addView(text("Summary", 20f, t.text, true).apply { isAccessibilityHeading = true })
        addView(summaryBox, lp(-1, -2).apply { topMargin = k.dp(18) })
        addView(text("The image is checked against Kestrel's signature before anything is installed. Your other systems are not touched.", 13f, t.muted)
            .apply { setLineSpacing(0f, 1.2f) }, lp(-1, -2).apply { topMargin = k.dp(18) })
        val b = Ui.pill(k, "Create system", Ui.Kind.Primary, 52, 26, null, 16f) { create() }
        val why = text("", 13f, t.disabled).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        createBtns = listOf(b); createWhy = listOf(why)
        addView(b, lp(-1, -2).apply { topMargin = k.dp(18) })
        addView(why, lp(-1, -2).apply { topMargin = k.dp(8) })
        addView(k.textButton("Cancel") { finish() }.apply { minHeight = k.dp(48) }, lp(-1, -2).apply { topMargin = k.dp(4) })
    }

    private fun phoneBar(): View = col().apply {
        setPadding(k.dp(16), k.dp(12), k.dp(16), k.dp(12))
        setBackgroundColor((t.bg and 0xFFFFFF) or 0xF7000000.toInt())
        addView(View(this@WizardActivity).apply { setBackgroundColor(t.divider) }, lp(-1, k.dp(1)).apply { topMargin = -k.dp(12); bottomMargin = k.dp(11) })
        addView(phoneSummary, lp(-1, -2))
        val b = Ui.pill(k, "Create system", Ui.Kind.Primary, 52, 26, null, 16f) { create() }
        val why = text("", 12f, t.disabled).apply { gravity = Gravity.CENTER; visibility = View.GONE }
        createBtns = listOf(b); createWhy = listOf(why)
        addView(why, lp(-1, -2).apply { topMargin = k.dp(6) })
        addView(b, lp(-1, -2).apply { topMargin = k.dp(8) })
    }

    // ---- the parts that follow the state

    private fun refreshAll() {
        refreshDistro(); refreshDesktop(); refreshApps(); refreshDisplay(); refreshOptions(); refreshSummary()
    }

    private fun refreshOptions() {
        if (!::rootBox.isInitialized) return
        gfxBox.removeAllViews()
        gfxBox.addView(label("Graphics", null))
        gfxBox.addView(k.radioCard("GPU", app.kestrel.linux.ui.settings.GpuWording.wizardCard(gpuDetection, wide), null, gpu) { gpu = true; refreshOptions() }, lp(-1, -2).apply { topMargin = k.dp(12) })
        gfxBox.addView(k.radioCard("Software", if (wide) "Slower; for troubleshooting a driver problem" else "Slower; for troubleshooting", null, !gpu) { gpu = false; refreshOptions() }, lp(-1, -2).apply { topMargin = k.dp(12) })
        rootBox.removeAllViews()
        if (BuildConfig.PLAY) { refreshSummary(); return }
        rootBox.addView(label("Root mode", null))
        val ok = rootAvailable()
        val row = k.switchRow(
            "Run Linux as real root",
            if (wide) RootText.WIZARD_NOTE_WIDE
            else RootText.WIZARD_NOTE,
            root && ok,
        ) { root = it; refreshSummary() }
        if (ok) rootBox.addView(col().apply { background = k.shape(t.surface, 14, t.line); addView(row) }, lp(-1, -2).apply { topMargin = k.dp(12) })
        else rootBox.addView(k.disabled(row, "Not available: this device is not rooted"), lp(-1, -2).apply { topMargin = k.dp(12) })
        refreshSummary()
    }

    private fun refreshDistro() {
        if (!::distroBox.isInitialized) return
        distroBox.removeAllViews()
        distroError = null
        val list = images
        when {
            loading -> distroBox.addView(text("Looking for images…", 15f, t.muted))
            list == null -> {
                val err = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(k.dp(14), k.dp(12), k.dp(14), k.dp(12))
                    background = k.shape(t.surface, 16, t.dangerline, 2)
                    contentDescription = "Could not get the list of systems. Check the connection and try again."
                    isFocusable = true
                    addView(View(this@WizardActivity).apply { background = Ui.Icon(Ui.Icon.Kind.WARN, t.danger, k.dp(18)) }, lp(k.dp(18), k.dp(18)).apply { rightMargin = k.dp(10) })
                    addView(text("Could not get the list of systems. Check the connection and try again.", 14f, t.danger, true).apply { setLineSpacing(0f, 1.15f) }, LinearLayout.LayoutParams(0, -2, 1f))
                }
                distroBox.addView(err)
                distroBox.addView(k.outlineButton("Try again") { loadIndex() }, lp(-2, -2).apply { topMargin = k.dp(10) })
            }
            else -> {
                fun card(i: Int): View {
                    val im = list[i]
                    // the Play variant's Debian is the base image or, with XFCE, the complete image: a range of what Google Play delivers
                    val xfce = packXfce
                    val size = if (BuildConfig.PLAY && xfce != null && im.url == "pack:debian_base") " · ${bytesText(im.size)} to ${bytesText(xfce.size)} depending on the desktop"
                        else if (im.size > 0) " · ${im.size / 1_000_000} MB" else ""
                    return k.radioCard(im.label, (describe(im) + size).trimStart(' ', '·'), im.label.firstOrNull()?.uppercase(), i == distro) {
                        distro = i
                        if (desktop !in offered(list[i])) desktop = offered(list[i]).first()
                        if (shellLock(list[i]) != null) shell = false
                        refreshAll()
                    }.also { card ->
                        // the logo on a white tile in place of the letter tile; no logo keeps the letter
                        val logo = Ui.distroLogo(im.distro)
                        if (logo != 0) {
                            card.removeViewAt(0)
                            card.addView(Ui.logoTile(k, logo, 40, 7, 12).apply { (layoutParams as LinearLayout.LayoutParams).rightMargin = k.dp(12) }, 0)
                        }
                    }
                }
                if (wide) list.indices.chunked(2).forEach { row ->
                    distroBox.addView(LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        weightSum = 2f
                        addView(card(row[0]), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = k.dp(6) })
                        if (row.size > 1) addView(card(row[1]), LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = k.dp(6) })
                        else addView(View(this@WizardActivity), LinearLayout.LayoutParams(0, 0, 1f))
                    }, lp(-1, -2).apply { if (distroBox.childCount > 0) topMargin = k.dp(12) })
                } else list.indices.forEach { i -> distroBox.addView(card(i), lp(-1, -2).apply { if (i > 0) topMargin = k.dp(8) }) }
                // the free-space check shows under the list
                distroError = text("", 13f, t.danger, true).apply { visibility = View.GONE; setLineSpacing(0f, 1.15f) }
                distroBox.addView(distroError, lp(-1, -2).apply { topMargin = k.dp(10) })
            }
        }
        refreshSummary()
    }

    private fun chip(label: String, on: Boolean, off: Boolean, reason: String?, logo: Int, click: () -> Unit): TextView = TextView(this).apply {
        text = label; textSize = 14f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
        gravity = Gravity.CENTER
        minHeight = k.dp(48)
        maxLines = 1
        setPadding(k.dp(18), 0, k.dp(18), 0)
        val face = when {
            off -> k.shape(0, 24, t.line2, 1, dash = true)
            on -> k.shape(t.accent, 24)
            else -> k.shape(t.surface, 24, t.line2)
        }
        setTextColor(when { off -> t.disabled; on -> t.onaccent; else -> t.text })
        background = if (off) face else RippleDrawable(ColorStateList.valueOf((t.text and 0xFFFFFF) or 0x22000000), face, k.shape(-1, 24))
        if (off) {
            setCompoundDrawablesRelativeWithIntrinsicBounds(Ui.Icon(Ui.Icon.Kind.LOCK, t.disabled, k.dp(14)), null, null, null)
            compoundDrawablePadding = k.dp(6)
            isEnabled = false
            contentDescription = "$label. Not available: $reason"
            isFocusable = true
            // taps do nothing, and TalkBack reads the reason with the control
            isClickable = true
        } else {
            // a 26 dp round white tile with the desktop's logo before the label
            if (logo != 0) {
                setCompoundDrawablesRelativeWithIntrinsicBounds(Ui.roundLogo(k, logo, 26, 4), null, null, null)
                compoundDrawablePadding = k.dp(8)
                setPadding(k.dp(10), 0, k.dp(18), 0)
            }
            isClickable = true; isFocusable = true
            setOnClickListener { click() }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = android.widget.RadioButton::class.java.name
                    info.isCheckable = true; info.isChecked = on
                }
            }
        }
    }

    private fun refreshDesktop() {
        if (!::desktopBox.isInitialized) return
        desktopBox.removeAllViews()
        val im = image()
        val shown = im?.let { offered(it) } ?: listOf("xfce", "plasma", "gnome")
        if (desktop !in shown) desktop = shown.first()
        val locks = shown.associateWith { d -> im?.let { lockReason(it, d, apps) } }
        if (locks[desktop] != null) shown.firstOrNull { locks[it] == null }?.let { desktop = it }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; weightSum = 3f }
        val flow = if (wide) FlowRow(this) else null
        for ((i, d) in shown.withIndex()) {
            val reason = locks[d]
            val c = chip(desktopName(d), desktop == d, reason != null, reason, Ui.desktopLogo(d)) { desktop = d; refreshDesktop(); refreshApps(); refreshSummary() }
            if (wide) flow!!.addView(c, ViewGroup.MarginLayoutParams(-2, -2).apply { rightMargin = k.dp(10); bottomMargin = k.dp(10) })
            else row.addView(c, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = k.dp(8) })
        }
        if (wide) desktopBox.addView(flow) else {
            // on a phone: two columns of 48 dp pills
            desktopBox.addView(grid2(row))
        }
        val dn = desktopName(desktop)
        val note = if (shell) {
            "$dn’s apps and look with the Touch shell: big icons, Home, Apps and Close." + (if (wide) " In DeX each app gets its own window." else "")
        } else if (BuildConfig.PLAY && im != null) {
            // the Play variant says where the system comes from: a ready-made image, or the base with the desktop's packages from Debian
            if (readyMade()) "Ready-made: the desktop and its apps come complete, about ${bytesText(pick(im, "xfce").size)} from Google Play and nothing from Debian."
            else "${dn} is installed from Debian's packages (about ${mbText(setSize(im, desktop, apps)?.download ?: 0)} from Debian) on top of the base image (${bytesText(im.size)} from Google Play)."
        } else when (desktop) {
            "plasma" -> (if (wide) "The full KDE desktop in one window." else "The full KDE desktop.")
            "gnome" -> (if (wide) "The full GNOME desktop in one window." else "The full GNOME desktop.")
            else -> if (wide) "Light and quick; each app in its own DeX window." else "Light and quick; each app in its own window on DeX."
        }
        desktopBox.addView(text(note, 13f, t.muted).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(if (wide) 0 else 10) })
        val shellNote = if (shell)
            "On: a home screen of big app icons with Home, Apps and Close, instead of $dn’s panel. $dn’s apps and look stay. Windows follow Settings → Windows."
        else "A home screen of big app icons with Home, Apps and Close instead of $dn’s panel; made for touch and phone screens. You can turn it on or off later."
        val sl = im?.let { shellLock(it) }
        val sw = k.switchRow("Touch shell", shellNote, shell && sl == null) { shell = it; refreshDesktop(); refreshSummary() }
        desktopBox.addView(
            if (sl == null) col().apply { background = k.shape(t.surface, 16, t.line); addView(sw) } else k.disabled(sw, sl),
            lp(-1, -2).apply { topMargin = k.dp(12) },
        )
        // why a desktop is locked, in words
        val notes = locks.values.filterNotNull()
        if (notes.isNotEmpty()) desktopBox.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(k.dp(14), k.dp(12), k.dp(14), k.dp(12))
            background = k.shape(t.surface2, 12, t.line)
            addView(View(this@WizardActivity).apply { background = Ui.Icon(Ui.Icon.Kind.INFO, t.label, k.dp(16)) }, lp(k.dp(16), k.dp(16)).apply { rightMargin = k.dp(10); topMargin = k.dp(1) })
            addView(text(notes.joinToString(" "), 13f, t.label).apply { setLineSpacing(0f, 1.15f) }, LinearLayout.LayoutParams(0, -2, 1f))
        }, lp(-1, -2).apply { topMargin = k.dp(12) })
    }

    private fun appsName(a: String) = if (a == "full") "Full" else "Minimal"

    /** Minimal or Full, each with the download of the chosen desktop and that app set from the index. */
    private fun refreshApps() {
        if (!::appsBox.isInitialized) return
        appsBox.removeAllViews()
        val im = image()
        if (im != null && apps == "full" && lockReason(im, desktop, "full") != null) apps = "minimal"
        if (readyMade()) {
            // the complete image holds one set of apps: nothing to choose
            appsBox.addView(text("The ready-made XFCE system comes with its full set of apps already installed.", 14f, t.muted).apply { setLineSpacing(0f, 1.15f) })
            return
        }
        fun card(a: String): View {
            val what = if (a == "full") (if (wide) "Adds more apps: an image viewer, a media player and the desktop's own apps" else "Adds an image viewer, a media player and the desktop's apps")
            else (if (wide) "The desktop and its basic apps" else "The desktop and its basic apps")
            val dl = im?.let { setSize(it, desktop, a) }?.let { " · about ${mbText(it.download)} download" } ?: ""
            val c = k.radioCard(appsName(a), what + dl, null, apps == a) { apps = a; refreshDesktop(); refreshApps(); refreshSummary() }
            val reason = im?.let { lockReason(it, desktop, a) }
            return if (reason != null && a == "full") k.disabled(c, reason) else c
        }
        val full = card("full")
        val min = card("minimal")
        if (wide) appsBox.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            weightSum = 2f
            addView(min, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = k.dp(6) })
            addView(full, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = k.dp(6) })
        }) else {
            appsBox.addView(min)
            appsBox.addView(full, lp(-1, -2).apply { topMargin = k.dp(8) })
        }
    }

    /** The phone's desktop pills: the row of three becomes two columns (XFCE and KDE, then GNOME). */
    private fun grid2(row: LinearLayout): View {
        val kids = (0 until row.childCount).map { row.getChildAt(it) }
        row.removeAllViews()
        return col().apply {
            kids.chunked(2).forEach { pair ->
                addView(LinearLayout(this@WizardActivity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    weightSum = 2f
                    pair.forEachIndexed { i, v -> addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = k.dp(8) }) }
                    if (pair.size == 1) addView(View(this@WizardActivity), LinearLayout.LayoutParams(0, 0, 1f))
                }, lp(-1, -2).apply { if (childCount > 0) topMargin = k.dp(8) })
            }
        }
    }

    private fun refreshDisplay() {
        if (!::displayBox.isInitialized) return
        displayBox.removeAllViews()
        val own = pct(androidStep)
        val seg = k.segmented(listOf(if (wide) "Follow Android ($own%)" else "Follow Android", "Custom"), if (custom) 1 else 0) { custom = it == 1; refreshDisplay(); refreshSummary() }
        // on the tablet the control is as wide as its labels
        if (wide) for (i in 0 until seg.childCount) (seg.getChildAt(i) as TextView).apply {
            (layoutParams as LinearLayout.LayoutParams).apply { width = -2; weight = 0f }
            maxLines = 1; setPadding(k.dp(18), 0, k.dp(18), 0)
        }
        displayBox.addView(seg, if (wide) lp(-2, -2) else lp(-1, -2))
        if (!custom) return
        val panel = if (wide) LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL } else col()
        panel.setPadding(k.dp(if (wide) 20 else 16), k.dp(if (wide) 20 else 16), k.dp(if (wide) 20 else 16), k.dp(if (wide) 20 else 16))
        panel.background = k.shape(t.surface, if (wide) 18 else 16, t.line)
        val controls = col()
        controls.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            addView(text("Scale", 15f, t.text, true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(text("${pct(step)}%", if (wide) 28f else 26f, t.text, true).apply { contentDescription = "Scale ${pct(step)} percent" })
        })
        val bar = SeekBar(this).apply {
            max = 8; progress = step
            val pad = k.dp(14)
            setPadding(pad, k.dp(8), pad, k.dp(8))
            progressTintList = ColorStateList.valueOf(t.link)
            thumbTintList = ColorStateList.valueOf(t.link)
            progressBackgroundTintList = ColorStateList.valueOf(t.line2)
            contentDescription = "Scale"
            stateDescription = "${pct(step)} percent"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) { if (fromUser && p != step) { step = p; refreshDisplay(); refreshSummary() } }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }
        controls.addView(bar, lp(-1, k.dp(48)).apply { topMargin = k.dp(10) })
        controls.addView(Ticks(this, step, androidStep, t).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, lp(-1, k.dp(18)).apply { topMargin = k.dp(2) })
        val hint = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(View(this@WizardActivity).apply { background = Ui.Icon(Ui.Icon.Kind.INFO, t.muted, k.dp(16)) }, lp(k.dp(16), k.dp(16)).apply { rightMargin = k.dp(10) })
            addView(text("Android's own size here is $own%. Larger fits less on screen.", 13f, t.muted).apply { setLineSpacing(0f, 1.1f) }, LinearLayout.LayoutParams(0, -2, 1f))
            if (wide) addView(Ui.pill(k, "Use $own%", Ui.Kind.Outline, 48, 16, null, 13f) { step = androidStep; refreshDisplay(); refreshSummary() }, lp(-2, -2).apply { leftMargin = k.dp(10) })
        }
        controls.addView(hint, lp(-1, -2).apply { topMargin = k.dp(14) })
        if (wide) panel.addView(controls, LinearLayout.LayoutParams(0, -2, 1f))
        else panel.addView(controls, lp(-1, -2))
        val prev = preview()
        if (wide) panel.addView(prev, LinearLayout.LayoutParams(k.dp(260), -2).apply { leftMargin = k.dp(20) })
        else {
            panel.addView(prev, lp(-1, -2).apply { topMargin = k.dp(12) })
            panel.addView(Ui.pill(k, "Use Android's $own%", Ui.Kind.Outline, 48, 16, null, 14f) { step = androidStep; refreshDisplay(); refreshSummary() }, lp(-1, -2).apply { topMargin = k.dp(12) })
        }
        displayBox.addView(panel, lp(-1, -2).apply { topMargin = k.dp(12) })
    }

    /** A Linux window at the chosen scale: its text grows and shrinks with the step. */
    private fun preview(): View {
        val kk = pct(step) / 100f
        fun tv(s: String, dp: Float, color: Int, bold: Boolean) = TextView(this).apply {
            text = s; setTextSize(TypedValue.COMPLEX_UNIT_DIP, dp); setTextColor(color)
            typeface = Typeface.create(if (bold) "sans-serif-medium" else "sans-serif", Typeface.NORMAL)
            includeFontPadding = false
        }
        return col().apply {
            background = k.shape(0xFFFBFBFA.toInt(), if (wide) 12 else 10)
            clipToOutline = true
            outlineProvider = android.view.ViewOutlineProvider.BACKGROUND
            contentDescription = "Preview at the chosen scale: ${pct(step)} percent"
            isFocusable = true
            addView(tv("Preview", 12f, 0xFFFFFFFF.toInt(), false).apply { gravity = Gravity.CENTER; setBackgroundColor(0xFF2B3038.toInt()) }, lp(-1, k.dp(if (wide) 26 else 22)))
            addView(col().apply {
                setPadding(k.dp(12), k.dp(if (wide) 12 else 10), k.dp(12), k.dp(if (wide) 12 else 10))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(tv("File  Edit  View", Math.round(7 * kk).toFloat(), 0xFF4A525A.toInt(), true))
                addView(tv("The quick brown fox jumps over the lazy dog.", Math.round(8 * kk).toFloat(), 0xFF22272B.toInt(), false).apply { setLineSpacing(0f, 1.4f) }, lp(-1, -2).apply { topMargin = k.dp(8) })
                if (wide) addView(tv("OK", Math.round(7 * kk).toFloat(), 0xFF22272B.toInt(), true).apply {
                    background = k.shape(0xFFE3E6E8.toInt(), 4)
                    setPadding(k.dp(Math.round(9 * kk)), k.dp(Math.round(3 * kk)), k.dp(Math.round(9 * kk)), k.dp(Math.round(3 * kk)))
                }, lp(-2, -2).apply { topMargin = k.dp(8); gravity = Gravity.END })
            })
        }
    }

    private fun summaryRows(): List<Pair<String, String>> {
        val i = image()
        val dl = downloadMb()
        return listOf(
            "System" to (i?.label ?: "—"),
            "Desktop" to desktopName(desktop) + if (shell) " · Touch shell" else "",
            "Apps" to if (readyMade()) "Full (ready-made)" else appsName(apps),
            "Display" to if (custom) "${pct(step)}%" else "Follows Android (${pct(androidStep)}%)",
            "Mode" to if (root && rootAvailable()) "Root" else "Normal (no root)",
            "Download" to (dl?.let { "About ${mbText(it)}" } ?: "—"),
            "Free space" to bytesText(free()),
        ).filterNot { BuildConfig.PLAY && it.first == "Mode" }
    }

    private fun refreshSummary() {
        if (!::summaryBox.isInitialized || !::createBtns.isInitialized) return
        autofillName()
        summaryBox.removeAllViews()
        for ((a, b) in summaryRows()) summaryBox.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(text(a, 14f, t.muted), LinearLayout.LayoutParams(-2, -2))
            addView(text(b, 14f, t.text).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = k.dp(12) })
        }, lp(-1, -2).apply { if (summaryBox.childCount > 0) topMargin = k.dp(12) })
        val i = image()
        val dl = downloadMb()
        phoneSummary.text = (i?.label ?: "No image list") + " · " + desktopName(desktop) + (if (shell) " + shell" else "") + (dl?.let { " · about ${mbText(it)}" } ?: "")
        // with no image list, Create system is off and says why
        val reason = when {
            loading -> "Create system is unavailable while the image list loads."
            images == null -> "Create system is unavailable: the image list could not be loaded."
            creating -> null
            else -> null
        }
        for ((b, w) in createBtns.zip(createWhy)) {
            val off = reason != null || creating
            b.isEnabled = !off; b.isClickable = !off
            b.alpha = if (off) 0.45f else 1f
            b.text = if (creating) "Creating…" else "Create system"
            w.text = reason ?: ""
            w.visibility = if (reason != null) View.VISIBLE else View.GONE
            if (reason != null) w.setCompoundDrawablesRelativeWithIntrinsicBounds(Ui.Icon(Ui.Icon.Kind.LOCK, t.disabled, k.dp(14)), null, null, null).also { w.compoundDrawablePadding = k.dp(6) }
        }
    }

    // ---- Create system

    private fun reservedName(u: String) = reserved(u)

    private fun create() {
        readFields()
        val im = image() ?: return
        var first: View? = null
        fun err(field: View, msg: String) { k.setError(field, msg); if (first == null) first = field }

        val n = name.trim()
        when {
            n.isEmpty() -> err(nameField, "Give the system a name.")
            Systems.of(this).list().any { it.name.trim().equals(n, ignoreCase = true) } -> err(nameField, "A system called “$n” already exists. Pick another name.")
            else -> k.setError(nameField, null)
        }
        when {
            !USER.matches(user) -> err(userField, "Use lowercase letters, digits, - and _, starting with a letter or _ (up to 32 characters).")
            reservedName(user) -> err(userField, "“$user” is a reserved system name. Pick another.")
            else -> k.setError(userField, null)
        }
        when {
            pass.contains('\n') || pass.contains('\r') -> err(passField, "A password cannot contain a line break.")
            !pass.contentEquals(pass2) -> { k.setError(passField, null); err(pass2Field, "The two passwords are different.") }
            else -> { k.setError(passField, null); k.setError(pass2Field, null) }
        }
        val need = need(im, desktop, apps, shell)
        val have = free()
        if (need > have) {
            distroError?.apply {
                text = "Not enough free space: about ${bytesText(need)} are needed for the download and the unpacked system with the desktop and apps, ${bytesText(have)} are free."
                visibility = View.VISIBLE
            }
            if (first == null) first = distroError
        } else distroError?.visibility = View.GONE
        first?.let { f ->
            scroll.post {
                scroll.smoothScrollTo(0, (f.top + ((f.parent as? View)?.top ?: 0) + (((f.parent as? View)?.parent as? View)?.top ?: 0) - k.dp(80)).coerceAtLeast(0))
                val input = if (f === nameField || f === userField || f === passField || f === pass2Field) k.fieldInput(f) else f
                input.requestFocus()
                if (input is EditText) (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(input, 0)
            }
            return
        }
        if (app.kestrel.linux.session.Maintenance.active) {
            notice("Backup or restore running", "A backup or restore is running. Create the system when it has finished.")
            return
        }
        // one creation at a time
        CreateService.runningSystem(this)?.let { running ->
            notice("A system is being created", "“${running.name}” is being created. Start another when it has finished.")
            return
        }
        creating = true
        refreshSummary()
        val wantRoot = root && rootAvailable()
        thread(name = "kestrel-wizard-create") {
            // Android asks for root now; if it is refused the system is made in normal mode
            val granted = wantRoot && RootMode.granted()
            ui.post {
                if (isFinishing || isDestroyed) return@post
                if (wantRoot && !granted) android.widget.Toast.makeText(this, "Root was refused: the system is created in normal mode.", android.widget.Toast.LENGTH_LONG).show()
                val sys = Systems.of(this)
                val id = sys.newId()
                try {
                    sys.save(SystemInfo(
                        id = id, name = n, distro = im.distro, scale = if (custom) pct(step) / 100f else null, gpu = gpu,
                        shell = shell, created = System.currentTimeMillis(), rootRefused = wantRoot && !granted, touchFriendly = true,
                        create = Creating(
                            stage = "manifest", base = base, entry = pick(im, desktop).ref, desktop = desktop, shell = shell, apps = if (readyMade()) "full" else apps,
                            root = granted, user = user, passwordSet = pass.isNotEmpty(),
                        ),
                    ))
                } catch (e: Exception) {
                    creating = false; refreshSummary()
                    notice("Could not create the system", e.message ?: e.toString())
                    return@post
                }
                // the password: in this process only
                PasswordHolder.put(id, pass.copyOf())
                pass.fill('\u0000'); pass2.fill('\u0000'); pass = CharArray(0); pass2 = CharArray(0)
                k.fieldInput(passField).setText(""); k.fieldInput(pass2Field).setText("")
                when (val r = CreateService.start(applicationContext, id)) {
                    CreateService.Companion.Start.Ok -> {}
                    else -> {
                        // nothing started, and this one leaves no trace
                        val other = CreateService.runningSystem(this)
                        PasswordHolder.wipe(id); sys.deleteMeta(id)
                        creating = false; refreshSummary()
                        if (r is CreateService.Companion.Start.Failed) notice("Could not start creating", r.why)
                        else notice("A system is being created", "“${other?.name ?: "Another system"}” is being created. Start another when it has finished.")
                        return@post
                    }
                }
                // (the ready notice's permission is asked on the Creating screen)
                startActivity(Intent(this, CreatingActivity::class.java).putExtra("id", id))
                finish()
            }
        }
    }

    private fun notice(title: String, body: String) {
        lateinit var dlg: Dialog
        val c = col().apply {
            addView(text(title, 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(text(body, 15f, t.text2).apply { setLineSpacing(0f, 1.15f) }, lp(-1, -2).apply { topMargin = k.dp(10) })
            addView(LinearLayout(this@WizardActivity).apply { gravity = Gravity.END; addView(k.textButton("OK") { dlg.dismiss() }) }, lp(-1, -2).apply { topMargin = k.dp(20) })
        }
        dlg = k.sheet(c)
        dialog?.dismiss(); dialog = dlg
        dlg.show()
    }

    // ---- small views

    /** The picker's labels (100 to 300), each under its stop; the chosen one bold, Android's own one marked. */
    private class Ticks(ctx: Context, private val step: Int, private val own: Int, private val t: Theme.Tokens) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; textSize = 12f * d }
        override fun onDraw(c: Canvas) {
            val pad = 14f * d
            for (i in 0..8) {
                p.typeface = Typeface.create(if (i == step) "sans-serif-medium" else "sans-serif", if (i == step) Typeface.BOLD else Typeface.NORMAL)
                p.color = if (i == step) t.text else if (i == own) t.label else t.muted2
                c.drawText((100 + 25 * i).toString(), pad + i * (width - 2 * pad) / 8f, height - 3f * d, p)
            }
        }
    }

    /** Children left to right, wrapping to a new row when one does not fit. */
    private class FlowRow(ctx: Context) : ViewGroup(ctx) {
        override fun onMeasure(wSpec: Int, hSpec: Int) {
            val maxW = MeasureSpec.getSize(wSpec)
            var x = 0; var y = 0; var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i); val lp = c.layoutParams as MarginLayoutParams
                measureChildWithMargins(c, wSpec, 0, hSpec, 0)
                val w = c.measuredWidth + lp.leftMargin + lp.rightMargin; val h = c.measuredHeight + lp.topMargin + lp.bottomMargin
                if (x + w > maxW && x > 0) { x = 0; y += rowH; rowH = 0 }
                x += w; rowH = maxOf(rowH, h)
            }
            setMeasuredDimension(maxW, y + rowH)
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            val maxW = r - l
            var x = 0; var y = 0; var rowH = 0
            for (i in 0 until childCount) {
                val c = getChildAt(i); val lp = c.layoutParams as MarginLayoutParams
                val w = c.measuredWidth + lp.leftMargin + lp.rightMargin; val h = c.measuredHeight + lp.topMargin + lp.bottomMargin
                if (x + w > maxW && x > 0) { x = 0; y += rowH; rowH = 0 }
                c.layout(x + lp.leftMargin, y + lp.topMargin, x + lp.leftMargin + c.measuredWidth, y + lp.topMargin + c.measuredHeight)
                x += w; rowH = maxOf(rowH, h)
            }
        }

        override fun generateLayoutParams(attrs: android.util.AttributeSet?) = MarginLayoutParams(context, attrs)
        override fun generateDefaultLayoutParams() = MarginLayoutParams(-2, -2)
        override fun generateLayoutParams(p: LayoutParams?) = MarginLayoutParams(p)
        override fun checkLayoutParams(p: LayoutParams?) = p is MarginLayoutParams
    }

    companion object {
        /** The desktops an index's [keys] offer, in the display order; XFCE when it lists none that Kestrel knows (so `.first()` never throws). */
        fun offeredDesktops(keys: Set<String>): List<String> =
            listOf("xfce", "plasma", "gnome").filter { it in keys }.ifEmpty { listOf("xfce") }

        /** A Linux user name. */
        val USER = Regex("^[a-z_][a-z0-9_-]{0,31}$")

        /** A name the system's own accounts or groups use (or `systemd-*`). */
        fun reserved(u: String) = u in RESERVED || u.startsWith("systemd-")

        /**
         * The system accounts every image has (uid under 1000): the signed manifest does not list them, so this
         * built-in list stands in for "any existing system account in the image".
         */
        val RESERVED = setOf(
            "root", "daemon", "bin", "sys", "sync", "games", "man", "lp", "mail", "news", "uucp", "proxy", "www-data",
            "backup", "list", "irc", "gnats", "nobody", "messagebus", "sshd", "polkitd", "avahi", "colord", "rtkit",
            "dbus", "adm", "tss", "uuidd", "tcpdump", "usbmux", "_apt", "ftp", "operator", "halt", "shutdown",
            "systemd-network", "systemd-resolve", "systemd-timesync", "systemd-oom", "systemd-coredump",
            // group names too: kestrel-account renames the user's group to the same name
            "users", "audio", "video", "sudo", "wheel", "input", "staff", "plugdev", "render", "netdev", "messagebus",
            "pipewire", "geoclue", "sddm", "gdm", "colord", "lp", "cdrom", "dialout", "kvm", "tty", "disk", "floppy",
            "tape", "shadow", "utmp", "kmem", "ssl-cert", "lpadmin", "scanner", "bluetooth", "systemd", "wireshark",
        )
    }
}
