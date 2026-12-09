package app.kestrel.linux.ui.settings

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.desktop.KeyMap
import app.kestrel.linux.input.KeyCapture
import app.kestrel.linux.input.KeyMappings
import app.kestrel.linux.input.KeyMappings.Mapping
import app.kestrel.linux.input.KeyNames

/**
 * Settings → Touch and keyboard → Key mappings: the list of mappings, suggestions, and the two-step Add or Change dialog (a
 * bottom sheet under 600 dp). Step 1 captures the next hardware key, through the dialog's key
 * events and through [KeyCapture.capture] for keys Android keeps; step 2 picks the Linux key.
 * Every change is saved at once; [KeyMappings] applies it to the next key press.
 */
class KeyMappingsPage(c: SettingsCtx) : Page(c) {
    override val title = "Key mappings"

    private val t = c.t
    private val kit = c.kit
    private val phone = c.host.resources.configuration.screenWidthDp < 600
    private var dialog: Dialog? = null
    private var maps: List<Mapping> = emptyList()

    // ---- drawing helpers

    private fun dp(v: Int) = c.dp(v)

    private fun text(s: CharSequence, size: Float, color: Int, weight: Int = 400) = TextView(c.host).apply {
        text = s; textSize = size; setTextColor(color)
        typeface = Typeface.create("sans-serif", Typeface.NORMAL).let { if (weight >= 500) Typeface.create("sans-serif-medium", Typeface.NORMAL) else it }
        includeFontPadding = false
    }

    private fun lp(w: Int, h: Int, top: Int = 0, start: Int = 0) = LinearLayout.LayoutParams(w, h).apply { topMargin = dp(top); marginStart = dp(start) }

    /** A key drawn as a keycap with a thicker bottom edge; [accent] for the Linux key; dashed for Nothing. */
    private fun keycap(label: String, accent: Boolean = false, nothing: Boolean = false, small: Boolean = phone): TextView {
        val h = if (small) 38 else 40
        val v = text(label, 14f, if (accent) t.bg else if (nothing) t.muted else t.text, 500).apply {
            gravity = Gravity.CENTER
            minWidth = dp(if (small) 48 else 52); setHeight(dp(h)); setMinHeight(dp(h))
        }
        val edge = if (accent) t.text else t.line2
        v.background = if (nothing) kit.shape(0, 9, t.line2, 1, dash = true)
        else LayerDrawable(arrayOf(kit.shape(edge, 9), InsetDrawable(kit.shape(if (accent) t.text else t.surface2, 9), dp(1), dp(1), dp(1), dp(3))))
        v.setPadding(dp(if (small) 12 else 14), 0, dp(if (small) 12 else 14), dp(1))
        return v
    }

    private fun arrow(size: Int) = text("→", size.toFloat(), t.muted).apply { contentDescription = "becomes" }

    private class Trash(private val color: Int, private val px: Int) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; this.color = this@Trash.color; strokeWidth = px / 13f }
        override fun getIntrinsicWidth() = px
        override fun getIntrinsicHeight() = px
        override fun draw(cv: Canvas) {
            val s = bounds.width() / 24f
            cv.save(); cv.translate(bounds.left.toFloat(), bounds.top.toFloat()); cv.scale(s, s)
            paint.strokeWidth = 1.8f
            val p = Path().apply {
                moveTo(4f, 7f); lineTo(20f, 7f); moveTo(10f, 11f); lineTo(10f, 17f); moveTo(14f, 11f); lineTo(14f, 17f)
                moveTo(6f, 7f); lineTo(7f, 20f); lineTo(17f, 20f); lineTo(18f, 7f); moveTo(9f, 7f); lineTo(9f, 4f); lineTo(15f, 4f); lineTo(15f, 7f)
            }
            cv.drawPath(p, paint); cv.restore()
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** Children laid out left to right, wrapping to a new line (suggestions, Linux key groups). */
    private class Flow(ctx: Context, private val gap: Int) : ViewGroup(ctx) {
        override fun onMeasure(wSpec: Int, hSpec: Int) {
            val maxW = MeasureSpec.getSize(wSpec) - paddingLeft - paddingRight
            var x = 0; var y = 0; var rowH = 0
            for (i in 0 until childCount) {
                val ch = getChildAt(i)
                if (ch.visibility == GONE) continue
                ch.measure(MeasureSpec.makeMeasureSpec(maxW, MeasureSpec.AT_MOST), MeasureSpec.UNSPECIFIED)
                if (x > 0 && x + ch.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
                x += ch.measuredWidth + gap; rowH = maxOf(rowH, ch.measuredHeight)
            }
            setMeasuredDimension(MeasureSpec.getSize(wSpec), y + rowH + paddingTop + paddingBottom)
        }
        override fun onLayout(changed: Boolean, l: Int, tp: Int, r: Int, b: Int) {
            val maxW = r - l - paddingLeft - paddingRight
            var x = 0; var y = 0; var rowH = 0
            for (i in 0 until childCount) {
                val ch = getChildAt(i)
                if (ch.visibility == GONE) continue
                if (x > 0 && x + ch.measuredWidth > maxW) { x = 0; y += rowH + gap; rowH = 0 }
                ch.layout(paddingLeft + x, paddingTop + y, paddingLeft + x + ch.measuredWidth, paddingTop + y + ch.measuredHeight)
                x += ch.measuredWidth + gap; rowH = maxOf(rowH, ch.measuredHeight)
            }
        }
    }

    /** A pill or rounded button: [dashed] is the quiet "added" and "Nothing" look; [selected] the accent fill. */
    private fun pick(label: String, radius: Int, selected: Boolean = false, dashed: Boolean = false, enabled: Boolean = true, onClick: () -> Unit): TextView =
        text(label, 14f, if (selected) t.onaccent else if (dashed) t.muted else t.text, 500).apply {
            gravity = Gravity.CENTER
            minHeight = dp(48); minWidth = dp(52)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = when {
                selected -> kit.shape(t.accent, radius, t.accent)
                dashed -> kit.shape(0, radius, t.line2, 1, dash = true)
                else -> kit.shape(t.surface2, radius, t.line2)
            }
            isClickable = enabled; isFocusable = enabled
            if (enabled) setOnClickListener { onClick() }
        }

    // ---- the page

    override fun build() {
        maps = KeyMappings.list(c.host)
        val page = c.ui.page
        page.addView(kit.sectionTitle("Key mappings"))
        val intro = if (phone) "For hardware keyboards: a key you press reaches Linux as another key."
            else "For hardware keyboards: a key you press reaches Linux as another key. Android's own keyboard and the extra keys row are not changed."
        val locked = KeyMappings.locked(c.host)
        val add = kit.primaryButton("+  Add a mapping") { if (!locked) openDialog(-1) }.apply { contentDescription = "Add a mapping" }
        if (phone) {
            page.addView(kit.note(intro).apply { setPadding(dp(4), 0, dp(4), dp(4)); textSize = 14f })
        } else {
            page.addView(LinearLayout(c.host).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(kit.note(intro).apply { textSize = 14f }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(add, lp(-2, dp(48), start = 16))
            })
        }
        if (locked) page.addView(text("⚠  The mappings were saved by a newer version of Kestrel. They are kept as they are, and cannot be changed here.", 13f, t.text2).apply {
            background = kit.shape(t.warnbg, 12, t.warnline)
            setPadding(dp(14), dp(12), dp(14), dp(12)); setLineSpacing(0f, 1.15f)
        }, lp(-1, -2, 12))
        page.addView(if (maps.isEmpty()) empty() else list(), lp(-1, -2, 12))
        if (phone) page.addView(add, lp(-1, dp(52), 16))

        // suggestions
        page.addView(text("Suggestions", 14f, t.text2, 500).apply { isAccessibilityHeading = true }, lp(-2, -2, 24))
        val flow = Flow(c.host, dp(10))
        for (g in KeyNames.suggestions) {
            val added = maps.any { it.from == g.from && it.to == g.to }
            flow.addView(pick((if (added) "✓  " else "+  ") + g.label, 24, dashed = added, enabled = !added && !locked) {
                // a source key already mapped differently shows the replace text first, in step 2
                if (maps.any { it.from == g.from }) openDialog(-1, g.from, g.to)
                else KeyMappings.with(maps, Mapping(g.from, g.to))?.let { if (KeyMappings.save(c.host, it)) c.open("keys") }
            }.apply {
                if (added) { contentDescription = "${g.label}, added"; isEnabled = false }
            })
        }
        page.addView(flow, lp(-1, -2, 10))
        page.addView(kit.note("Right Alt, Language switch and Back as in AVNC. Some Samsung keyboards keep the Language switch and Search keys for Android; mapping them then has no effect.")
            .apply { textSize = 13f }, lp(-1, -2, 10))
    }

    private fun empty() = LinearLayout(c.host).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
        background = kit.shape(0, 16, t.line2, 2, dash = true)
        setPadding(dp(32), dp(32), dp(32), dp(32))
        isFocusable = true
        addView(text("No mappings", 16f, t.text, 500), lp(-2, -2))
        addView(text("Every key reaches Linux as itself. Add one, or start from a suggestion below.", 14f, t.muted).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) }, lp(-2, -2, 8))
    }

    private fun list() = LinearLayout(c.host).apply {
        orientation = LinearLayout.VERTICAL
        background = kit.shape(t.surface, 16, t.line)
        maps.forEachIndexed { i, m ->
            if (i > 0) addView(View(c.host).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(-1, dp(1)))
            addView(row(i, m))
        }
    }

    private fun row(i: Int, m: Mapping): View {
        val from = KeyNames.source(m.from); val to = KeyNames.target(m.to)
        val row = LinearLayout(c.host).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(if (phone) 14 else 18), dp(if (phone) 10 else 12), dp(if (phone) 6 else 12), dp(if (phone) 10 else 12))
        }
        row.addView(keycap(from))
        row.addView(arrow(if (phone) 18 else 22), lp(-2, -2, start = if (phone) 10 else 14))
        row.addView(keycap(to, accent = m.to != KeyNames.NOTHING, nothing = m.to == KeyNames.NOTHING), lp(-2, -2, start = if (phone) 10 else 14))
        val note = if (phone) "" else KeyNames.note(m.from, m.to)
        row.addView(text(note, 13f, t.muted), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
        if (phone) {
            // the phone row has no Change button: the row itself changes the mapping
            row.isClickable = true; row.isFocusable = true
            row.contentDescription = "Change $from to $to"
            row.setOnClickListener { openDialog(i) }
        } else {
            row.addView(kit.outlineButton("Change") { openDialog(i) }.apply {
                contentDescription = "Change $from to $to"; minHeight = dp(44)
                background = kit.shape(0, 22, t.line2)
            })
        }
        row.addView(TextView(c.host).apply {
            gravity = Gravity.CENTER
            setCompoundDrawablesRelativeWithIntrinsicBounds(Trash(t.text2, dp(20)), null, null, null)
            setPadding(dp(12), 0, dp(12), 0)
            isClickable = true; isFocusable = true
            contentDescription = "Remove $from to $to"
            setOnClickListener { KeyMappings.save(c.host, maps.filterIndexed { j, _ -> j != i }); c.open("keys") }
        }, lp(dp(44), dp(44)))
        return row
    }

    // ---- the dialog

    /** [editing] is the row being changed, -1 for a new mapping; [presetFrom] and [presetTo] open step 2 with that pair (a suggestion). */
    private fun openDialog(editing: Int, presetFrom: Int = 0, presetTo: Int? = null) {
        var step = if (editing >= 0 || presetFrom != 0) 2 else 1
        var from = if (editing >= 0) maps[editing].from else presetFrom
        var to: Int? = if (editing >= 0) maps[editing].to else presetTo
        val body = LinearLayout(c.host).apply { orientation = LinearLayout.VERTICAL }
        lateinit var dlg: Dialog

        fun stopCapture() { KeyCapture.capture = null }
        var renderRef: () -> Unit = {}
        /** The dialog's own window has the focus: the hook below must not outlive it (Accessibility settings, a Linux window). */
        fun focused() = dlg.isShowing && dlg.window?.decorView?.hasWindowFocus() == true

        /** A key was captured or picked in step 1. */
        fun chosen(code: Int) {
            if (step != 1) return
            from = code; to = null; step = 2; stopCapture(); renderRef()
        }
        fun startCapture() {
            if (!focused()) { stopCapture(); return }
            // keys Android keeps reach only the accessibility service; the service offers
            // physical keys only (the shared predicate), the press is the answer, its release goes with it
            KeyCapture.capture = { e ->
                if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                    val code = KeyMap.evdev(e)
                    if (code != 0) c.onUi { chosen(code) }
                    code != 0
                } else false
            }
        }

        renderRef = {
            body.removeAllViews()
            body.addView(LinearLayout(c.host).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                addView(text(if (editing >= 0) "Change a mapping" else if (step == 2) "Choose the Linux key" else "Add a mapping", 20f, t.text, 500)
                    .apply { isAccessibilityHeading = true }, LinearLayout.LayoutParams(0, -2, 1f))
                addView(text("Step $step of 2", 13f, t.muted))
            })
            if (step == 1) { step1(body, ::chosen); startCapture() } else { stopCapture(); step2(body, from, to, editing, { to = it; renderRef() }, { step = 1; to = null; renderRef(); }, { dlg.dismiss() }) {
                val m = Mapping(from, to ?: return@step2)
                KeyMappings.with(maps, m, editing)?.let { KeyMappings.save(c.host, it); dlg.dismiss(); c.open("keys") }
            } }
            if (step == 1) body.addView(LinearLayout(c.host).apply {
                gravity = Gravity.END
                addView(kit.outlineButton("Cancel") { dlg.dismiss() })
            }, lp(-1, -2, 16))
        }

        dlg = kit.sheet(body)
        dialog = dlg
        dlg.setOnDismissListener { stopCapture(); if (dialog === dlg) dialog = null }
        // step 1: the next hardware key is the answer and is not sent to Linux
        // Esc is a key here, not Back: it is taken (press and release) before the Dialog's own cancel
        // handling sees it, so the dialog closes by Cancel or the navigation bar's Back only.
        // Hardware Back: only as a KeyEvent from a keyboard with a scan code (codes Search 217 and Back 158
        // are unverified on the user's keyboards: neither has such a key). If a device delivers it
        // only as a back-invoked callback, no source is given to tell it from the navigation bar's Back,
        // so that Back closes the dialog (an OnBackInvokedCallback could not tell them apart either).
        dlg.setOnKeyListener { _, _, e ->
            if (step != 1 || !KeyCapture.capturable(e)) return@setOnKeyListener false
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) {
                val code = KeyMap.evdev(e)
                if (code != 0) chosen(code)
            }
            true
        }
        renderRef()
        dlg.show()
        // arm the service hook only while this window has the focus; on gaining it again (back from
        // Accessibility settings) the service notice is drawn anew, as the setting may have changed
        dlg.window?.decorView?.viewTreeObserver?.addOnWindowFocusChangeListener { has ->
            if (has && step == 1) renderRef() else if (!has) stopCapture()
        }
    }

    private fun step1(body: LinearLayout, chosen: (Int) -> Unit) {
        val box = LinearLayout(c.host).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = kit.shape(t.surface2, 18, t.line2, 2, dash = true)
            setPadding(dp(16), dp(28), dp(16), dp(28))
            isFocusable = true
        }
        box.addView(text("Press the key on your keyboard", 17f, t.text, 500).apply { gravity = Gravity.CENTER; accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE })
        box.addView(text("Any key of a hardware keyboard: Caps Lock, Right Alt, a function key… Kestrel shows its name here.", 14f, t.muted).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) }, lp(-2, -2, 10))
        body.addView(box, lp(-1, -2, 18))
        // Android keeps some keys unless the shortcuts service is on (the Google Play variant has none: no notice, no way to Accessibility)
        if (!app.kestrel.linux.BuildConfig.PLAY && !KeyCapture.enabled(c.host)) {
            body.addView(LinearLayout(c.host).apply {
                orientation = LinearLayout.VERTICAL
                background = kit.shape(t.warnbg, 12, t.warnline)
                setPadding(dp(14), dp(12), dp(14), dp(6))
                addView(text("Android keeps Meta, Search, Language switch and Alt+Tab for itself, so Kestrel cannot see them. To capture them, turn on Kestrel keyboard shortcuts in Accessibility, or pick the key from the list below.", 13f, t.text2).apply { setLineSpacing(0f, 1.15f) })
                addView(kit.textButton("Turn it on in Accessibility") {
                    c.host.startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }, lp(-2, -2, 2))
            }, lp(-1, -2, 12))
        }
        body.addView(text("No keyboard at hand? Pick one:", 13f, t.muted), lp(-2, -2, 18))
        val flow = Flow(c.host, dp(8))
        for (code in KeyNames.samples) flow.addView(pick(KeyNames.source(code), 10) { chosen(code) })
        body.addView(flow, lp(-1, -2, 8))
    }

    private fun step2(body: LinearLayout, from: Int, to: Int?, editing: Int, setTo: (Int) -> Unit, again: () -> Unit, cancel: () -> Unit, save: () -> Unit) {
        val preview = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        preview.addView(keycap(KeyNames.source(from), small = true))
        preview.addView(arrow(22), lp(-2, -2, start = 12))
        preview.addView(if (to == null) keycap("Choose below", nothing = true, small = true) else keycap(KeyNames.target(to), accent = to != 0, nothing = to == 0, small = true), lp(-2, -2, start = 12))
        val another = kit.textButton("Press another key") { again() }
        if (phone) {
            // no room beside the keys at 390 dp: its own line
            body.addView(preview, lp(-1, -2, 14))
            body.addView(another, lp(-2, -2, 4))
        } else {
            preview.addView(View(c.host), LinearLayout.LayoutParams(0, 1, 1f))
            preview.addView(another)
            body.addView(preview, lp(-1, -2, 14))
        }

        // the source key's other mapping is replaced; a key onto itself is refused
        val other = maps.filterIndexed { i, m -> i != editing && m.from == from }.firstOrNull()
        val notice = when {
            to != null && KeyMappings.refusal(from, to) != null -> KeyMappings.refusal(from, to)
            other != null -> "${KeyNames.source(from)} already becomes ${KeyNames.target(other.to)}. Saving replaces that mapping."
            else -> null
        }
        if (notice != null) body.addView(text("⚠  $notice", 13f, t.text2).apply {
            background = kit.shape(t.warnbg, 12, t.warnline)
            setPadding(dp(14), dp(12), dp(14), dp(12)); setLineSpacing(0f, 1.15f)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
        }, lp(-1, -2, 12))

        for (g in KeyNames.groups) {
            body.addView(text(g.name.uppercase(), 12f, t.muted2, 500).apply { letterSpacing = 0.05f; isAccessibilityHeading = true }, lp(-2, -2, 16))
            val flow = Flow(c.host, dp(8))
            for ((code, name) in g.keys) {
                flow.addView(pick(name, 10, selected = to == code, dashed = code == 0 && to != 0) { setTo(code) }.apply {
                    contentDescription = name + if (to == code) ", selected" else ""
                })
            }
            body.addView(flow, lp(-1, -2, 8))
        }

        val ok = to != null && KeyMappings.refusal(from, to) == null
        val buttons = LinearLayout(c.host).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        buttons.addView(kit.outlineButton("Cancel") { cancel() }.apply { background = kit.shape(0, 24, t.line2) })
        buttons.addView(
            if (ok) kit.primaryButton("Save") { save() }.apply { background = kit.shape(t.accent, 24) }
            else pick("Save", 24, dashed = true, enabled = false) {}.apply { setTextColor(t.disabled); contentDescription = "Save, unavailable until a Linux key is chosen" },
            lp(-2, -2, start = 10),
        )
        body.addView(buttons, lp(-1, -2, 18))
    }

    override fun onDestroy() {
        dialog?.dismiss()
        KeyCapture.capture = null
    }
}
