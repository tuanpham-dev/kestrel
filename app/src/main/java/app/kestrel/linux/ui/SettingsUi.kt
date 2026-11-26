package app.kestrel.linux.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Button

/**
 * The settings page's building blocks (plain framework views, no support library): sections as
 * rounded cards on a page at most 720 dp wide, rows with a title and a one-line summary. Colours
 * come from [Theme] (the Kestrel tokens, dark or light by the person's theme choice) and the
 * components from [Kit]; this class keeps the functions the Settings page already calls.
 *
 * The page is built once with one token set, so when the effective theme changes the activity is
 * recreated (it declares `uiMode` in `configChanges`, which stops Android doing that itself).
 */
class SettingsUi(private val a: Activity) {
    private val t = Theme.tokens(a)
    private val kit = Kit(a, t)
    private fun dp(v: Int) = kit.dp(v)

    val primary = t.text
    val secondary = t.muted
    val accent = t.accent

    init {
        a.window.setBackgroundDrawable(ColorDrawable(t.bg))
        Theme.listen(a) { a.recreate() }
    }

    /** The column of sections. */
    val page = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(8), dp(16), dp(32))
    }

    /** The scrolling page. */
    val scroll = ScrollView(a).apply {
        isFillViewport = true
        setBackgroundColor(t.bg)
        addView(FrameLayout(a).apply {
            addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL))
            // at most 720 dp wide, centered: tablets and DeX windows
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                val w = minOf(v.width, dp(720))
                if (page.layoutParams.width != w && w > 0) page.post { page.layoutParams = page.layoutParams.apply { width = w } }
            }
        })
    }

    /**
     * A bar under the scrolling page (Install apps: the install bar): empty and zero high until a page puts a view in it, then on the
     * page background with a 1 dp line on its top edge. A page that uses it empties it when it goes ([SettingsActivity.show] empties it
     * before it builds any page).
     */
    val dock: LinearLayout = object : LinearLayout(a) {
        private val line = Paint().apply { color = t.divider }
        init { orientation = VERTICAL; setBackgroundColor(t.bg); setWillNotDraw(false) }
        override fun dispatchDraw(c: Canvas) {
            super.dispatchDraw(c)
            if (childCount > 0) c.drawRect(0f, 0f, width.toFloat(), dp(1).toFloat(), line)
        }
    }

    val root: View = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(t.bg)
        addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        addView(dock, LinearLayout.LayoutParams(-1, -2))
    }

    /** A titled card; rows go into the returned layout. */
    fun section(title: String): LinearLayout {
        page.addView(kit.sectionTitle(title))
        val card = kit.card()
        page.addView(card, LinearLayout.LayoutParams(-1, -2))
        return card
    }

    /** Secondary text, not attached. */
    fun note(text: String) = kit.note(text).apply { setPadding(dp(16), dp(8), dp(16), dp(10)) }

    fun note(parent: ViewGroup, text: String) = note(text).also { parent.addView(it) }

    /** A row with a switch at its end; the whole row toggles it. */
    fun switch(parent: ViewGroup, title: String, summary: String?, checked: Boolean, onChange: (Boolean) -> Unit): Switch {
        val row = kit.switchRow(title, summary, checked, onChange)
        parent.addView(row)
        return kit.switchOf(row)
    }

    /**
     * A titled slider with its value at the end, not attached. The row's tag holds the current
     * position.
     */
    fun slider(title: String, min: Int, max: Int, progress: Int, label: (Int) -> String, onChange: (Int) -> Unit): LinearLayout {
        val value = TextView(a).apply { textSize = 14f; setTextColor(t.muted); text = label(progress) }
        val row = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(10), dp(12), dp(6)); tag = progress }
        row.addView(LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(TextView(a).apply { text = title; textSize = 16f; setTextColor(t.text) }, LinearLayout.LayoutParams(0, -2, 1f))
            addView(value)
        })
        row.addView(SeekBar(a).apply {
            this.min = min; this.max = max; this.progress = progress
            progressTintList = ColorStateList.valueOf(t.link)
            progressBackgroundTintList = ColorStateList.valueOf(t.knoboff)
            thumbTintList = ColorStateList.valueOf(t.link)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, p: Int, fromUser: Boolean) {
                    value.text = label(p); row.tag = p
                    if (fromUser) onChange(p)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        return row
    }

    /** An action row: one borderless button; with a [summary] it is the button's second, smaller line, so title and summary are one item with one label. */
    fun button(parent: ViewGroup, title: String, summary: String?, onClick: (Button) -> Unit): Button {
        val b = Button(a, null, android.R.attr.borderlessButtonStyle).apply {
            isAllCaps = false; textSize = 15f
            text = if (summary == null) title else SpannableStringBuilder(title).apply {
                val at = length
                append("\n").append(summary)
                setSpan(RelativeSizeSpan(13f / 15f), at, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(ForegroundColorSpan(t.muted), at, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.TypefaceSpan(Typeface.create("sans-serif", Typeface.NORMAL)), at, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            // dimmed while disabled (a backup running, an export in progress)
            setTextColor(ColorStateList(
                arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                intArrayOf(t.disabled, t.link)))
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            setPadding(dp(16), if (summary == null) 0 else dp(6), dp(16), if (summary == null) 0 else dp(10))
            setOnClickListener { onClick(this) }
        }
        parent.addView(b, LinearLayout.LayoutParams(-1, -2))
        return b
    }
}
