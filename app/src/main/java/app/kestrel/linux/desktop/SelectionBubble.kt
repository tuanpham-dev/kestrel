package app.kestrel.linux.desktop

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.Compositor
import app.kestrel.linux.input.CursorSlide
import app.kestrel.linux.input.ImeBridge
import app.kestrel.linux.input.KestrelView
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme

/**
 * The Copy / Paste bubble above a selection. The compositor says
 * when a double tap or a held drag selected text (`Compositor.onSelection`); this draws the pill over the
 * picture, inside [host] (the container that holds it, so a lifted picture takes it along) and never takes focus.
 * It closes on a touch outside it (the activity calls [hide] and the touch goes on to Linux), a key press, the
 * window losing focus, Back and after [TIMEOUT_MS]. [onChange] runs whenever it opens or closes (Back's state).
 */
class SelectionBubble(
    private val activity: Activity,
    private val host: FrameLayout,
    private val view: KestrelView,
    private val root: Int,
    private val onChange: () -> Unit,
) {
    private var bubble: View? = null
    private var text = ""
    private val timeout = Runnable { hide() }

    val showing: Boolean get() = bubble != null

    /** Shows the bubble above the lift position ([x], [y]: pixels of the picture) for the selected [text]. */
    fun show(x: Int, y: Int, text: String) {
        hide()
        if (text.isBlank()) return
        this.text = text
        val kit = Kit(activity, Theme.tokens(activity))
        val t = kit.t
        val d = activity.resources.displayMetrics.density
        val pasteText = clipboardText()
        fun label(s: String, enabled: Boolean, action: () -> Unit) = TextView(activity).apply {
            this.text = s
            textSize = 14f
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
            includeFontPadding = false
            gravity = Gravity.CENTER
            minWidth = kit.dp(48); minHeight = kit.dp(48)
            setPadding(kit.dp(20), kit.dp(12), kit.dp(20), kit.dp(12))
            isFocusable = false; isFocusableInTouchMode = false
            if (enabled) {
                setTextColor(t.text)
                background = kit.pressable(GradientDrawable().apply { setColor(0) }, 24)
                isClickable = true
                setOnClickListener { action() }
            } else {
                // the kit's disabled look: the disabled text colour and no action
                setTextColor(t.disabled)
                isEnabled = false; isClickable = false
            }
        }
        val pill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            background = kit.shape(t.surface2, 24, if (t.dark) t.line2 else t.line)
            clipToOutline = true
            elevation = 6 * d
            isFocusable = false
            // the pill takes every touch on it: a tap on a disabled Paste or the divider ends here,
            // it neither closes the bubble nor reaches Linux
            isClickable = true
            addView(label("Copy", true) { copy() })
            addView(View(activity).apply { setBackgroundColor(t.line) }, LinearLayout.LayoutParams(kit.dp(1), -1))
            addView(label("Paste", pasteText != null) { paste() })
            // read as two buttons; the pill is not a focus target
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        pill.visibility = View.INVISIBLE
        host.addView(pill, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        bubble = pill
        // placed once it has a size, and the picture's lift is taken at that moment
        pill.post {
            if (bubble !== pill) return@post
            place(pill, x, y)
            pill.visibility = View.VISIBLE
        }
        host.postDelayed(timeout, TIMEOUT_MS)
        onChange()
    }

    private fun place(pill: View, x: Int, y: Int) {
        val loc = IntArray(2)
        host.getLocationOnScreen(loc) // includes the picture's lift (translationY)
        val cutout = host.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0
        val d = activity.resources.displayMetrics.density
        val (left, top) = CursorSlide.bubble(
            view.left + x.toFloat(), view.top + y.toFloat(), pill.width.toFloat(), pill.height.toFloat(), host.width.toFloat(),
            cutout - loc[1].toFloat(), view.visibleBottomOnScreen() - loc[1], 8 * d,
        )
        pill.x = left
        pill.y = top
    }

    fun hide() {
        host.removeCallbacks(timeout)
        val b = bubble ?: return
        bubble = null
        host.removeView(b)
        onChange()
    }

    private fun clipboard() = activity.getSystemService(ClipboardManager::class.java)

    /** Android's clipboard text, null when it holds none. */
    private fun clipboardText(): String? {
        val clip = try { clipboard().primaryClip } catch (e: SecurityException) { null }
        return clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()?.takeIf { it.isNotEmpty() }
    }

    /** The selected text goes to Android's clipboard and Linux's; the app's selection is not touched. */
    private fun copy() {
        val t = text
        hide()
        clipboard().setPrimaryClip(ClipData.newPlainText("Linux", t))
        Compositor.setClipboard(t)
    }

    /** Android's text goes in as typed text where a field is open to the keyboard, else as selections plus Shift+Insert. */
    private fun paste() {
        val t = clipboardText()
        hide()
        if (t == null) return
        if (!ImeBridge.pasteInto(root, t)) Compositor.paste(t)
    }

    companion object {
        const val TIMEOUT_MS = 5000L

        /** What can happen to an open bubble. */
        enum class Event { TOUCH_OUTSIDE, TOUCH_ON_COPY, TOUCH_ON_PASTE, TOUCH_ON_DIVIDER, KEY, FOCUS_LOST, BACK, TIMEOUT }

        /**
         * Whether [e] closes the bubble. A tap on a disabled Paste ([pasteEnabled] false) or the divider is taken by
         * the pill and changes nothing: the selection stays and nothing is sent to Linux.
         */
        fun closesOn(e: Event, pasteEnabled: Boolean): Boolean = when (e) {
            Event.TOUCH_ON_PASTE -> pasteEnabled
            Event.TOUCH_ON_DIVIDER -> false
            else -> true
        }

        /** Whether a touch event of this kind reaches Linux: only one outside the pill does. */
        fun touchGoesToLinux(e: Event): Boolean = e == Event.TOUCH_OUTSIDE
    }
}
