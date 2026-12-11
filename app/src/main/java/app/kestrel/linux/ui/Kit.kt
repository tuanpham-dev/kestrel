package app.kestrel.linux.ui

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.text.InputType
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * Kestrel's small component kit on plain framework views: every screen builds its
 * cards, buttons, chips, switches, fields and dialogs here, so colours (the [Theme.Tokens]), the
 * 48 dp touch targets and the disabled pattern are solved once. A kit holds one token set; a screen
 * that follows a theme change ([Theme.listen]) builds a new kit and its views again.
 *
 * Sizes: 48 dp targets (44 dp for icon buttons), corner radii 12 (buttons,
 * fields), 16 (radio cards, steps), 20 (cards, chips) and 26 (sheets). Fonts are the system's
 * sans-serif and sans-serif-medium, which stand in for Inter and Space Grotesk (no font files).
 */
class Kit(val a: Activity, val t: Theme.Tokens) {
    private val d = a.resources.displayMetrics.density
    fun dp(v: Int) = (v * d).toInt()
    fun dpf(v: Int) = v * d
    fun dpf(v: Float) = v * d

    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    /** Labels on the accent fill: bold, so white on #C65D24 (4.2:1) reads clearly. */
    private val strong = Typeface.create("sans-serif", Typeface.BOLD)

    // ---- drawing helpers

    /** A rounded rectangle with an optional outline (dashed when [dash]). */
    fun shape(fill: Int, radius: Int, stroke: Int = 0, strokeDp: Int = 1, dash: Boolean = false): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dpf(radius)
        if (stroke != 0) {
            if (dash) setStroke(dp(strokeDp), stroke, dpf(6), dpf(4)) else setStroke(dp(strokeDp), stroke)
        }
    }

    /** [content] with a ripple clipped to the same corner radius. */
    fun pressable(content: Drawable, radius: Int): Drawable {
        val mask = GradientDrawable().apply { setColor(-1); cornerRadius = dpf(radius) }
        val ripple = RippleDrawable(ColorStateList.valueOf((t.text and 0x00FFFFFF) or 0x22000000), content, mask)
        // keyboard focus: a 2 dp ring in the text colour (at least 3:1 on the page and the surfaces, both schemes)
        val ring = android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), shape(0, radius, t.text, 2))
            addState(intArrayOf(), shape(0, radius))
        }
        return android.graphics.drawable.LayerDrawable(arrayOf(ripple, ring))
    }

    private fun text(s: CharSequence, size: Float, color: Int, bold: Boolean = false) = TextView(a).apply {
        text = s; textSize = size; setTextColor(color)
        typeface = if (bold) medium else regular
        includeFontPadding = false
    }

    private fun lp(w: Int, h: Int, top: Int = 0) = LinearLayout.LayoutParams(w, h).apply { topMargin = dp(top) }

    // ---- containers and text

    /** A card: the surface token, 20 dp corners and a hairline. Children go in vertically. */
    fun card(): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(t.surface, 20, t.line)
        setPadding(dp(4), dp(6), dp(4), dp(6))
    }

    /** A section title above a card: the normal text colour (the accent is for what can be tapped), 16 sp medium. */
    fun sectionTitle(title: String): TextView = text(title, 16f, t.text, true).apply {
        letterSpacing = 0.02f
        setPadding(dp(20), dp(20), dp(20), dp(8))
        // a heading for TalkBack's heading navigation
        isAccessibilityHeading = true
    }

    /** Secondary text. */
    fun note(s: CharSequence): TextView = text(s, 13f, t.muted).apply {
        setLineSpacing(0f, 1.15f)
    }

    /** A title with an optional summary under it (a row's text block). */
    fun titled(title: CharSequence, summary: CharSequence?): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        addView(text(title, 16f, t.text))
        if (summary != null) addView(text(summary, 13f, t.muted).apply { tag = "kit-summary"; setLineSpacing(0f, 1.1f) }, lp(-2, -2, 3))
    }

    // ---- buttons

    private fun button(label: String, textColor: Int, bg: Drawable, radius: Int = 12): TextView = text(label, 15f, textColor, true).apply {
        gravity = Gravity.CENTER
        if (textColor == t.onaccent) typeface = strong
        minHeight = dp(48)
        setPadding(dp(20), dp(10), dp(20), dp(10))
        background = pressable(bg, radius)
        isClickable = true
        isFocusable = true
        // reads as a button, and dims while disabled
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
            }
        }
    }

    /** The main action: an accent fill with the onaccent label. */
    fun primaryButton(label: String, onClick: () -> Unit): TextView =
        button(label, t.onaccent, shape(t.accent, 12)).apply { setOnClickListener { onClick() } }

    /** A secondary action: an outline in the stronger line colour. */
    fun outlineButton(label: String, onClick: () -> Unit): TextView =
        button(label, t.text, shape(0, 12, t.line2)).apply { setOnClickListener { onClick() } }

    /** A quiet action: accent text, no fill. [danger] uses the danger colour. */
    fun textButton(label: String, danger: Boolean = false, onClick: () -> Unit): TextView =
        button(label, if (danger) t.danger else t.link, shape(0, 12)).apply { setOnClickListener { onClick() } }

    /** An item of a card's menu: the text colour; only a destructive item takes the danger colour. */
    fun menuItem(label: String, danger: Boolean = false, onClick: () -> Unit): TextView =
        button(label, if (danger) t.danger else t.text, shape(0, 12)).apply { setOnClickListener { onClick() } }

    // ---- selection

    /** A filter chip, [selected] shown with an accent fill and the on-accent label (3:1 against the page and the other chips). 48 dp target, 36 dp drawn. */
    fun chip(label: String, selected: Boolean, onClick: () -> Unit): TextView = text(label, 14f, if (selected) t.onaccent else t.text2, selected).apply {
        gravity = Gravity.CENTER
        if (selected) typeface = strong
        minHeight = dp(48)
        val face = if (selected) shape(t.accent, 20, t.link, 2) else shape(t.chip, 20, t.line2)
        background = pressable(InsetDrawable(face, 0, dp(6), 0, dp(6)), 20)
        setPadding(dp(16), 0, dp(16), 0) // after the background, which would replace it
        isClickable = true; isFocusable = true
        this.isSelected = selected
        setOnClickListener { onClick() }
    }

    /**
     * The box of a tick list (Install apps → Select): 24 dp, an accent fill with a 2 dp link-colour outline (as the selected chip) and an
     * on-accent tick when [checked], a 2 dp outline in the text2 colour when not (the boundaries are at least 3:1 against the surface,
     * both schemes: ThemeContrastTest; the light accent alone is 2.5:1, so the outline carries the boundary). Not focusable by itself: the row
     * that holds it is the control and carries the description.
     */
    fun checkbox(checked: Boolean): View = object : View(a) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        init { isFocusable = false; isClickable = false; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        override fun onMeasure(w: Int, h: Int) = setMeasuredDimension(dp(24), dp(24))
        override fun onDraw(c: Canvas) {
            val r = dpf(4)
            val inset = dpf(1)
            if (checked) {
                p.style = Paint.Style.FILL; p.color = t.accent
                c.drawRoundRect(inset, inset, width - inset, height - inset, r, r, p)
                p.style = Paint.Style.STROKE; p.color = t.link; p.strokeWidth = dpf(2)
                c.drawRoundRect(inset + dpf(1), inset + dpf(1), width - inset - dpf(1), height - inset - dpf(1), r, r, p)
                p.style = Paint.Style.STROKE; p.color = t.onaccent; p.strokeWidth = dpf(2.4f); p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
                val path = android.graphics.Path().apply { moveTo(width * 0.27f, height * 0.52f); lineTo(width * 0.44f, height * 0.68f); lineTo(width * 0.74f, height * 0.33f) }
                c.drawPath(path, p)
            } else {
                p.style = Paint.Style.STROKE; p.color = t.text2; p.strokeWidth = dpf(2)
                c.drawRoundRect(inset + dpf(1), inset + dpf(1), width - inset - dpf(1), height - inset - dpf(1), r, r, p)
            }
        }
    }

    /** A segmented control: one of [options], the picked one filled. */
    fun segmented(options: List<String>, selected: Int, onPick: (Int) -> Unit): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        background = shape(t.surface2, 27, t.line) // pill: radius = half the 54 dp height (48 dp segments + padding)
        setPadding(dp(3), dp(3), dp(3), dp(3))
        options.forEachIndexed { i, o ->
            val on = i == selected
            addView(text(o, 14f, if (on) t.onaccent else t.text2, on).apply {
                gravity = Gravity.CENTER
                if (on) typeface = strong
                minHeight = dp(48)
                background = if (on) shape(t.accent, 24) else pressable(shape(0, 24), 24)
                setPadding(dp(12), 0, dp(12), 0)
                isClickable = true; isFocusable = true
                this.isSelected = on
                setOnClickListener { onPick(i) }
            }, LinearLayout.LayoutParams(0, -2, 1f))
        }
    }

    /**
     * A radio card: an optional letter tile (a distribution's initial), a title and a detail, with
     * the selected card outlined in the accent colour and a filled radio dot.
     */
    fun radioCard(title: String, detail: String?, letterTile: String?, selected: Boolean, onClick: () -> Unit): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = pressable(if (selected) shape(t.sel, 16, t.accent, 2) else shape(t.surface, 16, t.line), 16)
        isClickable = true; isFocusable = true
        this.isSelected = selected
        if (letterTile != null) addView(text(letterTile, 16f, t.text, true).apply {
            gravity = Gravity.CENTER
            background = shape(t.surface2, 12)
        }, lp(dp(40), dp(40)).apply { rightMargin = dp(12) })
        addView(titled(title, detail), LinearLayout.LayoutParams(0, -2, 1f))
        addView(View(a).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (selected) { setColor(t.accent); setStroke(dp(5), t.sel) } else { setColor(0); setStroke(dp(2), t.line2) }
            }
        }, lp(dp(22), dp(22)).apply { leftMargin = dp(12) })
        setOnClickListener { onClick() }
        contentDescription = listOfNotNull(title, detail).joinToString(". ")
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.RadioButton::class.java.name
                info.isCheckable = true; info.isChecked = selected
            }
        }
    }

    /** A row with a switch at its end; the whole row toggles it. [switchOf] finds the switch. */
    fun switchRow(title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val sw = Switch(a).apply {
            tag = "kit-switch"
            isChecked = checked
            // drawn, not tinted: a tint gets the framework's translucent track, which sank into the dark card. On: the
            // accent track with a white thumb; off: the grey track with an outline and a lighter thumb (3:1 or more on the card)
            val checkedState = intArrayOf(android.R.attr.state_checked)
            // the thumb is drawn inside the track (one drawable per state): the Switch's own thumb layout cut the track's end
            fun face(fill: Int, ring: Int, dot: Int, atEnd: Boolean) = android.graphics.drawable.LayerDrawable(arrayOf(
                GradientDrawable().apply { setColor(fill); cornerRadius = dpf(13); setStroke(dp(2), ring) },
                GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(dot) },
            )).apply {
                setLayerSize(0, dp(46), dp(26))
                setLayerSize(1, dp(16), dp(16))
                setLayerGravity(1, Gravity.CENTER_VERTICAL or if (atEnd) Gravity.END else Gravity.START)
                if (atEnd) setLayerInsetEnd(1, dp(5)) else setLayerInsetStart(1, dp(5))
            }
            trackDrawable = android.graphics.drawable.StateListDrawable().apply {
                addState(checkedState, face(t.accent, t.accent, t.onaccent, true))
                addState(intArrayOf(), face(t.knoboff, t.muted2, t.muted2, false))
            }
            // the Switch is 2 thumb widths wide: an invisible 23 x 26 dp thumb makes it the track's 46 dp
            thumbDrawable = GradientDrawable().apply { setColor(0); setSize(dp(23), dp(26)) }
            // the row is the target and carries the label
            isClickable = false; isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
        return LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(16), dp(10), dp(12), dp(10))
            addView(titled(title, summary), LinearLayout.LayoutParams(0, -2, 1f))
            // the text wraps before the switch, never under or against it
            addView(sw, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(16) })
            isClickable = true; isFocusable = true
            background = pressable(shape(0, 12), 12)
            contentDescription = listOfNotNull(title, summary).joinToString(". ")
            setOnClickListener { sw.toggle() }
            accessibilityDelegate = object : View.AccessibilityDelegate() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = Switch::class.java.name
                    info.isCheckable = true; info.isChecked = sw.isChecked
                }
            }
        }
    }

    fun switchOf(row: View): Switch = row.findViewWithTag("kit-switch")

    // ---- form field

    /**
     * A labelled text field with a hint and an inline error line. The EditText is [fieldInput]; set
     * the error with [setError], which also marks the field invalid for TalkBack.
     */
    fun field(label: String, hint: String?, error: String? = null): LinearLayout {
        val input = EditText(a).apply {
            tag = "kit-input"
            id = View.generateViewId()
            this.hint = hint
            setHintTextColor(t.muted2)
            setTextColor(t.text)
            textSize = 16f
            typeface = regular
            inputType = InputType.TYPE_CLASS_TEXT
            minHeight = dp(48)
            setSingleLine()
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = shape(t.surface2, 12, t.line2)
            highlightColor = (t.accent and 0x00FFFFFF) or 0x55000000
        }
        val lab = text(label, 13f, t.label, true).apply { labelFor = input.id }
        val err = text("", 13f, t.danger).apply { tag = "kit-error"; visibility = View.GONE }
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(lab, lp(-2, -2))
            addView(input, lp(-1, -2, 6))
            addView(err, lp(-2, -2, 6))
            setError(this, error)
        }
    }

    fun fieldInput(field: View): EditText = field.findViewWithTag("kit-input")

    /** Shows [message] under the field (null clears it) and tells TalkBack the content is invalid. */
    fun setError(field: View, message: String?) {
        val input = fieldInput(field)
        val err = field.findViewWithTag<TextView>("kit-error")
        err.text = message ?: ""
        err.visibility = if (message == null) View.GONE else View.VISIBLE
        input.background = if (message == null) shape(t.surface2, 12, t.line2) else shape(t.surface2, 12, t.danger, 2)
        input.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (message != null) { info.isContentInvalid = true; info.error = message }
            }
        }
        if (message != null) input.announceForAccessibility(message)
    }

    // ---- disabled pattern

    /** A small padlock, drawn so it takes the disabled colour and needs no icon file. */
    private class LockDrawable(color: Int, private val px: Int) : Drawable() {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color; style = Paint.Style.STROKE; strokeWidth = px / 9f }
        private val f = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
        override fun getIntrinsicWidth() = px
        override fun getIntrinsicHeight() = px
        override fun draw(c: Canvas) {
            val s = px.toFloat()
            c.drawRoundRect(s * .16f, s * .46f, s * .84f, s * .92f, s * .12f, s * .12f, f)
            c.drawArc(s * .28f, s * .08f, s * .72f, s * .78f, 180f, 180f, false, p)
        }
        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(cf: ColorFilter?) {}
        @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /**
     * Wraps [view] in the disabled pattern: a dashed `line2` outline, the disabled text colour, a
     * lock glyph and [reason] in words below. The reason is the group's content description and
     * labels the view (`labelFor`), the view and its children are not enabled, and taps do nothing.
     */
    fun disabled(view: View, reason: String): LinearLayout {
        fun dim(v: View) {
            v.isEnabled = false
            v.isClickable = false; v.isFocusable = false
            if (v is TextView) v.setTextColor(t.disabled)
            if (v is ViewGroup) for (i in 0 until v.childCount) dim(v.getChildAt(i))
        }
        dim(view)
        if (view.id == View.NO_ID) view.id = View.generateViewId()
        val why = text(reason, 13f, t.disabled).apply {
            id = View.generateViewId()
            setCompoundDrawablesRelativeWithIntrinsicBounds(LockDrawable(t.disabled, dp(16)), null, null, null)
            compoundDrawablePadding = dp(8)
            labelFor = view.id
        }
        return LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            background = shape(0, 16, t.line2, 1, dash = true)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            addView(view, lp(-1, -2))
            addView(why, lp(-2, -2, 8))
            // TalkBack reads the group as one item: the control's name and why it is off
            isFocusable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = listOfNotNull((view as? TextView)?.text, reason).joinToString(". ")
            view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            isClickable = true // swallows taps
        }
    }

    // ---- small displays

    /** A keyboard key as drawn on the desktop's key row; [accent] fills it with the accent. */
    fun keycap(label: String, accent: Boolean = false): TextView = text(label, 13f, if (accent) t.onaccent else t.kbdtext, true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(32)
        minWidth = dp(32)
        setPadding(dp(10), dp(4), dp(10), dp(4))
        background = if (accent) shape(t.accent, 8) else shape(t.kbdkey, 8, t.line)
        typeface = Typeface.create("monospace", Typeface.BOLD)
    }

    enum class StepState { Pending, Active, Done, Failed }
    data class Step(val title: String, val detail: String?, val state: StepState)

    /** The Creating screen's steps: a marker (number, check or cross), a title and a detail line each. */
    fun steps(list: List<Step>): LinearLayout = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        list.forEachIndexed { i, s ->
            val (fill, ink, glyph) = when (s.state) {
                StepState.Done -> Triple(t.okbg, t.ok, "✓")
                StepState.Active -> Triple(t.text, t.surface, "${i + 1}")
                StepState.Failed -> Triple(t.dangerline, t.danger, "!")
                StepState.Pending -> Triple(t.surface2, t.muted, "${i + 1}")
            }
            addView(LinearLayout(a).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, dp(8), 0, dp(8))
                addView(text(glyph, 13f, ink, true).apply {
                    gravity = Gravity.CENTER
                    background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(fill) }
                }, lp(dp(28), dp(28)).apply { rightMargin = dp(14) })
                addView(titled(s.title, s.detail).also {
                    (it.getChildAt(0) as TextView).setTextColor(if (s.state == StepState.Pending) t.muted else t.text)
                    if (s.state == StepState.Failed && s.detail != null) (it.getChildAt(1) as TextView).setTextColor(t.danger)
                }, LinearLayout.LayoutParams(0, -2, 1f))
                contentDescription = listOfNotNull(s.title, s.detail, when (s.state) {
                    StepState.Done -> "done"; StepState.Active -> "in progress"; StepState.Failed -> "failed"; StepState.Pending -> "waiting"
                }).joinToString(". ")
            })
        }
    }

    // ---- dialogs

    /**
     * A bottom sheet under 600 dp, a centred dialog (at most 480 dp wide) from 600 dp up, on a
     * surface with 26 dp corners. Returns the dialog; the caller shows it.
     */
    fun sheet(content: View, actions: View? = null): Dialog {
        val wide = a.resources.configuration.screenWidthDp >= 600
        val dlg = Dialog(a)
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val r = dpf(26)
        val face = GradientDrawable().apply {
            setColor(t.surface)
            cornerRadii = if (wide) FloatArray(8) { r } else floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
        // the content scrolls (scroll bar on) and [actions] stay pinned under it, so the buttons are never cut off:
        // the scroll area is capped at 90% of the screen less the actions and the sheet's own padding
        val sheetW = (if (wide) dp(480) else a.resources.displayMetrics.widthPixels) - dp(40)
        var actionsH = 0
        if (actions != null) {
            actions.measure(View.MeasureSpec.makeMeasureSpec(sheetW, View.MeasureSpec.AT_MOST), View.MeasureSpec.UNSPECIFIED)
            actionsH = actions.measuredHeight + dp(20)
        }
        val cap = (a.resources.displayMetrics.heightPixels * 0.9f).toInt() - actionsH - dp(20 + 24 + 14)
        val scroller = object : ScrollView(a) {
            override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, View.MeasureSpec.makeMeasureSpec(cap, View.MeasureSpec.AT_MOST))
        }.apply {
            isVerticalScrollBarEnabled = true
            isScrollbarFadingEnabled = false
            addView(content)
        }
        val column = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroller, LinearLayout.LayoutParams(-1, -2).apply { topMargin = if (wide) 0 else dp(14) })
            if (actions != null) addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        }
        lateinit var body: FrameLayout
        body = FrameLayout(a).apply {
            background = face
            // 24 dp below: a two-line button (large font) still clears the navigation bar the device draws over the window's lower edge
            setPadding(dp(20), dp(if (wide) 20 else 12), dp(20), dp(24))
            addView(column, FrameLayout.LayoutParams(-1, -2))
            if (!wide) {
                // the handle drags the sheet down to close it; a short drag springs back
                val grip = FrameLayout(a).apply {
                    addView(View(a).apply { background = shape(t.line2, 3) }, FrameLayout.LayoutParams(dp(36), dp(5), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = dp(2) })
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    var downY = 0f
                    setOnTouchListener { _, e ->
                        when (e.actionMasked) {
                            MotionEvent.ACTION_DOWN -> { downY = e.rawY; true }
                            MotionEvent.ACTION_MOVE -> { body.translationY = (e.rawY - downY).coerceAtLeast(0f); true }
                            MotionEvent.ACTION_UP -> {
                                if (e.rawY - downY > dp(80)) dlg.dismiss() else body.animate().translationY(0f).setDuration(150).start()
                                true
                            }
                            MotionEvent.ACTION_CANCEL -> { body.animate().translationY(0f).setDuration(150).start(); true }
                            else -> false
                        }
                    }
                }
                addView(grip, FrameLayout.LayoutParams(-1, dp(28), Gravity.TOP).apply { topMargin = -dp(12) }) // the 12 dp padding above is part of the grip
            }
        }
        dlg.setContentView(body)
        dlg.window?.apply {
            setBackgroundDrawable(null)
            setLayout(if (wide) dp(480) else ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(if (wide) Gravity.CENTER else Gravity.BOTTOM)
            setDimAmount(0.5f)
        }
        return dlg
    }

    /** A confirmation in a [sheet]: a title, a body, Cancel and the action ([danger]: in the danger colour). */
    fun confirm(title: String, body: String, action: String, danger: Boolean, onConfirm: () -> Unit): Dialog {
        lateinit var dlg: Dialog
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(note(body).apply { setTextColor(t.text2); textSize = 15f }, lp(-1, -2, 10))
        }
        val row = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(textButton("Cancel") { dlg.dismiss() })
            val go = if (danger) button(action, t.danger, shape(0, 12, t.dangerline)) else button(action, t.onaccent, shape(t.accent, 12))
            go.setOnClickListener { dlg.dismiss(); onConfirm() }
            addView(go, lp(-2, -2).apply { leftMargin = dp(8) })
        }
        dlg = sheet(col, row)
        return dlg
    }

    /**
     * A message in a [sheet]: a title, a body and OK. With [commands]: each one a selectable monospace line in a
     * box under the body, then [footer] when given (where to find it again), and Copy (the commands one per line,
     * labelled [clipLabel]) left of OK. The caller owns the words of [footer] and [clipLabel].
     */
    fun notice(title: String, body: String, commands: List<String> = emptyList(), footer: String? = null, clipLabel: String = "Commands", button: String = "OK"): Dialog {
        lateinit var dlg: Dialog
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 20f, t.text, true).apply { isAccessibilityHeading = true })
            addView(note(body).apply { setTextColor(t.text2); textSize = 15f }, lp(-1, -2, 10))
            if (commands.isNotEmpty()) {
                addView(LinearLayout(a).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = shape(0, 8, t.line2)
                    commands.forEachIndexed { i, c ->
                        addView(text(c, 13f, t.text).apply {
                            typeface = Typeface.MONOSPACE
                            setTextIsSelectable(true)
                        }, lp(-1, -2, if (i == 0) 0 else 10))
                    }
                }, lp(-1, -2, 12))
            }
            // under the commands, or under the text when there are none
            if (footer != null) addView(note(footer).apply { setTextColor(t.text2); textSize = 15f }, lp(-1, -2, 10))
        }
        val row = LinearLayout(a).apply {
            gravity = Gravity.END
            if (commands.isNotEmpty()) {
                lateinit var copy: TextView
                copy = outlineButton("Copy") {
                    val cm = a.getSystemService(android.content.ClipboardManager::class.java)
                    cm.setPrimaryClip(android.content.ClipData.newPlainText(clipLabel, commands.joinToString("\n")))
                    // the button says so for 2 s (Android 13+ also shows its own confirmation)
                    copy.text = "Copied"
                    copy.postDelayed({ copy.text = "Copy" }, 2000)
                }
                addView(copy, lp(-2, -2).apply { rightMargin = dp(8) })
            }
            addView(textButton(button) { dlg.dismiss() })
        }
        dlg = sheet(col, row)
        return dlg
    }
}

/**
 * The line icons are SVG paths on a 24 grid. This reads the path data (M L H V C A Z, absolute
 * and relative) into an Android [android.graphics.Path], so the icons take the token colours and need no files.
 */
object SvgPath {
    fun parse(d: String): android.graphics.Path {
        val path = android.graphics.Path()
        val tok = Regex("[MmLlHhVvCcAaZz]|-?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][-+]?\\d+)?").findAll(d).map { it.value }.toList()
        var i = 0
        var cx = 0f; var cy = 0f; var sx = 0f; var sy = 0f
        var cmd = ' '
        fun n() = tok[i++].toFloat()
        fun flag(): Int {
            // arc flags may be written without separators ("0 1" or "01"); the tokenizer keeps digits together only for the common spaced form
            return n().toInt()
        }
        while (i < tok.size) {
            if (tok[i][0].isLetter()) cmd = tok[i++][0]
            val rel = cmd.isLowerCase()
            val ox = if (rel) cx else 0f; val oy = if (rel) cy else 0f
            when (cmd.uppercaseChar()) {
                'M' -> { cx = ox + n(); cy = oy + n(); path.moveTo(cx, cy); sx = cx; sy = cy; cmd = if (rel) 'l' else 'L' }
                'L' -> { cx = ox + n(); cy = oy + n(); path.lineTo(cx, cy) }
                'H' -> { cx = ox + n(); path.lineTo(cx, cy) }
                'V' -> { cy = oy + n(); path.lineTo(cx, cy) }
                'C' -> {
                    val x1 = ox + n(); val y1 = oy + n(); val x2 = ox + n(); val y2 = oy + n(); val x = ox + n(); val y = oy + n()
                    path.cubicTo(x1, y1, x2, y2, x, y); cx = x; cy = y
                }
                'A' -> {
                    val rx = n(); val ry = n(); val rot = n(); val large = flag(); val sweep = flag()
                    val x = ox + n(); val y = oy + n()
                    arc(path, cx, cy, rx, ry, rot, large != 0, sweep != 0, x, y); cx = x; cy = y
                }
                'Z' -> { path.close(); cx = sx; cy = sy }
                else -> return path
            }
        }
        return path
    }

    /** SVG endpoint arc to centre form (SVG 1.1 appendix F.6), then [android.graphics.Path.arcTo]. */
    private fun arc(path: android.graphics.Path, x1: Float, y1: Float, rxIn: Float, ryIn: Float, rotDeg: Float, large: Boolean, sweep: Boolean, x2: Float, y2: Float) {
        if (x1 == x2 && y1 == y2) return
        var rx = Math.abs(rxIn.toDouble()); var ry = Math.abs(ryIn.toDouble())
        if (rx == 0.0 || ry == 0.0) { path.lineTo(x2, y2); return }
        val phi = Math.toRadians(rotDeg.toDouble()); val cp = Math.cos(phi); val sp = Math.sin(phi)
        val dx = (x1 - x2) / 2.0; val dy = (y1 - y2) / 2.0
        val x1p = cp * dx + sp * dy; val y1p = -sp * dx + cp * dy
        val lam = x1p * x1p / (rx * rx) + y1p * y1p / (ry * ry)
        if (lam > 1) { val sq = Math.sqrt(lam); rx *= sq; ry *= sq }
        val num = rx * rx * ry * ry - rx * rx * y1p * y1p - ry * ry * x1p * x1p
        val den = rx * rx * y1p * y1p + ry * ry * x1p * x1p
        var co = Math.sqrt(Math.max(0.0, num / den))
        if (large == sweep) co = -co
        val cxp = co * rx * y1p / ry; val cyp = -co * ry * x1p / rx
        val cx = cp * cxp - sp * cyp + (x1 + x2) / 2.0; val cy = sp * cxp + cp * cyp + (y1 + y2) / 2.0
        fun ang(ux: Double, uy: Double, vx: Double, vy: Double): Double {
            val a = Math.atan2(ux * vy - uy * vx, ux * vx + uy * vy)
            return a
        }
        val th1 = ang(1.0, 0.0, (x1p - cxp) / rx, (y1p - cyp) / ry)
        var dth = ang((x1p - cxp) / rx, (y1p - cyp) / ry, (-x1p - cxp) / rx, (-y1p - cyp) / ry)
        if (!sweep && dth > 0) dth -= 2 * Math.PI
        if (sweep && dth < 0) dth += 2 * Math.PI
        // an ellipse rotated by phi: approximate with cubic segments of at most 90 degrees
        val segs = Math.ceil(Math.abs(dth) / (Math.PI / 2) - 1e-9).toInt().coerceAtLeast(1)
        val step = dth / segs
        val t = 4.0 / 3.0 * Math.tan(step / 4)
        var a = th1
        for (s in 0 until segs) {
            val a2 = a + step
            val c1 = Math.cos(a); val s1 = Math.sin(a); val c2 = Math.cos(a2); val s2 = Math.sin(a2)
            fun px(ex: Double, ey: Double) = (cp * rx * ex - sp * ry * ey + cx).toFloat()
            fun py(ex: Double, ey: Double) = (sp * rx * ex + cp * ry * ey + cy).toFloat()
            path.cubicTo(
                px(c1 - t * s1, s1 + t * c1), py(c1 - t * s1, s1 + t * c1),
                px(c2 + t * s2, s2 - t * c2), py(c2 + t * s2, s2 - t * c2),
                px(c2, s2), py(c2, s2),
            )
            a = a2
        }
    }
}

/** A line icon from SVG path data on a 24 grid, [px] across, in [ink]. */
class PathIcon(d: String, ink: Int, private val px: Int, private val width: Float = 1.8f) : Drawable() {
    private val path = SvgPath.parse(d)
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ink; style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; strokeWidth = width
    }
    override fun getIntrinsicWidth() = px
    override fun getIntrinsicHeight() = px
    override fun draw(c: Canvas) {
        val s = minOf(bounds.width(), bounds.height()).let { if (it > 0) it else px } / 24f
        c.save(); c.translate(bounds.left + (bounds.width() - 24 * s) / 2f, bounds.top + (bounds.height() - 24 * s) / 2f); c.scale(s, s)
        c.drawPath(path, p)
        c.restore()
    }
    override fun setAlpha(alpha: Int) { p.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf }
    @Deprecated("") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
