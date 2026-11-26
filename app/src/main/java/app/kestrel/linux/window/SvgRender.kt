package app.kestrel.linux.window

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import com.caverock.androidsvg.RenderOptions
import com.caverock.androidsvg.SVG
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.w3c.dom.Node

/**
 * SVG icons of the Linux apps (Android has no SVG decoder). AndroidSVG draws them; a small renderer of
 * our own is the fallback when the library cannot read a file or draws nothing. The small one does: paths, basic shapes, groups, `use`, transforms, solid colours, linear and radial
 * gradients, opacity, simple clip paths, strokes, and the little CSS icon themes use (`<style>`
 * rules, `currentColor`). Filters, masks and text are skipped, the rest of the picture still shows.
 * The file is the guest's: bounded in size, depth and elements, with no entities or external files.
 */
object SvgRender {
    private const val MAX_BYTES = 2 * 1024 * 1024
    private const val MAX_ELEMENTS = SvgGuard.MAX_ELEMENTS
    private const val MAX_DEPTH = SvgGuard.MAX_DEPTH

    /**
     * [bytes] (plain or gzipped SVG) drawn to fit a [size] by [size] bitmap, or null when it is not a usable SVG.
     * AndroidSVG draws it (masks, CSS, gradients with href chains...); the small renderer below only takes over
     * when the library cannot parse the file or draws nothing.
     */
    fun render(bytes: ByteArray, size: Int): Bitmap? {
        val raw = try { unzip(bytes) } catch (_: Throwable) { null } ?: return null
        // no DOCTYPE or ENTITY (any encoding), bounded depth and `use` expansion: before either renderer
        if (SvgGuard.check(raw) == null) return null
        val lib = renderLibrary(raw, size)
        if (lib != null && !isBlank(lib)) return lib
        // a picture that drew nothing is no icon: null gives the app its letter tile
        return renderLite(raw, size)?.takeIf { !isBlank(it) }
    }

    /** The library's drawing of plain SVG [raw], or null when it fails. */
    fun renderLibrary(raw: ByteArray, size: Int): Bitmap? = try {
        SVG.setInternalEntitiesEnabled(false)
        val svg = SVG.getFromInputStream(ByteArrayInputStream(raw))
        // no viewBox (width and height only): the page is the whole width by height, then scaled to fit
        if (svg.documentViewBox == null) {
            val w = svg.documentWidth.takeIf { it > 0f } ?: 48f
            val h = svg.documentHeight.takeIf { it > 0f } ?: w
            svg.setDocumentViewBox(0f, 0f, w, h)
        }
        svg.setDocumentWidth("100%")
        svg.setDocumentHeight("100%")
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        svg.renderToCanvas(Canvas(bmp), RenderOptions().viewPort(0f, 0f, size.toFloat(), size.toFloat()))
        bmp
    } catch (e: Throwable) { lastError = e; null }

    /** The last failure of [renderLibrary] or [renderLite], for the debug dump. */
    @Volatile var lastError: Throwable? = null

    /** True when (almost) no pixel is visible: a picture that drew nothing. */
    fun isBlank(b: Bitmap): Boolean {
        val px = IntArray(b.width * b.height)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        return px.count { (it ushr 24) > 24 } < px.size / 200
    }

    fun renderLite(raw: ByteArray, size: Int): Bitmap? = try { Doc(raw).draw(size) } catch (e: Throwable) { lastError = e; null }

    private fun unzip(b: ByteArray): ByteArray? {
        if (b.size > 2 && b[0] == 0x1f.toByte() && b[1] == 0x8b.toByte()) {
            val out = ByteArrayOutputStream()
            GZIPInputStream(ByteArrayInputStream(b)).use { zin ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = zin.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) return null
                }
            }
            return out.toByteArray()
        }
        return if (b.size <= MAX_BYTES) b else null
    }

    private val INHERITED = setOf("fill", "stroke", "fill-opacity", "stroke-opacity", "stroke-width", "stroke-linecap", "stroke-linejoin",
        "stroke-miterlimit", "fill-rule", "color", "visibility")
    private val PRESENTATION = INHERITED + setOf("opacity", "display", "stop-color", "stop-opacity", "clip-path", "clip-rule")

    private class Doc(bytes: ByteArray) {
        val ids = HashMap<String, Element>()
        val rules = ArrayList<SvgCss.Rule>()
        val root: Element
        var count = 0
        var visits = 0
        var vbW = 100.0
        var vbH = 100.0

        init {
            // the guest's file: no entity tricks, no DOCTYPE (also when called without [render])
            require(SvgGuard.check(bytes) != null)
            val f = DocumentBuilderFactory.newInstance()
            f.isNamespaceAware = false
            f.isExpandEntityReferences = false
            for (feat in listOf("http://apache.org/xml/features/disallow-doctype-decl", "http://xml.org/sax/features/external-general-entities",
                "http://xml.org/sax/features/external-parameter-entities", "http://apache.org/xml/features/nonvalidating/load-external-dtd")) {
                try { f.setFeature(feat, feat.contains("disallow")) } catch (_: Exception) {}
            }
            val b = f.newDocumentBuilder()
            b.setEntityResolver { _, _ -> org.xml.sax.InputSource(java.io.StringReader("")) }
            root = b.parse(ByteArrayInputStream(bytes)).documentElement
            index(root, 0)
        }

        fun name(e: Element) = e.tagName.substringAfter(':')

        fun index(e: Element, depth: Int) {
            if (++count > MAX_ELEMENTS || depth > MAX_DEPTH) throw IllegalStateException("too big")
            if (e.hasAttribute("id")) ids.putIfAbsent(e.getAttribute("id"), e)
            if (name(e) == "style") rules.addAll(SvgCss.rules(e.textContent ?: ""))
            var c = e.firstChild
            while (c != null) { if (c.nodeType == Node.ELEMENT_NODE) index(c as Element, depth + 1); c = c.nextSibling }
        }

        fun children(e: Element): List<Element> {
            val out = ArrayList<Element>()
            var c = e.firstChild
            while (c != null) { if (c.nodeType == Node.ELEMENT_NODE) out.add(c as Element); c = c.nextSibling }
            return out
        }

        /** The element's properties over [inh]: inherited ones carry down; attributes, then CSS rules, then `style`. */
        fun props(e: Element, inh: Map<String, String>): Map<String, String> {
            val out = HashMap<String, String>()
            for (k in INHERITED) inh[k]?.let { out[k] = it }
            for (k in PRESENTATION) if (e.hasAttribute(k)) out[k] = e.getAttribute(k).trim()
            val classes = e.getAttribute("class").split(' ').filter { it.isNotEmpty() }
            val id = e.getAttribute("id").ifEmpty { null }
            val tag = name(e)
            for (r in rules) if (r.selectors.any { SvgCss.matches(it, tag, id, classes) }) out.putAll(r.props.filterKeys { it in PRESENTATION })
            if (e.hasAttribute("style")) out.putAll(SvgCss.declarations(e.getAttribute("style")).filterKeys { it in PRESENTATION })
            return out
        }

        fun num(s: String?, ref: Double = 0.0): Double? {
            val t = s?.trim() ?: return null
            if (t.isEmpty()) return null
            if (t.endsWith("%")) return t.dropLast(1).toDoubleOrNull()?.let { it / 100 * ref }
            val u = listOf("px" to 1.0, "pt" to 4.0 / 3, "pc" to 16.0, "mm" to 3.7795, "cm" to 37.795, "in" to 96.0).firstOrNull { t.endsWith(it.first) }
            return if (u != null) t.dropLast(u.first.length).toDoubleOrNull()?.times(u.second) else t.toDoubleOrNull()
        }

        fun matrix(m: DoubleArray) = Matrix().apply {
            setValues(floatArrayOf(m[0].toFloat(), m[2].toFloat(), m[4].toFloat(), m[1].toFloat(), m[3].toFloat(), m[5].toFloat(), 0f, 0f, 1f))
        }

        fun draw(size: Int): Bitmap? {
            if (name(root) != "svg") return null
            val vb = SvgTransform.numbers(root.getAttribute("viewBox"))
            val w = num(root.getAttribute("width"))?.takeIf { it > 0 }
            val h = num(root.getAttribute("height"))?.takeIf { it > 0 }
            val (vx, vy, vw, vh) = if (vb.size == 4 && vb[2] > 0 && vb[3] > 0) vb else listOf(0.0, 0.0, w ?: 48.0, h ?: w ?: 48.0)
            vbW = vw; vbH = vh
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val s = minOf(size / vw, size / vh)
            c.translate(((size - vw * s) / 2).toFloat(), ((size - vh * s) / 2).toFloat())
            c.scale(s.toFloat(), s.toFloat())
            c.translate(-vx.toFloat(), -vy.toFloat())
            node(root, emptyMap(), c, 0, true)
            return bmp
        }

        /** Draws [e] and what is in it. */
        fun node(e: Element, inh: Map<String, String>, c: Canvas, depth: Int, top: Boolean = false) {
            if (depth > MAX_DEPTH) return
            if (++visits > SvgGuard.MAX_VISITS) throw IllegalStateException("too many nodes")
            val tag = name(e)
            if (tag in setOf("defs", "clipPath", "mask", "filter", "linearGradient", "radialGradient", "pattern", "marker", "style", "title", "desc",
                    "metadata", "namedview", "text", "symbol", "image", "script", "foreignObject")) return
            val p = props(e, inh)
            if (p["display"] == "none" || p["visibility"] == "hidden" || p["visibility"] == "collapse") return
            val opacity = (p["opacity"]?.trim()?.toDoubleOrNull() ?: 1.0).coerceIn(0.0, 1.0)
            val group = tag in setOf("g", "svg", "a", "switch", "use")
            val saved = c.save()
            try {
                if (!top && e.hasAttribute("transform")) c.concat(matrix(SvgTransform.parse(e.getAttribute("transform"))))
                clip(e, p, c)
                val layer = group && opacity < 1.0
                if (layer) c.saveLayerAlpha(null, (opacity * 255).toInt())
                when (tag) {
                    "g", "a", "switch", "svg" -> for (k in children(e)) node(k, p, c, depth + 1)
                    "use" -> {
                        val t = ids[e.getAttribute("xlink:href").ifEmpty { e.getAttribute("href") }.removePrefix("#")]
                        if (t != null && t !== e) {
                            c.translate((num(e.getAttribute("x")) ?: 0.0).toFloat(), (num(e.getAttribute("y")) ?: 0.0).toFloat())
                            if (name(t) == "symbol" || name(t) == "svg") for (k in children(t)) node(k, p, c, depth + 1) else node(t, p, c, depth + 1)
                        }
                    }
                    else -> shape(e, tag, p, if (group) 1.0 else opacity, c)
                }
            } finally { c.restoreToCount(saved) }
        }

        fun clip(e: Element, p: Map<String, String>, c: Canvas) {
            val ref = Regex("url\\(\\s*#([^)\\s]+)\\s*\\)").find(p["clip-path"] ?: e.getAttribute("clip-path"))?.groupValues?.get(1) ?: return
            val cp = ids[ref]?.takeIf { name(it) == "clipPath" } ?: return
            val path = Path()
            for (k in children(cp)) {
                val sp = shapePath(k, name(k)) ?: continue
                if (k.hasAttribute("transform")) sp.transform(matrix(SvgTransform.parse(k.getAttribute("transform"))))
                path.addPath(sp)
            }
            if (cp.hasAttribute("transform")) path.transform(matrix(SvgTransform.parse(cp.getAttribute("transform"))))
            c.clipPath(path)
        }

        fun shapePath(e: Element, tag: String): Path? {
            fun a(n: String, ref: Double = 0.0) = num(e.getAttribute(n), ref)
            val p = Path()
            when (tag) {
                "path" -> {
                    for (s in SvgPathData.parse(e.getAttribute("d"))) {
                        val v = s.v
                        when (s.op) {
                            'M' -> p.moveTo(v[0].toFloat(), v[1].toFloat())
                            'L' -> p.lineTo(v[0].toFloat(), v[1].toFloat())
                            'C' -> p.cubicTo(v[0].toFloat(), v[1].toFloat(), v[2].toFloat(), v[3].toFloat(), v[4].toFloat(), v[5].toFloat())
                            'Q' -> p.quadTo(v[0].toFloat(), v[1].toFloat(), v[2].toFloat(), v[3].toFloat())
                            'Z' -> p.close()
                        }
                    }
                }
                "rect" -> {
                    val x = a("x", vbW) ?: 0.0; val y = a("y", vbH) ?: 0.0
                    val w = a("width", vbW) ?: return null; val h = a("height", vbH) ?: return null
                    if (w <= 0 || h <= 0) return null
                    var rx = a("rx", vbW); var ry = a("ry", vbH)
                    if (rx == null) rx = ry; if (ry == null) ry = rx
                    val r = RectF(x.toFloat(), y.toFloat(), (x + w).toFloat(), (y + h).toFloat())
                    if ((rx ?: 0.0) > 0) p.addRoundRect(r, minOf(rx!!, w / 2).toFloat(), minOf(ry!!, h / 2).toFloat(), Path.Direction.CW) else p.addRect(r, Path.Direction.CW)
                }
                "circle" -> {
                    val r = a("r", vbW) ?: return null
                    if (r <= 0) return null
                    p.addCircle((a("cx", vbW) ?: 0.0).toFloat(), (a("cy", vbH) ?: 0.0).toFloat(), r.toFloat(), Path.Direction.CW)
                }
                "ellipse" -> {
                    val rx = a("rx", vbW) ?: return null; val ry = a("ry", vbH) ?: return null
                    if (rx <= 0 || ry <= 0) return null
                    val cx = a("cx", vbW) ?: 0.0; val cy = a("cy", vbH) ?: 0.0
                    p.addOval(RectF((cx - rx).toFloat(), (cy - ry).toFloat(), (cx + rx).toFloat(), (cy + ry).toFloat()), Path.Direction.CW)
                }
                "line" -> {
                    p.moveTo((a("x1", vbW) ?: 0.0).toFloat(), (a("y1", vbH) ?: 0.0).toFloat())
                    p.lineTo((a("x2", vbW) ?: 0.0).toFloat(), (a("y2", vbH) ?: 0.0).toFloat())
                }
                "polyline", "polygon" -> {
                    val n = SvgTransform.numbers(e.getAttribute("points"))
                    if (n.size < 4) return null
                    p.moveTo(n[0].toFloat(), n[1].toFloat())
                    var i = 2
                    while (i + 1 < n.size) { p.lineTo(n[i].toFloat(), n[i + 1].toFloat()); i += 2 }
                    if (tag == "polygon") p.close()
                }
                else -> return null
            }
            return p
        }

        fun shape(e: Element, tag: String, p: Map<String, String>, opacity: Double, c: Canvas) {
            val path = shapePath(e, tag) ?: return
            val bounds = RectF().also { path.computeBounds(it, true) }
            val cur = SvgColor.parse(p["color"]) ?: 0xFF000000.toInt()
            path.fillType = if (p["fill-rule"] == "evenodd") Path.FillType.EVEN_ODD else Path.FillType.WINDING
            val fill = paint(p["fill"] ?: "black", (p["fill-opacity"]?.toDoubleOrNull() ?: 1.0) * opacity, bounds, cur)
            if (fill != null && tag != "line") { fill.style = Paint.Style.FILL; c.drawPath(path, fill) }
            val stroke = paint(p["stroke"] ?: "none", (p["stroke-opacity"]?.toDoubleOrNull() ?: 1.0) * opacity, bounds, cur)
            if (stroke != null) {
                stroke.style = Paint.Style.STROKE
                stroke.strokeWidth = (num(p["stroke-width"]) ?: 1.0).toFloat()
                stroke.strokeCap = when (p["stroke-linecap"]) { "round" -> Paint.Cap.ROUND; "square" -> Paint.Cap.SQUARE; else -> Paint.Cap.BUTT }
                stroke.strokeJoin = when (p["stroke-linejoin"]) { "round" -> Paint.Join.ROUND; "bevel" -> Paint.Join.BEVEL; else -> Paint.Join.MITER }
                stroke.strokeMiter = (p["stroke-miterlimit"]?.toDoubleOrNull() ?: 4.0).toFloat()
                c.drawPath(path, stroke)
            }
        }

        /** A paint for a fill or stroke value (a colour, currentColor or url(#gradient)); null for none. */
        fun paint(value: String, alpha: Double, bounds: RectF, current: Int): Paint? {
            val v = value.trim()
            val a = alpha.coerceIn(0.0, 1.0)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            if (v.startsWith("url(")) {
                val m = Regex("url\\(\\s*#([^)\\s]+)\\s*\\)\\s*(.*)").find(v)
                val g = m?.let { ids[it.groupValues[1]] }
                val sh = g?.let { gradient(it, bounds, a) }
                if (sh != null) { p.shader = sh; return p }
                // no usable gradient: the fallback colour, else nothing
                val fb = m?.groupValues?.get(2)?.trim().orEmpty()
                return if (fb.isEmpty() || fb == "none") null else paint(fb, alpha, bounds, current)
            }
            val col = if (v.equals("currentColor", true)) current else SvgColor.parse(v) ?: return null
            p.color = col
            p.alpha = (((col ushr 24) / 255.0) * a * 255).toInt().coerceIn(0, 255)
            return p
        }

        /** [name] of gradient [g] or the one it refers to with href, null when none has it. */
        fun gattr(g: Element, name: String, depth: Int = 0): String? {
            if (g.hasAttribute(name)) return g.getAttribute(name)
            if (depth > 8) return null
            val h = ids[g.getAttribute("xlink:href").ifEmpty { g.getAttribute("href") }.removePrefix("#")] ?: return null
            return if (h === g) null else gattr(h, name, depth + 1)
        }

        fun stopsOf(g: Element, depth: Int = 0): List<Element> {
            val s = children(g).filter { name(it) == "stop" }
            if (s.isNotEmpty() || depth > 8) return s
            val h = ids[g.getAttribute("xlink:href").ifEmpty { g.getAttribute("href") }.removePrefix("#")] ?: return s
            return if (h === g) s else stopsOf(h, depth + 1)
        }

        fun gradient(g: Element, bounds: RectF, alpha: Double): Shader? {
            val kind = name(g)
            if (kind != "linearGradient" && kind != "radialGradient") return null
            val stops = stopsOf(g).take(64)
            if (stops.isEmpty()) return null
            val colors = IntArray(stops.size)
            val pos = FloatArray(stops.size)
            var last = 0f
            for ((i, s) in stops.withIndex()) {
                val sp = props(s, emptyMap())
                val raw = s.getAttribute("offset").trim()
                val off = (if (raw.endsWith("%")) raw.dropLast(1).toFloatOrNull()?.div(100) else raw.toFloatOrNull()) ?: 0f
                last = maxOf(last, off.coerceIn(0f, 1f)); pos[i] = last
                val cur = SvgColor.parse(sp["color"]) ?: 0xFF000000.toInt()
                val sc = (sp["stop-color"] ?: "black").let { if (it.equals("currentColor", true)) cur else SvgColor.parse(it) ?: 0xFF000000.toInt() }
                val so = (sp["stop-opacity"]?.toDoubleOrNull() ?: 1.0).coerceIn(0.0, 1.0)
                colors[i] = (((sc ushr 24) * so * alpha).toInt().coerceIn(0, 255) shl 24) or (sc and 0xFFFFFF)
            }
            val bbox = (gattr(g, "gradientUnits") ?: "objectBoundingBox") != "userSpaceOnUse"
            if (bbox && (bounds.width() <= 0f || bounds.height() <= 0f)) return null
            fun coord(n: String, def: String, ref: Double): Float {
                val raw = (gattr(g, n) ?: def).trim()
                return if (bbox) (if (raw.endsWith("%")) (raw.dropLast(1).toDoubleOrNull() ?: 0.0) / 100 else raw.toDoubleOrNull() ?: 0.0).toFloat()
                else (num(raw, ref) ?: 0.0).toFloat()
            }
            val tile = when (gattr(g, "spreadMethod")) { "reflect" -> Shader.TileMode.MIRROR; "repeat" -> Shader.TileMode.REPEAT; else -> Shader.TileMode.CLAMP }
            val sh: Shader = if (kind == "linearGradient") {
                LinearGradient(coord("x1", "0%", vbW), coord("y1", "0%", vbH), coord("x2", "100%", vbW), coord("y2", "0%", vbH), colors, pos, tile)
            } else {
                val r = coord("r", "50%", maxOf(vbW, vbH))
                if (r <= 0f) return null
                RadialGradient(coord("cx", "50%", vbW), coord("cy", "50%", vbH), r, colors, pos, tile)
            }
            val m = Matrix()
            if (bbox) { m.postTranslate(bounds.left, bounds.top); m.preScale(bounds.width(), bounds.height()) }
            gattr(g, "gradientTransform")?.let { m.preConcat(matrix(SvgTransform.parse(it))) }
            sh.setLocalMatrix(m)
            return sh
        }
    }
}
