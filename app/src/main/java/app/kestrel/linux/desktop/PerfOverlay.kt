package app.kestrel.linux.desktop

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.kestrel.linux.Compositor
import app.kestrel.linux.session.Paths
import app.kestrel.linux.ui.Theme
import java.io.File
import java.util.concurrent.Executors

/**
 * The performance overlay: a 40 dp pill with frames per second, a sparkline of the last
 * 60 s, milliseconds per frame and a thermal dot; a tap opens a card with the frame rate, a 60 s graph, thermal
 * status, battery, memory and graphics. Dragging the pill or the card's header moves it; on release it snaps to the
 * nearest corner of the Linux area (clear of the status bar, the quick-menu handle and the key row). The corner is
 * kept per orientation in the `desktop` prefs. It sits in [parent] with its own bounds only, so touches elsewhere
 * reach Linux, and it samples once a second while [start]ed.
 */
class PerfOverlay(private val host: Activity, private val parent: FrameLayout) : LinearLayout(host) {
    private val d = host.resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private fun dpf(v: Float) = v * d
    private val prefs = host.getSharedPreferences("desktop", Context.MODE_PRIVATE)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "kestrel-perf").apply { isDaemon = true } }
    private var t = Theme.tokens(host)
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)

    // ---- data
    private val fpsRing = FloatArray(SAMPLES)
    private var count = 0
    private var head = 0
    private var fps = 0f
    private var thermal = 0
    private var batteryText = "–"
    private var memoryText = "–"
    private var graphics = Compositor.graphics(host)
    private lateinit var graphicsView: TextView
    private var lastFrames = 0L
    private var lastTick = 0L
    private var running = false
    private var expanded = false
    private var dragging = false

    // ---- views (built again on a theme change)
    private lateinit var content: LinearLayout
    private lateinit var pill: View
    private lateinit var card: View
    private lateinit var hintAbove: TextView
    private lateinit var hintBelow: TextView
    private lateinit var pillFps: TextView
    private lateinit var pillMs: TextView
    private lateinit var pillDot: View
    private lateinit var spark: SeriesView
    private lateinit var cardFps: TextView
    private lateinit var cardMs: TextView
    private lateinit var graph: SeriesView
    private lateinit var thermalChip: TextView
    private lateinit var batteryView: TextView
    private lateinit var memoryView: TextView

    init {
        orientation = VERTICAL
        clipChildren = false
        build()
        isScreenReaderFocusable = false
        parent.addOnLayoutChangeListener { _, l, tp, r, b, ol, ot, orr, ob -> if (r - l != orr - ol || b - tp != ob - ot) place(false) }
        addOnLayoutChangeListener { _, l, tp, r, b, ol, ot, orr, ob -> if (r - l != orr - ol || b - tp != ob - ot) place(false) }
    }

    /** One pass of the theme's tokens: both views and the hint are drawn again. */
    fun retheme(tokens: Theme.Tokens) {
        t = tokens
        build()
        refresh()
        place(false)
    }

    private fun surfaceA() = (t.surface and 0xFFFFFF) or ((if (t.dark) 0xEB else 0xF0) shl 24)
    private fun warn() = if (t.dark) 0xFFE8B04A.toInt() else 0xFF9A6A00.toInt()

    private fun label(s: String, size: Float, color: Int, face: Typeface = regular) = TextView(host).apply {
        text = s; textSize = size; setTextColor(color); typeface = face; includeFontPadding = false
    }

    private fun grip() = android.widget.ImageView(host).apply {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setImageDrawable(object : android.graphics.drawable.Drawable() {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = t.muted }
            override fun draw(c: Canvas) {
                val u = bounds.width() / 10f
                for (y in floatArrayOf(3f, 9f, 15f)) for (x in floatArrayOf(3f, 7f)) c.drawCircle(x * u, y * u, 1.4f * u, p)
            }
            override fun getIntrinsicWidth() = dp(10)
            override fun getIntrinsicHeight() = dp(18)
            override fun setAlpha(a: Int) {}
            override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
            @Deprecated("") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
        })
    }

    private fun chrome(radius: Int) = GradientDrawable().apply {
        setColor(surfaceA()); cornerRadius = dpf(radius.toFloat()); setStroke(dp(1), t.line)
    }

    private fun build() {
        removeAllViews()
        val hintShape = GradientDrawable().apply { setColor(t.surface); cornerRadius = dpf(8f); setStroke(dp(1), t.line) }
        fun hint() = label("Release to place", 12f, t.text, medium).apply {
            background = hintShape.constantState!!.newDrawable().mutate()
            setPadding(dp(10), dp(6), dp(10), dp(6)); visibility = GONE
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        hintAbove = hint(); hintBelow = hint()

        // compact: a pill
        pillFps = label("0", 15f, t.text, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD))
        val fpsUnit = label("fps", 11f, t.muted, medium)
        spark = SeriesView(host, t, 64, 20, strokeDp = 1.6f, axis = false)
        pillMs = label("–", 12f, t.text2, Typeface.MONOSPACE)
        pillDot = View(host)
        val pillRow = LinearLayout(host).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), 0, dp(12), 0)
            background = chrome(20)
            addView(grip(), LayoutParams(dp(10), dp(18)))
            addView(pillFps, LayoutParams(-2, -2).apply { leftMargin = dp(10) })
            addView(fpsUnit, LayoutParams(-2, -2).apply { leftMargin = dp(3) })
            addView(spark, LayoutParams(dp(64), dp(20)).apply { leftMargin = dp(10) })
            addView(pillMs, LayoutParams(-2, -2).apply { leftMargin = dp(10) })
            addView(pillDot, LayoutParams(dp(8), dp(8)).apply { leftMargin = dp(10) })
        }
        pill = pillRow
        pill.minimumHeight = dp(40)
        pill.elevation = dpf(6f)
        attachDrag(pill) { setExpanded(true) }

        // expanded: a card
        cardFps = label("0", 40f, t.text, medium)
        cardMs = label("", 13f, t.muted)
        graph = SeriesView(host, t, 264, 56, strokeDp = 2f, axis = true)
        thermalChip = label("Normal", 12f, t.ok, medium).apply { setPadding(dp(10), dp(2), dp(10), dp(2)) }
        batteryView = label("", 13f, t.text, Typeface.MONOSPACE)
        memoryView = label("", 12f, t.text).apply { setSingleLine(true) }
        val fold = android.widget.FrameLayout(host).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(t.surface2) }
            contentDescription = "Fold to the small view"
            isClickable = true; isFocusable = true
            addView(object : View(host) {
                val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = t.text; style = Paint.Style.STROKE; strokeWidth = dpf(2.4f); strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
                override fun onDraw(c: Canvas) {
                    val u = width / 14f
                    c.drawPath(Path().apply { moveTo(2f * u, 9f * u); lineTo(7f * u, 4.5f * u); lineTo(12f * u, 9f * u) }, p)
                }
            }.apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
            setOnClickListener { setExpanded(false) }
        }
        val header = LinearLayout(host).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(grip(), LayoutParams(dp(10), dp(18)))
            addView(label("Performance", 15f, t.text, medium), LayoutParams(0, -2, 1f).apply { leftMargin = dp(8) })
            addView(fold, LayoutParams(dp(32), dp(32)))
        }
        fun row(name: String, v: View) = LinearLayout(host).apply {
            orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            addView(label(name, 13f, t.muted), LayoutParams(-2, -2))
            addView(v, LayoutParams(0, -2, 1f).apply { leftMargin = dp(12) })
            (v as? TextView)?.gravity = Gravity.END
        }
        val chipHolder = LinearLayout(host).apply { gravity = Gravity.END; addView(thermalChip, LayoutParams(-2, -2)) }
        graphics = Compositor.graphics(host) // the recorded driver, read again at every build
        graphicsView = label(graphics, 13f, t.text)
        val cardCol = LinearLayout(host).apply {
            orientation = VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = chrome(20)
            elevation = dpf(10f)
            addView(header, LayoutParams(-1, -2))
            addView(LinearLayout(host).apply {
                orientation = HORIZONTAL; gravity = Gravity.BOTTOM
                addView(cardFps, LayoutParams(-2, -2))
                addView(cardMs, LayoutParams(-2, -2).apply { leftMargin = dp(10); bottomMargin = dp(4) })
            }, LayoutParams(-1, -2).apply { topMargin = dp(12) })
            addView(graph, LayoutParams(-1, dp(56)).apply { topMargin = dp(12) })
            addView(LinearLayout(host).apply {
                orientation = HORIZONTAL
                addView(label("60 s ago", 11f, t.muted), LayoutParams(0, -2, 1f))
                addView(label("now", 11f, t.muted), LayoutParams(-2, -2))
            }, LayoutParams(-1, -2).apply { topMargin = dp(2) })
            addView(row("Thermal", chipHolder), LayoutParams(-1, -2).apply { topMargin = dp(12) })
            addView(row("Battery", batteryView), LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(row("Memory", memoryView), LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(row("Graphics", graphicsView), LayoutParams(-1, -2).apply { topMargin = dp(8) })
            addView(label("Drag to move; it snaps to the nearest corner and stays there.", 11f, t.muted), LayoutParams(-1, -2).apply { topMargin = dp(12) })
        }
        cardCol.isClickable = true // the card's body takes taps: they do not reach Linux behind it
        card = cardCol
        attachDrag(header, null)

        content = LinearLayout(host).apply { orientation = VERTICAL; addView(pill, LayoutParams(-2, dp(40))); addView(card, LayoutParams(cardWidth(), -2)) }
        addView(hintAbove, LayoutParams(-2, -2).apply { bottomMargin = dp(8) })
        addView(content, LayoutParams(-2, -2))
        addView(hintBelow, LayoutParams(-2, -2).apply { topMargin = dp(8) })
        applyMode()
    }

    /** The card is at most the screen width less 32 dp. */
    private fun cardWidth() = minOf(dp(296), (parent.width.takeIf { it > 0 } ?: host.resources.displayMetrics.widthPixels) - dp(32))

    private fun applyMode() {
        pill.visibility = if (expanded) GONE else VISIBLE
        card.visibility = if (expanded) VISIBLE else GONE
        (card.layoutParams as? LayoutParams)?.let { if (it.width != cardWidth()) { it.width = cardWidth(); card.layoutParams = it } }
    }

    private fun setExpanded(on: Boolean) {
        expanded = on
        applyMode()
        refresh()
        // the card's data (memory) comes at once, not a second later
        if (running) main.post { sample() }
        place(false)
    }

    // ---- placement

    private fun corner(): String = prefs.getString(cornerKey(), "tl") ?: "tl"
    private fun cornerKey() = if (parent.width >= parent.height) "overlay_corner_land" else "overlay_corner_port"

    private class Bounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    /** The Linux area minus the bars, the quick-menu handle's strip and the key row, with the overlay's margins. */
    private fun area(): Bounds {
        val ins = parent.rootWindowInsets?.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val root = parent.rootView
        val loc = IntArray(2); parent.getLocationInWindow(loc)
        // the bars' insets are relative to the window; the parent may start below its top
        val top = maxOf(0, (ins?.top ?: 0) - loc[1])
        val bottomIns = maxOf(0, (ins?.bottom ?: 0) - (root.height - (loc[1] + parent.height)))
        val keyRow = if (app.kestrel.linux.input.KeyRow.shrinks(parent)) 0 else app.kestrel.linux.input.KeyRow.shownHeight(parent)
        // the Touch shell's own bars (status bar with the full-screen button, bottom bar) are part of the picture
        val (shellTop, shellBottom) = shellBars()
        return Bounds(
            maxOf(0, (ins?.left ?: 0) - loc[0]) + dp(24),
            top + shellTop + dp(16),
            // the handle's 24 dp strip, then a margin
            maxOf(0, (ins?.right ?: 0)) + dp(32),
            bottomIns + keyRow + shellBottom + dp(24),
        )
    }

    /** The Touch shell's bars as it last wrote them (logical px, "top bottom" in the run directory's `bars`), in view pixels; 0 without the shell. */
    private var bars = 0 to 0
    private fun shellBars(): Pair<Int, Int> = try {
        val f = java.io.File(app.kestrel.linux.session.Paths(host).run, "bars")
        val v = f.readText().trim().split(' ').map { it.toInt() }
        val k = app.kestrel.linux.Compositor.desktopScale(host).let { Math.round(it * 4) / 4f }
        Math.round(v[0].coerceAtLeast(0) * k) to Math.round(v[1].coerceAtLeast(0) * k)
    } catch (_: Exception) { 0 to 0 }

    private fun target(c: String): Pair<Float, Float> {
        val b = area()
        val w = content.width.takeIf { it > 0 } ?: width
        val h = content.height.takeIf { it > 0 } ?: height
        val x = if (c[1] == 'l') b.left else parent.width - b.right - w
        val y = if (c[0] == 't') b.top else parent.height - b.bottom - h
        return maxOf(0, x).toFloat() to maxOf(0, y).toFloat()
    }

    private fun place(animate: Boolean) {
        if (parent.width == 0 || width == 0 || dragging) return
        // the corner string is "tl", "tr", "bl" or "br"; the stored value is validated here
        val c = corner().let { if (it.length == 2 && it[0] in "tb" && it[1] in "lr") it else "tl" }
        val (x, y) = target(c)
        if (animate) animate().translationX(x).translationY(y).setDuration(160).start()
        else { animate().cancel(); translationX = x; translationY = y }
    }

    // ---- dragging

    /** Touches on [v] drag the whole overlay; a tap (no drag) calls [tap]. */
    private fun attachDrag(v: View, tap: (() -> Unit)?) {
        var downX = 0f; var downY = 0f; var startX = 0f; var startY = 0f; var moved = false
        val slop = dpf(8f)
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY; startX = translationX; startY = translationY; moved = false
                    animate().cancel()
                    parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!moved && Math.hypot((e.rawX - downX).toDouble(), (e.rawY - downY).toDouble()) > slop) {
                        moved = true; setDragging(true)
                    }
                    if (moved) {
                        // the hint above takes room in this column: the overlay moves up by it, so the pill itself does not shift
                        translationX = (startX + e.rawX - downX).coerceIn(0f, (parent.width - width).coerceAtLeast(0).toFloat())
                        val vy = (startY + e.rawY - downY).coerceIn(0f, (parent.height - height).coerceAtLeast(0).toFloat())
                        translationY = vy
                        setHintSide()
                        translationY = vy - hintShift()
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        // where the pill is on screen, not the overlay's own top (the hint above is about to go)
                        translationY += hintShift()
                        setDragging(false)
                        val cx = translationX + content.width / 2f; val cy = translationY + content.height / 2f
                        val b = area()
                        val midX = (b.left + parent.width - b.right) / 2f; val midY = (b.top + parent.height - b.bottom) / 2f
                        val c = (if (cy < midY) "t" else "b") + (if (cx < midX) "l" else "r")
                        prefs.edit().putString(cornerKey(), c).apply()
                        place(true)
                    } else if (e.actionMasked == MotionEvent.ACTION_UP) tap?.invoke()
                }
            }
            true
        }
    }

    private fun setDragging(on: Boolean) {
        dragging = on
        if (!on) { hintAbove.visibility = GONE; hintBelow.visibility = GONE; return }
        setHintSide()
    }

    /** The room the hint above the pill takes (it pushes the pill down by this much); 0 while it is hidden. */
    private fun hintShift(): Int {
        if (hintAbove.visibility != VISIBLE) return 0
        hintAbove.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        return hintAbove.measuredHeight + dp(8)
    }

    /** "Release to place" sits on the side of the overlay that faces the middle of the screen. */
    private fun setHintSide() {
        val low = translationY + height / 2f > parent.height / 2f
        hintAbove.visibility = if (low) VISIBLE else GONE
        hintBelow.visibility = if (low) GONE else VISIBLE
    }

    // ---- sampling

    /** The recorded driver is read again whenever the session's state changes (never captured once). */
    private val stateListener: (app.kestrel.linux.session.Supervisor.State) -> Unit = {
        main.post { graphics = Compositor.graphics(host); graphicsView.text = graphics; if (running) refresh() }
    }

    fun start() {
        if (running) return
        running = true
        graphics = Compositor.graphics(host); graphicsView.text = graphics
        app.kestrel.linux.session.SessionService.observe(stateListener)
        lastFrames = Compositor.frames(); lastTick = SystemClock.uptimeMillis()
        count = 0; head = 0; fps = 0f
        refresh()
        main.postDelayed(tick, 1000)
        main.post { sample() }
    }

    fun stop() {
        running = false
        app.kestrel.linux.session.SessionService.unobserve(stateListener)
        main.removeCallbacks(tick)
    }

    override fun onDetachedFromWindow() { stop(); worker.shutdownNow(); super.onDetachedFromWindow() }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val now = SystemClock.uptimeMillis(); val f = Compositor.frames()
            fps = ((f - lastFrames) * 1000.0 / (now - lastTick).coerceAtLeast(1)).toFloat()
            lastFrames = f; lastTick = now
            fpsRing[head] = fps; head = (head + 1) % SAMPLES; if (count < SAMPLES) count++
            sample()
            // the Touch shell's bars come and go with its apps: the snapped corner follows them
            shellBars().let { if (it != bars) { bars = it; place(true) } }
            main.postDelayed(this, 1000)
        }
    }

    /** Thermal, battery and (for the card) memory; memory reads /proc, so off the main thread. */
    private fun sample() {
        thermal = host.getSystemService(PowerManager::class.java).currentThermalStatus
        val b: Intent? = host.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (b != null) {
            val temp = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
            batteryText = (if (temp != Int.MIN_VALUE) "%.0f °C".format(temp / 10f) else "–") +
                (if (level >= 0 && scale > 0) " · ${level * 100 / scale}%" else "")
        }
        refresh()
        if (expanded) {
            val pool = worker
            if (!pool.isShutdown) pool.execute {
                val mem = memory()
                main.post { memoryText = mem; refresh() }
            }
        }
    }

    /** "Kestrel 1.8 GB · 6.1 GB free": the RSS of this app's uid's processes (the app and its Linux processes), and what Android has free. */
    private fun memory(): String {
        val uid = android.os.Process.myUid()
        var kb = 0L
        File("/proc").listFiles()?.forEach { dir ->
            if (dir.name.isEmpty() || !dir.name[0].isDigit()) return@forEach
            try {
                var mine = false; var rss = 0L
                File(dir, "status").bufferedReader().use { r ->
                    for (line in r.lineSequence()) {
                        if (line.startsWith("Uid:")) mine = line.substring(4).trim().split(Regex("\\s+")).firstOrNull()?.toIntOrNull() == uid
                        else if (line.startsWith("VmRSS:")) { rss = line.substring(6).trim().split(Regex("\\s+")).first().toLongOrNull() ?: 0L; break }
                    }
                }
                if (mine) kb += rss
            } catch (_: Exception) {}
        }
        val mi = android.app.ActivityManager.MemoryInfo()
        host.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(mi)
        // in root mode the guest runs as root, outside this uid: only the app itself is counted
        val who = if (app.kestrel.linux.session.RootMode.enabled(host, Paths(host).system)) "App only" else "Kestrel"
        return "$who ${gb(kb * 1024)} · ${gb(mi.availMem)} free"
    }

    private fun gb(bytes: Long) = "%.1f GB".format(bytes / 1073741824.0)

    private fun thermalName() = when (thermal) {
        0 -> "Normal"; 1 -> "Light"; 2 -> "Moderate"; 3 -> "Severe"; 4 -> "Critical"; 5 -> "Emergency"; else -> "Shutdown"
    }

    /** Shows the data in whichever view is open, and the one status line for screen readers. */
    private fun refresh() {
        val series = FloatArray(count) { fpsRing[(head - count + it + SAMPLES) % SAMPLES] }
        val f = "%.0f".format(fps)
        val ms = if (fps > 0.5f) "%.1f".format(1000f / fps) else "–"
        val (ink, bg) = when {
            thermal >= 3 -> t.danger to ((t.danger and 0xFFFFFF) or 0x33000000)
            thermal == 2 -> warn() to t.warnbg
            else -> t.ok to t.okbg
        }
        pillFps.text = f; pillMs.text = "$ms ms"
        pillDot.background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(ink) }
        spark.set(series)
        cardFps.text = f; cardMs.text = "fps · $ms ms per frame"
        graph.set(series)
        thermalChip.text = thermalName(); thermalChip.setTextColor(ink)
        thermalChip.background = GradientDrawable().apply { setColor(bg); cornerRadius = dpf(10f) }
        batteryView.text = batteryText
        memoryView.text = memoryText
        val line = "Performance: $f frames per second, ${if (ms == "–") "no" else ms} milliseconds per frame, thermal ${thermalName()}"
        if (expanded) {
            card.contentDescription = "$line, battery $batteryText, memory $memoryText, graphics $graphics"
            card.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            pill.contentDescription = null
        } else {
            pill.contentDescription = "$line. Tap for details"
            pill.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }
        for (v in listOf(pill, card)) v.accessibilityDelegate = object : AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(h: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(h, info)
                info.className = "android.widget.TextView"
                info.setLiveRegion(View.ACCESSIBILITY_LIVE_REGION_NONE)
            }
        }
    }

    /** A line graph of the last samples (frames per second, 0 to 120), right-aligned so the newest sits at "now". */
    private class SeriesView(ctx: Context, private val t: Theme.Tokens, private val wDp: Int, private val hDp: Int, strokeDp: Float, private val axis: Boolean) : View(ctx) {
        private val d = ctx.resources.displayMetrics.density
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = t.text; style = Paint.Style.STROKE; strokeWidth = strokeDp * d; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND }
        private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = t.line2; style = Paint.Style.STROKE; strokeWidth = d; pathEffect = DashPathEffect(floatArrayOf(3 * d, 4 * d), 0f) }
        private val cap = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = t.muted; textSize = 9 * d; textAlign = Paint.Align.RIGHT }
        private var values = FloatArray(0)
        init { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO }
        fun set(v: FloatArray) { values = v; invalidate() }
        override fun onMeasure(w: Int, h: Int) {
            val mw = MeasureSpec.getMode(w)
            setMeasuredDimension(if (mw == MeasureSpec.EXACTLY) MeasureSpec.getSize(w) else (wDp * d).toInt(),
                if (MeasureSpec.getMode(h) == MeasureSpec.EXACTLY) MeasureSpec.getSize(h) else (hDp * d).toInt())
        }
        override fun onDraw(c: Canvas) {
            val w = width.toFloat(); val h = height.toFloat()
            // the mapping: 120 fps at 8 dp from the top (the graph), the full height (the sparkline)
            val top = if (axis) 8 * d else line.strokeWidth / 2
            val bottom = h - line.strokeWidth / 2
            if (axis) {
                c.drawLine(0f, top, w, top, dash)
                c.drawText("120", w - 2 * d, top - 2 * d, cap)
            }
            val n = values.size
            if (n == 0) return
            val p = Path()
            for (i in 0 until n) {
                val x = w - (n - 1 - i) * w / (SAMPLES - 1)
                val y = bottom - values[i].coerceIn(0f, 120f) / 120f * (bottom - top)
                if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
            }
            if (n == 1) c.drawPoint(w, bottom - values[0].coerceIn(0f, 120f) / 120f * (bottom - top), line) else c.drawPath(p, line)
        }
    }

    companion object { const val SAMPLES = 60 }
}
