package app.kestrel.linux.desktop

import android.app.Activity
import android.graphics.Typeface
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import app.kestrel.linux.input.CursorSlide
import app.kestrel.linux.input.KestrelView
import app.kestrel.linux.ui.Kit
import app.kestrel.linux.ui.Theme

/**
 * The quick panel: pages of nine large buttons in three rows of three, drawn by Kestrel
 * over the Linux picture, centred on the three fingers that held still. Its buttons call [actions], the same
 * work as the quick menu's rows and Settings. It never takes focus, so typing still goes to the Linux app.
 *
 * It lives in [container] (the one that holds the picture, so a lifted picture takes it along) with a full-size
 * catcher under it: the first touch outside the card closes the panel and the catcher keeps that whole gesture, so
 * nothing of it reaches Linux, the three-finger recogniser or the trackpad. [onChange] runs whenever it opens or closes
 * (Back's state).
 */
class QuickPanel(
    private val activity: Activity,
    private val container: FrameLayout,
    private val view: KestrelView,
    private val actions: QuickActions,
    private val onChange: () -> Unit,
) {
    private var card: FrameLayout? = null
    private var grid: GridLayout? = null
    private var scroller: ScrollView? = null
    private var footer: LinearLayout? = null
    /** The page shown; the panel opens on page 1 each time. */
    private var page = 0
    private var inner: FrameLayout? = null
    /** Cell height in dp: shrinks in a short window (to 64 dp at least), then the grid scrolls; [availPx] is the card's room. */
    private var cellH = CELL_H
    /** Cell width in dp: [cellWDp], narrower in a window too narrow for three of them. */
    private var cellW = CELL_W
    private var scrolls = false
    private var availPx = 0
    private var catcher: View? = null
    /** The poll that redraws the buttons when something outside the panel changed their state (Q.F2). */
    private var lastState = ""
    private val watch = object : Runnable {
        override fun run() {
            val c = card ?: return
            val now = stateKey()
            if (now != lastState) { render(); c.post { place() } }
            c.postDelayed(this, WATCH_MS)
        }
    }
    /** Text grows with Android's font size: the cells and their width grow with it (Q.F1). */
    private fun fontScale() = activity.resources.configuration.fontScale.coerceIn(1f, MAX_FONT)
    private fun extraDp() = ((fontScale() - 1f) * TEXT_DP).toInt()
    private fun cellWDp() = (CELL_W * fontScale()).toInt()
    private var kit: Kit? = null
    /** The centre asked for, in the container's own coordinates. */
    private var cx = 0f
    private var cy = 0f

    val open: Boolean get() = card != null

    private val relayout = View.OnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
        if (open && (r - l != or - ol || b - t != ob - ot)) place()
    }

    /** Opens the panel centred on ([x], [y]), the fingers' middle in the picture's own pixels; opened already, it moves there. */
    fun show(x: Float, y: Float) {
        cx = view.left + x
        cy = view.top + y
        val k = Kit(activity, Theme.tokens(activity))
        if (open && kit?.t == k.t) { place(); return }
        removeViews()
        kit = k
        // whether the Windows apps button belongs on the panel: looked up once per opening, away from the UI thread
        actions.refreshWindowsApps { container.post { card?.let { c -> if (stateKey() != lastState) { render(); c.post { place() } } } } }
        fit()
        val catch = View(activity)
        catch.setOnTouchListener { _, e -> onOutside(e) }
        container.addView(catch, FrameLayout.LayoutParams(-1, -1))
        catcher = catch
        page = 0
        val slop = android.view.ViewConfiguration.get(activity).scaledTouchSlop
        val c = object : FrameLayout(activity) {
            private var x0 = 0f
            private var y0 = 0f
            private var swiping = false
            // a horizontal drag anywhere on the card turns the page; the buttons keep their taps
            override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y; swiping = false }
                    MotionEvent.ACTION_MOVE -> if (!swiping && Math.abs(e.x - x0) > slop && Math.abs(e.x - x0) > 1.5f * Math.abs(e.y - y0)) {
                        swiping = true; parent?.requestDisallowInterceptTouchEvent(true)
                    }
                }
                return swiping
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> { x0 = e.x; y0 = e.y }
                    MotionEvent.ACTION_UP -> if (swiping) {
                        val dx = e.x - x0
                        if (Math.abs(dx) > 48 * resources.displayMetrics.density) turnPage(if (dx < 0) 1 else -1)
                        swiping = false
                    }
                    MotionEvent.ACTION_CANCEL -> swiping = false
                }
                return true
            }
        }
        c.background = k.shape(k.t.surface, CARD_RADIUS, k.t.line)
        c.elevation = 8 * k.dpf(1)
        c.isFocusable = false
        c.isClickable = true // a touch on the card (between the buttons) stays on it
        c.setPadding(k.dp(PAD), k.dp(PAD), k.dp(PAD), k.dp(PAD))
        val g = GridLayout(activity).apply { columnCount = COLUMNS; rowCount = 3 }
        // the grid and the percentage label share one frame, in a scroller for a window too short for any cell size
        val f = FrameLayout(activity)
        f.addView(g)
        val sv = ScrollView(activity).apply { isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER; addView(f) }
        val ft = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val col = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; addView(sv, LinearLayout.LayoutParams(-2, -2)); addView(ft, LinearLayout.LayoutParams(-1, -2)) }
        c.addView(col, FrameLayout.LayoutParams(-2, -2))
        card = c
        grid = g; inner = f; scroller = sv; footer = ft
        render()
        c.visibility = View.INVISIBLE
        container.addView(c, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START))
        container.addOnLayoutChangeListener(relayout)
        view.addOnLayoutChangeListener(relayout)
        // placed once it has a size
        c.post { if (card === c) { place(); c.visibility = View.VISIBLE } }
        c.postDelayed(watch, WATCH_MS)
        onChange()
    }

    /** Opens the panel centred in the visible part of the Linux picture, above Android's keyboard and the key row. */
    fun showCentred() {
        val loc = IntArray(2)
        container.getLocationOnScreen(loc)
        val (x, y) = CursorSlide.centre(container.width.toFloat(), visibleTop(loc), view.visibleBottomOnScreen() - loc[1])
        show(x - view.left, y - view.top)
    }

    fun hide() {
        val c = card ?: return
        c.removeCallbacks(watch)
        card = null
        grid = null; inner = null; scroller = null; footer = null
        container.removeOnLayoutChangeListener(relayout)
        view.removeOnLayoutChangeListener(relayout)
        container.removeView(c)
        // the catcher stays until the touch that closed the panel has ended (see [onOutside]); with none down it goes now
        if (!swallowing) removeCatcher()
        onChange()
    }

    private fun removeViews() {
        card?.let { it.removeCallbacks(watch); container.removeView(it) }
        card = null; grid = null; inner = null; scroller = null; footer = null
        removeCatcher()
    }

    private fun removeCatcher() { catcher?.let { container.removeView(it) }; catcher = null }

    /** A touch of the catcher is being kept to its end after it closed the panel. */
    private var swallowing = false

    private fun onOutside(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { swallowing = true; if (open) hide() }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                swallowing = false
                // not inside the touch that is being delivered
                if (!open) container.post { if (!open && !swallowing) removeCatcher() }
            }
        }
        return true
    }

    /** Puts the card on its place: centred on the fingers, inside the window, above the keyboard and the key row. */
    fun place() {
        val c = card ?: return
        if (c.width == 0 || c.height == 0) return
        // a short window changed the cell size: draw again, and place once that has laid out
        if (fit()) { render(); c.post { place() }; return }
        val loc = IntArray(2)
        container.getLocationOnScreen(loc) // includes the picture's lift (translationY)
        val d = activity.resources.displayMetrics.density
        val (left, top) = CursorSlide.panel(
            cx, cy, c.width.toFloat(), c.height.toFloat(), container.width.toFloat(),
            visibleTop(loc), view.visibleBottomOnScreen() - loc[1], 8 * d,
        )
        if (c.x != left) c.x = left
        if (c.y != top) c.y = top
    }

    /**
     * Sizes the cells for the room the window leaves (above the keyboard and the key row, below the cutout, inside the
     * margins); true when that changed what is drawn.
     */
    private fun fit(): Boolean {
        val loc = IntArray(2)
        container.getLocationOnScreen(loc)
        val d = activity.resources.displayMetrics.density
        val room = (view.visibleBottomOnScreen() - loc[1]) - visibleTop(loc) - 2 * 8 * d
        if (room <= 0f) return false
        // three columns across the window's width less the margins (a small pop-up window is narrower than the card)
        val w = minOf(cellWDp(), ((container.width / d - 2 * 8 - 2 * PAD) / COLUMNS).toInt() - GAP).coerceAtLeast(CELL_MIN_W)
        val foot = if (pageCount() > 1) NAV_H + GAP else 0
        val (h, scroll) = CursorSlide.panelCell(room / d - 3 * extraDp() - foot, PAD, GAP, CELL_H, CELL_MIN_H)
        val px = (room - 2 * PAD * d - foot * d).toInt()
        val changed = h != cellH || w != cellW || scroll != scrolls || (scroll && px != availPx)
        cellH = h; cellW = w; scrolls = scroll; availPx = px
        return changed
    }

    /**
     * The top of the room for the card, in the container's coordinates: below the camera cutout, and never above the
     * window's own top (a pop-up window lower on the screen: the cutout is above it). [loc] is the
     * container's place on the screen.
     */
    private fun visibleTop(loc: IntArray): Float {
        val cutout = container.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0
        return maxOf(cutout - loc[1], 0).toFloat()
    }

    // --- Buttons -----------------------------------------------------------------------------

    private class Cell(val icon: String, val label: String, val state: String?, val enabled: Boolean, val desc: String, val keepOpen: Boolean = false, val short: String? = null, val go: () -> Unit)

    /** "Keep pointer in" with On / Off; shown disabled in a per-app window. */
    private fun keepCell(): Cell {
        val a = actions
        val on = a.pointerKeepOn()
        return if (a.pointerKeepAvailable())
            Cell(POINTER_ICON, "Keep pointer in", if (on) "On" else "Off", true, "Keep pointer in Linux, ${if (on) "on" else "off"}", short = "Keep in", go = a.shared(QuickActions.POINTER_KEEP))
        else Cell(POINTER_ICON, "Keep pointer in", "Desktop only", false, "Keep pointer in Linux, not available in this window", short = "Keep in", go = {})
    }

    /** "Switch windows": the window switcher, for a tap on the window to go to; shown disabled where it does not work. */
    private fun switchCell(): Cell {
        val why = actions.switchWindowsUnavailable()
        return if (why == null) Cell(SWITCH_ICON, "Switch windows", null, true, "Switch windows, tap a window to go to it", short = "Windows") { actions.switchWindows() }
        else Cell(SWITCH_ICON, "Switch windows", why, false, "Switch windows, not available here", short = "Windows", go = {})
    }

    private fun cells(): List<Cell> {
        val a = actions
        val pops = a.imeAutoOn()
        val shown = a.keyboardShowing()
        val choice = a.touchChoiceLabel()
        val trackpad = a.trackpadOn()
        val sc = a.scale()
        val pct = a.scalePercent(sc)
        val pc = a.pcKeyboardOn()
        return listOf(
            Cell(POPUP_ICON, "Keyboard pops up", if (pops) "On" else "Off", true, "Keyboard pops up, ${if (pops) "on" else "off"}", short = "Pop-up", go = a.shared(QuickActions.KEYBOARD_POPS_UP)),
            Cell(KEYBOARD_ICON, "Keyboard", if (shown) "Hide" else "Show", true, "Keyboard, tap to ${if (shown) "hide" else "show"}", go = a.shared(QuickActions.KEYBOARD)),
            // which keyboard, next to Show / Hide; a tap swaps to the other and opens it
            Cell(KIND_ICON, "Keyboard type", if (pc) "PC" else "Android", true, "Keyboard type, ${if (pc) "PC" else "Android"}. Tap for ${if (pc) "Android's keyboard" else "the PC keyboard"}", short = "Type", go = a.shared(QuickActions.KEYBOARD_KIND)),
            keepCell(),
            Cell("M5 12h14", "Fit more", "$pct% \u203A", a.canStep(-1, sc), "Fit more, one step smaller, now $pct percent", keepOpen = true) { a.scaleStep(-1) },
            Cell("M12 5v14M5 12h14", "Bigger", "\u2039 $pct%", a.canStep(1, sc), "Bigger, one step larger, now $pct percent", keepOpen = true) { a.scaleStep(1) },
            Cell(if (trackpad) TRACKPAD_ICON else TOUCH_ICON, "Touch", if (trackpad) "Trackpad" else "Direct", true, "Touch, ${if (trackpad) "trackpad" else "direct"}", go = a.shared(QuickActions.TOUCH)),
            // how touch works in the front app's windows (the app is named to the screen reader; on screen the label stays one
            // short line, never an app's name that reads like another button)
            if (choice != null) Cell(WINDOW_ICON, "Touch: app windows", a.touchChoiceState(), true, "Touch in ${choice.first}. ${choice.second}", short = "App touch", go = a.shared(QuickActions.TOUCH_IN_APP))
            else Cell(WINDOW_ICON, "Touch: app windows", if (trackpad) "Direct only" else "No app yet", false, "Touch in the app, not available", short = "App touch", go = {}),
            Cell("M6 12h.01M12 12h.01M18 12h.01", "More", "Quick menu", true, "More, the quick menu", go = { actions.openFullMenu() }),
            // page 2: Android's keyboard's row; it has no meaning for the PC keyboard, so it shows disabled then
            if (pc) Cell(KEYS_ICON, "Extra keys", "Android only", false, "Extra keys, only with Android's keyboard", short = "Keys", go = {})
            else Cell(KEYS_ICON, "Extra keys", if (a.keyRowOn()) "On" else "Off", true, "Extra keys, ${if (a.keyRowOn()) "on" else "off"}", short = "Keys", go = a.shared(QuickActions.EXTRA_KEYS)),
            switchCell(),
        ) + listOfNotNull(
            // only on a system with Windows apps installed (the answer kept when the panel opened)
            if (a.windowsAppsInstalled()) Cell(WINDOWS_APPS_ICON, "Windows apps", null, true, "Windows apps, programs and settings", short = "Win apps") { a.windowsApps() } else null,
        )
    }

    private fun pageCount() = (cells().size + PAGE_SIZE - 1) / PAGE_SIZE

    private fun turnPage(dir: Int) {
        val n = (page + dir).coerceIn(0, pageCount() - 1)
        if (n == page) return
        page = n
        render()
        card?.post { place() }
    }

    /** Every label and state the buttons show now: a change means the panel is out of date. */
    private fun stateKey(cs: List<Cell> = cells()) = cs.joinToString("|") { "${it.label}/${it.state}/${it.enabled}" } + "|" + Theme.dark(activity) + "|" + page

    /** Fills the grid from the current state of every action (after any tap that keeps the panel open). */
    private fun render() {
        val g = grid ?: return
        val k = kit ?: return
        val t = k.t
        g.removeAllViews()
        scroller?.layoutParams = (scroller?.layoutParams as? LinearLayout.LayoutParams ?: LinearLayout.LayoutParams(-2, -2)).apply { height = if (scrolls) availPx else -2 }
        // a short or narrow cell: a smaller icon and one-line labels (the state line stays)
        val compact = cellH < CELL_H || cellW < CELL_W
        val iconDp = if (compact) 20 else 24
        val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val regular = Typeface.create("sans-serif", Typeface.NORMAL)
        val all = cells()
        page = page.coerceIn(0, ((all.size + PAGE_SIZE - 1) / PAGE_SIZE - 1).coerceAtLeast(0))
        lastState = stateKey(all)
        val cs = all.drop(page * PAGE_SIZE).take(PAGE_SIZE)
        // every page is as tall as a full one, so the card keeps its size when the page turns
        g.minimumHeight = k.dp(3 * (cellH + extraDp() + GAP))
        g.minimumWidth = k.dp(COLUMNS * (cellW + GAP))
        renderFooter(k, (all.size + PAGE_SIZE - 1) / PAGE_SIZE)
        cs.forEachIndexed { n, cell ->
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                if (compact) setPadding(k.dp(2), k.dp(4), k.dp(2), k.dp(3)) else setPadding(k.dp(2), k.dp(8), k.dp(2), k.dp(6))
                isFocusable = false
                background = k.pressable(k.shape(t.surface2, CELL_RADIUS, if (t.dark) 0 else t.line), CELL_RADIUS)
                addView(ImageView(activity).apply {
                    setImageDrawable(SvgIcon(cell.icon, if (cell.enabled) t.text else t.disabled, k.dp(iconDp)))
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                }, LinearLayout.LayoutParams(k.dp(iconDp), k.dp(iconDp)))
                addView(TextView(activity).apply {
                    text = if (compact) cell.short ?: cell.label else cell.label; textSize = 12f; typeface = medium; includeFontPadding = false
                    setTextColor(if (cell.enabled) t.text else t.disabled)
                    gravity = Gravity.CENTER; maxLines = if (compact) 1 else 2; ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(if (compact) 3 else 4) })
                if (cell.state != null) addView(TextView(activity).apply {
                    text = cell.state; textSize = 11f; typeface = regular; includeFontPadding = false
                    setTextColor(if (cell.enabled) t.muted else t.disabled)
                    gravity = Gravity.CENTER; maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
                }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = k.dp(2) })
                contentDescription = cell.desc
                accessibilityDelegate = object : View.AccessibilityDelegate() {
                    override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                        super.onInitializeAccessibilityNodeInfo(host, info); info.className = android.widget.Button::class.java.name
                    }
                }
                if (cell.enabled) {
                    isClickable = true
                    setOnClickListener { tapped(cell) }
                } else { isEnabled = false; isClickable = false } // takes the touch, does nothing
            }
            val lp = GridLayout.LayoutParams(GridLayout.spec(n / COLUMNS), GridLayout.spec(n % COLUMNS)).apply {
                width = k.dp(cellW); height = k.dp(cellH + extraDp())
                setMargins(k.dp(GAP / 2), k.dp(GAP / 2), k.dp(GAP / 2), k.dp(GAP / 2))
            }
            g.addView(col, lp)
        }
    }

    /** Previous and next buttons (44 dp) with the page dots between; none with a single page. */
    private fun renderFooter(k: Kit, pages: Int) {
        val f = footer ?: return
        val t = k.t
        f.removeAllViews()
        f.visibility = if (pages > 1) View.VISIBLE else View.GONE
        if (pages <= 1) return
        fun nav(next: Boolean): View {
            val show = if (next) page < pages - 1 else page > 0
            return ImageView(activity).apply {
                if (show) {
                    setImageDrawable(SvgIcon(if (next) "M9 6l6 6-6 6" else "M15 6l-6 6 6 6", t.text, k.dp(24)))
                    scaleType = ImageView.ScaleType.CENTER
                    background = k.pressable(k.shape(t.surface2, CELL_RADIUS, if (t.dark) 0 else t.line), CELL_RADIUS)
                    contentDescription = if (next) "Next page" else "Previous page"
                    isClickable = true
                    accessibilityDelegate = object : View.AccessibilityDelegate() {
                        override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                            super.onInitializeAccessibilityNodeInfo(host, info); info.className = android.widget.Button::class.java.name
                        }
                    }
                    setOnClickListener { turnPage(if (next) 1 else -1) }
                } else importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
        }
        f.addView(nav(false), LinearLayout.LayoutParams(k.dp(NAV_H), k.dp(NAV_H)).apply { setMargins(k.dp(GAP / 2), k.dp(GAP), 0, 0) })
        val dots = LinearLayout(activity).apply {
            gravity = Gravity.CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            for (i in 0 until pages) addView(View(activity).apply {
                background = k.shape(if (i == page) t.text else t.disabled, 4)
            }, LinearLayout.LayoutParams(k.dp(8), k.dp(8)).apply { setMargins(k.dp(4), 0, k.dp(4), 0) })
        }
        f.addView(dots, LinearLayout.LayoutParams(0, k.dp(NAV_H), 1f).apply { topMargin = k.dp(GAP) })
        f.addView(nav(true), LinearLayout.LayoutParams(k.dp(NAV_H), k.dp(NAV_H)).apply { setMargins(0, k.dp(GAP), k.dp(GAP / 2), 0) })
    }

    /** The scale steps keep the panel open; any other button closes it first, then acts. */
    private fun tapped(cell: Cell) {
        if (cell.keepOpen) {
            cell.go()
            render()
            card?.post { place() }
        } else {
            hide()
            cell.go()
        }
    }

    companion object {
        const val COLUMNS = 3
        /** The cells of one page, three rows of three. */
        const val PAGE_SIZE = 9
        /** The page buttons' size (44 dp touch target). */
        const val NAV_H = 44
        private const val KEYS_ICON = "M3 9h18v6H3zM7.5 9v6M12 9v6M16.5 9v6"
        const val PAD = 8
        const val GAP = 6
        const val CELL_W = 72
        const val CELL_H = 92
        /** The least cell width, in a narrow window (its short labels still fit). */
        const val CELL_MIN_W = 56
        /** The part of a cell that is text, in dp at font scale 1: what grows with the font size. */
        const val TEXT_DP = 48
        const val MAX_FONT = 1.6f
        const val WATCH_MS = 250L
        /** The least cell height (dp). */
        const val CELL_MIN_H = 64
        const val CARD_RADIUS = 18
        const val CELL_RADIUS = 10
        internal const val KEYBOARD_ICON = "M3 7h18v10H3zM7 11h.01M11 11h.01M15 11h.01M7 14h10"
        /** Two keyboards with arrows between them: "swap the keyboard". */
        internal const val KIND_ICON = "M3 4h11v6H3zM10 14h11v6H10zM18 4v6M18 10l-2-2M18 10l2-2M6 20v-6M6 14l-2 2M6 14l2 2"
        private const val POPUP_ICON = "M3 11h18v9H3zM7 14.5h.01M11 14.5h.01M15 14.5h.01M7 17.5h10M12 8V3M9.5 5.5L12 3l2.5 2.5"
        /** Two windows, one behind the other: "switch windows". */
        private const val SWITCH_ICON = "M7 7V4h14v11h-4M3 8h14v12H3zM3 11.5h14"
        /** A window frame divided into four panes (the Windows apps icon's shape; unlike the grid of the other buttons' icons): "Windows apps". */
        private const val WINDOWS_APPS_ICON = "M4 4h16v16H4zM12 4v16M4 12h16"
        private const val WINDOW_ICON = "M3 5h18v14H3zM3 9h18M6.5 7h.01M9.5 7h.01"
        /** An arrow cursor inside corner brackets: "keep the pointer in here". */
        private const val POINTER_ICON = "M4 9V4h5M15 4h5v5M20 15v5h-5M9 20H4v-5M8.5 8L8.5 16.5L10.8 14.4L12.6 18.2L14.4 17.4L12.6 13.6L15.6 13.6Z"
        // a hand pointing with its index finger, the other three fingers folded (their knuckles show)
        // a touchpad: a rounded pad with its two buttons under a divider
        private const val TRACKPAD_ICON = "M6 3h12a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2zM4 15h16M12 15v6"
        private const val TOUCH_ICON = "M9 16V4.5a1.5 1.5 0 0 1 3 0V11M12 10.5a1.5 1.5 0 0 1 3 0V12M15 11a1.5 1.5 0 0 1 3 0v1.5M18 12a1.5 1.5 0 0 1 3 0v3a6 6 0 0 1-6 6h-2.5a6 6 0 0 1-4.6-2.2L4.5 15.6a1.5 1.5 0 0 1 2.3-1.9L9 16"
    }
}
