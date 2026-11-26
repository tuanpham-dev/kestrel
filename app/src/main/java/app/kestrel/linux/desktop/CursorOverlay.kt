package app.kestrel.linux.desktop

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.os.FileObserver
import android.os.SystemClock
import app.kestrel.linux.Compositor
import app.kestrel.linux.session.Paths
import java.io.File

/**
 * The pointer in trackpad mode. Android draws no pointer for touch input, so this view draws
 * the cursor shape Linux asked for at the trackpad's position. A cursor a Linux app draws
 * itself (X11 apps, most of XFCE) is already in the compositor's picture: nothing is drawn then.
 * A shape asked for by name is drawn from the Linux system's cursor theme: the theme
 * and size come from `cursor` in the run directory (the guest writes "<theme> <size>"), the size is
 * multiplied by the desktop scale; the built-in arrow or beam is the fallback.
 */
class CursorOverlay(ctx: Context, private val pad: Trackpad) : View(ctx) {
    private val d = ctx.resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; style = Paint.Style.FILL }
    private val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 1.5f * d; strokeJoin = Paint.Join.ROUND }
    private val arrow = Path().apply {
        // a classic arrow, tip at (0, 0), 20 dp tall
        val u = d
        moveTo(0f, 0f); lineTo(0f, 17f * u); lineTo(4.2f * u, 13f * u); lineTo(7.2f * u, 19.5f * u)
        lineTo(10f * u, 18.3f * u); lineTo(7f * u, 12f * u); lineTo(12.5f * u, 12f * u); close()
    }

    private class Shape(val bitmaps: List<Bitmap>, val hotX: List<Float>, val hotY: List<Float>, val delays: List<Int>, val total: Int)

    private val paths = Paths(ctx)
    private var theme: XCursorTheme? = null
    private var cursorSize = 24
    private val shapes = HashMap<String, Shape?>() // a null value: the theme has no such shape
    private var shapePx = 0
    private var observer: FileObserver? = null

    /** Reads the run directory's `cursor` file again and forgets the loaded shapes (also at resume). */
    fun reload() {
        val text = try { File(paths.run, "cursor").readText().trim() } catch (_: Exception) { "" }
        val at = text.lastIndexOf(' ')
        val name = if (at > 0) text.substring(0, at).trim() else "default"
        val size = (if (at > 0) text.substring(at + 1).toIntOrNull() else null)?.takeIf { it in 1..512 } ?: 24
        shapes.clear(); loading.clear(); generation++
        cursorSize = size
        theme = try { XCursorTheme(paths.rootfs, paths.desktopHome(paths.system), name) } catch (_: Exception) { null }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reload()
        // the guest renames a temp file over `cursor`: the directory sees the move
        observer = object : FileObserver(paths.run, MOVED_TO or CLOSE_WRITE or CREATE) {
            override fun onEvent(event: Int, path: String?) { if (path == "cursor") post { reload() } }
        }.also { it.startWatching() }
    }

    override fun onDetachedFromWindow() {
        observer?.stopWatching(); observer = null
        super.onDetachedFromWindow()
    }

    /** Bumped when the theme or the size changes: a load still running for an older one is dropped. */
    private var generation = 0
    private val loading = HashSet<String>()
    private val loader = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "kestrel-cursor").apply { isDaemon = true } }

    /**
     * The loaded shape, or null while it loads (the built-in arrow is drawn meanwhile) or when the theme
     * has none (remembered, so it is looked up once). Files are read and bitmaps made off the main thread.
     */
    private fun shape(name: String, wantPx: Int): Shape? {
        if (wantPx != shapePx) { shapes.clear(); shapePx = wantPx; generation++; loading.clear() }
        if (shapes.containsKey(name)) return shapes[name]
        val t = theme
        if (t == null) { shapes[name] = null; return null }
        if (!loading.add(name)) return null
        val gen = generation
        loader.execute {
            val made = try { build(t, name, wantPx) } catch (_: Throwable) { null } // a broken file or no memory: the built-in arrow
            post {
                if (gen != generation) return@post
                loading.remove(name)
                shapes[name] = made
                invalidate()
            }
        }
        return null
    }

    private fun build(t: XCursorTheme, name: String, wantPx: Int): Shape? {
        val f = t.load(name, wantPx) ?: return null
        val k0 = wantPx.toFloat() / f.nominal
        val bmps = ArrayList<Bitmap>(); val hx = ArrayList<Float>(); val hy = ArrayList<Float>(); val delays = ArrayList<Int>()
        var total = 0L
        for (fr in f.frames) {
            val k = XCursorTheme.clampScale(k0, fr.width, fr.height)
            val w = Math.max(1, Math.round(fr.width * k)); val h = Math.max(1, Math.round(fr.height * k))
            if (bmps.isNotEmpty() && total + w.toLong() * h > XCursorTheme.MAX_SCALED_TOTAL) break
            total += w.toLong() * h
            val b = Bitmap.createBitmap(fr.argb, fr.width, fr.height, Bitmap.Config.ARGB_8888)
            bmps.add(if (w == fr.width && h == fr.height) b else Bitmap.createScaledBitmap(b, w, h, true))
            hx.add(fr.hotX * k); hy.add(fr.hotY * k); delays.add(fr.delayMs.coerceAtLeast(10))
        }
        if (bmps.isEmpty()) return null
        return Shape(bmps, hx, hy, delays, delays.sum())
    }

    /** Shown at all: trackpad mode, the last input was a finger, and no game holds the pointer. */
    var active = false
        set(v) { if (field != v) { field = v; invalidate() } }

    init {
        isClickable = false; isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(c: Canvas) {
        if (!active || pad.x < 0 || Compositor.captureRoot >= 0) return
        val cur = Compositor.cursor
        c.save()
        c.translate(pad.x, pad.y)
        when (cur) {
            is Compositor.Cursor.Image -> c.drawBitmap(cur.bitmap, -cur.hotX, -cur.hotY, null)
            is Compositor.Cursor.Named -> if (cur.name != null) {
                val wantPx = Math.round(cursorSize * pad.scale.coerceAtLeast(1f))
                val key = if (cur.name in XCursorTheme.LEGACY) cur.name else "default"
                val sh = try { shape(key, wantPx) } catch (_: Throwable) { null }
                if (sh != null) {
                    var i = 0
                    if (sh.bitmaps.size > 1) {
                        var t = (SystemClock.uptimeMillis() % sh.total).toInt()
                        while (i < sh.delays.size - 1 && t >= sh.delays[i]) { t -= sh.delays[i]; i++ }
                        postInvalidateDelayed((sh.delays[i] - t).toLong())
                    }
                    c.drawBitmap(sh.bitmaps[i], -sh.hotX[i], -sh.hotY[i], null)
                } else {
                    // the built-in shapes are 19.5 dp tall; the arrow is cursorSize x scale px high
                    val k = wantPx / (19.5f * d)
                    c.scale(k, k)
                    drawBuiltIn(c, cur.name)
                }
            } // else hidden, or drawn by the compositor
        }
        c.restore()
    }

    private fun drawBuiltIn(c: Canvas, name: String?) {
        when (name) {
            "text", "vertical-text" -> {
                val h = 9f * d; val w = 3f * d
                for (p in listOf(edge.apply { strokeWidth = 4f * d }, fill.apply { strokeWidth = 1.6f * d; style = Paint.Style.STROKE })) {
                    c.drawLine(0f, -h, 0f, h, p); c.drawLine(-w, -h, w, -h, p); c.drawLine(-w, h, w, h, p)
                }
                edge.strokeWidth = 1.5f * d; fill.style = Paint.Style.FILL
            }
            else -> { c.drawPath(arrow, fill); c.drawPath(arrow, edge) }
        }
    }
}
