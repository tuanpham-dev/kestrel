package app.kestrel.linux.window

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** One drawing step of an SVG path, in absolute coordinates: M x y, L x y, C x1 y1 x2 y2 x y, Q x1 y1 x y, Z. */
class PathSeg(val op: Char, val v: DoubleArray)

/** The parts of SVG that need no Android classes: path data, colours, transforms, a little CSS (JVM tests cover them). */
object SvgPathData {
    private class Scan(val s: String) {
        var i = 0
        fun ws() { while (i < s.length && (s[i].isWhitespace() || s[i] == ',')) i++ }
        fun more(): Boolean { ws(); return i < s.length }
        fun peekCmd(): Char? { ws(); return if (i < s.length && s[i].isLetter()) s[i] else null }
        fun num(): Double? {
            ws()
            val st = i
            if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
            var digits = 0
            while (i < s.length && s[i].isDigit()) { i++; digits++ }
            if (i < s.length && s[i] == '.') { i++; while (i < s.length && s[i].isDigit()) { i++; digits++ } }
            if (digits == 0) { i = st; return null }
            if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                val save = i
                i++
                if (i < s.length && (s[i] == '-' || s[i] == '+')) i++
                if (i < s.length && s[i].isDigit()) { while (i < s.length && s[i].isDigit()) i++ } else i = save
            }
            return s.substring(st, i).toDoubleOrNull()
        }
        /** An arc flag: one character, 0 or 1, with no separator needed after it. */
        fun flag(): Double? { ws(); if (i < s.length && (s[i] == '0' || s[i] == '1')) return (s[i++] - '0').toDouble(); return null }
    }

    /** At most this many segments: a hostile file does not get unbounded work. */
    private const val MAX_SEGS = 20000

    fun parse(d: String): List<PathSeg> {
        val sc = Scan(d)
        val out = ArrayList<PathSeg>()
        var cx = 0.0; var cy = 0.0; var sx = 0.0; var sy = 0.0
        var lcx = 0.0; var lcy = 0.0 // the last control point (for S and T)
        var prev = ' '
        var cmd = ' '
        while (sc.more() && out.size < MAX_SEGS) {
            val c = sc.peekCmd()
            if (c != null) { sc.i++; cmd = c } else if (cmd == ' ') return out
            else if (cmd == 'M') cmd = 'L' else if (cmd == 'm') cmd = 'l' else if (cmd == 'Z' || cmd == 'z') return out
            val rel = cmd.isLowerCase()
            val ox = if (rel) cx else 0.0
            val oy = if (rel) cy else 0.0
            fun n() = sc.num()
            when (cmd.uppercaseChar()) {
                'Z' -> { out.add(PathSeg('Z', DoubleArray(0))); cx = sx; cy = sy }
                'M' -> { val x = n() ?: return out; val y = n() ?: return out; cx = ox + x; cy = oy + y; sx = cx; sy = cy; out.add(PathSeg('M', doubleArrayOf(cx, cy))) }
                'L' -> { val x = n() ?: return out; val y = n() ?: return out; cx = ox + x; cy = oy + y; out.add(PathSeg('L', doubleArrayOf(cx, cy))) }
                'H' -> { val x = n() ?: return out; cx = ox + x; out.add(PathSeg('L', doubleArrayOf(cx, cy))) }
                'V' -> { val y = n() ?: return out; cy = oy + y; out.add(PathSeg('L', doubleArrayOf(cx, cy))) }
                'C' -> {
                    val a = n() ?: return out; val b = n() ?: return out; val c2 = n() ?: return out; val d2 = n() ?: return out
                    val x = n() ?: return out; val y = n() ?: return out
                    out.add(PathSeg('C', doubleArrayOf(ox + a, oy + b, ox + c2, oy + d2, ox + x, oy + y)))
                    lcx = ox + c2; lcy = oy + d2; cx = ox + x; cy = oy + y
                }
                'S' -> {
                    val c2 = n() ?: return out; val d2 = n() ?: return out; val x = n() ?: return out; val y = n() ?: return out
                    val p = prev.uppercaseChar()
                    val x1 = if (p == 'C' || p == 'S') 2 * cx - lcx else cx
                    val y1 = if (p == 'C' || p == 'S') 2 * cy - lcy else cy
                    out.add(PathSeg('C', doubleArrayOf(x1, y1, ox + c2, oy + d2, ox + x, oy + y)))
                    lcx = ox + c2; lcy = oy + d2; cx = ox + x; cy = oy + y
                }
                'Q' -> {
                    val a = n() ?: return out; val b = n() ?: return out; val x = n() ?: return out; val y = n() ?: return out
                    out.add(PathSeg('Q', doubleArrayOf(ox + a, oy + b, ox + x, oy + y)))
                    lcx = ox + a; lcy = oy + b; cx = ox + x; cy = oy + y
                }
                'T' -> {
                    val x = n() ?: return out; val y = n() ?: return out
                    val p = prev.uppercaseChar()
                    val x1 = if (p == 'Q' || p == 'T') 2 * cx - lcx else cx
                    val y1 = if (p == 'Q' || p == 'T') 2 * cy - lcy else cy
                    out.add(PathSeg('Q', doubleArrayOf(x1, y1, ox + x, oy + y)))
                    lcx = x1; lcy = y1; cx = ox + x; cy = oy + y
                }
                'A' -> {
                    val rx = n() ?: return out; val ry = n() ?: return out; val rot = n() ?: return out
                    val fa = sc.flag() ?: return out; val fs = sc.flag() ?: return out
                    val x = n() ?: return out; val y = n() ?: return out
                    arc(out, cx, cy, rx, ry, rot, fa != 0.0, fs != 0.0, ox + x, oy + y)
                    cx = ox + x; cy = oy + y
                }
                else -> return out
            }
            prev = cmd
        }
        return out
    }

    /** An elliptical arc as cubic curves (SVG implementation notes, F.6). */
    private fun arc(out: MutableList<PathSeg>, x0: Double, y0: Double, rx0: Double, ry0: Double, rotDeg: Double, large: Boolean, sweep: Boolean, x: Double, y: Double) {
        var rx = abs(rx0); var ry = abs(ry0)
        if ((x0 == x && y0 == y)) return
        if (rx == 0.0 || ry == 0.0) { out.add(PathSeg('L', doubleArrayOf(x, y))); return }
        val phi = rotDeg * PI / 180
        val cp = cos(phi); val sp = sin(phi)
        val dx = (x0 - x) / 2; val dy = (y0 - y) / 2
        val x1 = cp * dx + sp * dy; val y1 = -sp * dx + cp * dy
        val lam = x1 * x1 / (rx * rx) + y1 * y1 / (ry * ry)
        if (lam > 1) { val s = sqrt(lam); rx *= s; ry *= s }
        val num = rx * rx * ry * ry - rx * rx * y1 * y1 - ry * ry * x1 * x1
        val den = rx * rx * y1 * y1 + ry * ry * x1 * x1
        var k = if (den == 0.0) 0.0 else sqrt(maxOf(0.0, num / den))
        if (large == sweep) k = -k
        val cxp = k * rx * y1 / ry; val cyp = -k * ry * x1 / rx
        val cx = cp * cxp - sp * cyp + (x0 + x) / 2
        val cy = sp * cxp + cp * cyp + (y0 + y) / 2
        fun ang(ux: Double, uy: Double, vx: Double, vy: Double): Double {
            val dot = ux * vx + uy * vy
            val len = sqrt(ux * ux + uy * uy) * sqrt(vx * vx + vy * vy)
            var a = acos((dot / len).coerceIn(-1.0, 1.0))
            if (ux * vy - uy * vx < 0) a = -a
            return a
        }
        val th1 = atan2((y1 - cyp) / ry, (x1 - cxp) / rx)
        var dth = ang((x1 - cxp) / rx, (y1 - cyp) / ry, (-x1 - cxp) / rx, (-y1 - cyp) / ry)
        if (!sweep && dth > 0) dth -= 2 * PI else if (sweep && dth < 0) dth += 2 * PI
        val n = ceil(abs(dth) / (PI / 2) - 1e-9).toInt().coerceAtLeast(1)
        val step = dth / n
        val t = 4.0 / 3.0 * tan(step / 4)
        var a = th1
        repeat(n) {
            val c1 = cos(a); val s1 = sin(a); val c2 = cos(a + step); val s2 = sin(a + step)
            fun px(ux: Double, uy: Double) = cp * rx * ux - sp * ry * uy + cx
            fun py(ux: Double, uy: Double) = sp * rx * ux + cp * ry * uy + cy
            out.add(PathSeg('C', doubleArrayOf(
                px(c1 - t * s1, s1 + t * c1), py(c1 - t * s1, s1 + t * c1),
                px(c2 + t * s2, s2 - t * c2), py(c2 + t * s2, s2 - t * c2),
                if (it == n - 1) x else px(c2, s2), if (it == n - 1) y else py(c2, s2))))
            a += step
        }
    }
}

/** CSS colours of SVG: `#rgb`, `#rrggbb`, `#rrggbbaa`, `rgb()`, `rgba()` and the common names, as ARGB; null for none or unknown. */
object SvgColor {
    private val NAMES = mapOf(
        "black" to 0x000000, "white" to 0xFFFFFF, "red" to 0xFF0000, "green" to 0x008000, "blue" to 0x0000FF,
        "yellow" to 0xFFFF00, "orange" to 0xFFA500, "gray" to 0x808080, "grey" to 0x808080, "silver" to 0xC0C0C0,
        "purple" to 0x800080, "pink" to 0xFFC0CB, "brown" to 0xA52A2A, "cyan" to 0x00FFFF, "magenta" to 0xFF00FF,
        "lime" to 0x00FF00, "navy" to 0x000080, "teal" to 0x008080, "maroon" to 0x800000, "olive" to 0x808000)

    fun parse(text: String?): Int? {
        val s = text?.trim()?.lowercase() ?: return null
        if (s.isEmpty() || s == "none" || s == "transparent") return null
        if (s.startsWith("#")) {
            val h = s.substring(1)
            if (!h.all { it in "0123456789abcdef" }) return null
            return when (h.length) {
                3 -> (0xFF shl 24) or (h.map { (it.digitToInt(16) * 17) }.fold(0) { a, v -> (a shl 8) or v })
                4 -> { val v = h.map { it.digitToInt(16) * 17 }; (v[3] shl 24) or (v[0] shl 16) or (v[1] shl 8) or v[2] }
                6 -> (0xFF shl 24) or h.toInt(16)
                8 -> ((h.substring(6).toInt(16)) shl 24) or h.substring(0, 6).toInt(16)
                else -> null
            }
        }
        if (s.startsWith("rgb")) {
            val parts = s.substringAfter('(').substringBefore(')').split(',', ' ', '/').filter { it.isNotBlank() }
            if (parts.size < 3) return null
            fun ch(p: String): Int? = (if (p.endsWith("%")) p.dropLast(1).toDoubleOrNull()?.times(2.55) else p.toDoubleOrNull())?.toInt()?.coerceIn(0, 255)
            val a = if (parts.size > 3) ((parts[3].let { if (it.endsWith("%")) (it.dropLast(1).toDoubleOrNull() ?: 100.0) / 100 else it.toDoubleOrNull() ?: 1.0 }) * 255).toInt().coerceIn(0, 255) else 255
            val r = ch(parts[0]) ?: return null; val g = ch(parts[1]) ?: return null; val b = ch(parts[2]) ?: return null
            return (a shl 24) or (r shl 16) or (g shl 8) or b
        }
        return NAMES[s]?.let { (0xFF shl 24) or it }
    }
}

/** SVG `transform` lists as an affine matrix [a, b, c, d, e, f] (x' = a x + c y + e, y' = b x + d y + f). */
object SvgTransform {
    val IDENTITY get() = doubleArrayOf(1.0, 0.0, 0.0, 1.0, 0.0, 0.0)

    /** The transform of a child [n] inside a parent [m]: a point goes through [n] first, then [m]. */
    fun mul(m: DoubleArray, n: DoubleArray) = doubleArrayOf(
        m[0] * n[0] + m[2] * n[1], m[1] * n[0] + m[3] * n[1],
        m[0] * n[2] + m[2] * n[3], m[1] * n[2] + m[3] * n[3],
        m[0] * n[4] + m[2] * n[5] + m[4], m[1] * n[4] + m[3] * n[5] + m[5])

    private val NUMBER = Regex("[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?")

    /** Every number in [text], with or without separators between them ("0-1004.36" is two). */
    fun numbers(text: String?): List<Double> = NUMBER.findAll(text ?: "").mapNotNull { it.value.toDoubleOrNull() }.toList()

    fun parse(text: String?): DoubleArray {
        var out = IDENTITY
        if (text.isNullOrBlank()) return out
        for (m in Regex("([a-zA-Z]+)\\s*\\(([^)]*)\\)").findAll(text)) {
            // numbers need no separator when a sign starts the next one: translate(0-1004.36), matrix(-1 0 0 1 839.14-40)
            val a = numbers(m.groupValues[2])
            val t = when (m.groupValues[1]) {
                "matrix" -> if (a.size == 6) a.toDoubleArray() else return IDENTITY
                "translate" -> doubleArrayOf(1.0, 0.0, 0.0, 1.0, a.getOrNull(0) ?: 0.0, a.getOrNull(1) ?: 0.0)
                "scale" -> doubleArrayOf(a.getOrNull(0) ?: 1.0, 0.0, 0.0, a.getOrNull(1) ?: a.getOrNull(0) ?: 1.0, 0.0, 0.0)
                "rotate" -> {
                    val r = (a.getOrNull(0) ?: 0.0) * PI / 180
                    val rot = doubleArrayOf(cos(r), sin(r), -sin(r), cos(r), 0.0, 0.0)
                    if (a.size >= 3) mul(mul(doubleArrayOf(1.0, 0.0, 0.0, 1.0, a[1], a[2]), rot), doubleArrayOf(1.0, 0.0, 0.0, 1.0, -a[1], -a[2])) else rot
                }
                "skewX" -> doubleArrayOf(1.0, 0.0, tan((a.getOrNull(0) ?: 0.0) * PI / 180), 1.0, 0.0, 0.0)
                "skewY" -> doubleArrayOf(1.0, tan((a.getOrNull(0) ?: 0.0) * PI / 180), 0.0, 1.0, 0.0, 0.0)
                else -> IDENTITY
            }
            out = mul(out, t)
        }
        return out
    }
}

/** The little CSS an icon's `<style>` and `style=""` use: `a:b;c:d` lists and `sel, sel { ... }` rules with simple selectors. */
object SvgCss {
    class Rule(val selectors: List<String>, val props: Map<String, String>)

    fun declarations(text: String?): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (d in (text ?: "").split(';')) {
            val i = d.indexOf(':')
            if (i > 0) out[d.substring(0, i).trim().lowercase()] = d.substring(i + 1).replace("!important", "").trim()
        }
        return out
    }

    fun rules(css: String): List<Rule> {
        val out = ArrayList<Rule>()
        val clean = css.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "")
        for (m in Regex("([^{}]+)\\{([^{}]*)\\}").findAll(clean)) {
            val sels = m.groupValues[1].split(',').map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("@") }
            if (sels.isNotEmpty()) out.add(Rule(sels, declarations(m.groupValues[2])))
        }
        return out
    }

    /** Whether the simple selector [sel] (`tag`, `.class`, `#id`, `tag.class`, `*`) matches an element. */
    fun matches(sel: String, tag: String, id: String?, classes: List<String>): Boolean {
        val m = Regex("^([A-Za-z0-9_-]*)(?:#([A-Za-z0-9_-]+))?((?:\\.[A-Za-z0-9_-]+)*)$").find(sel.replace("*", "")) ?: return false
        if (m.groupValues[1].isNotEmpty() && m.groupValues[1] != tag) return false
        if (m.groupValues[2].isNotEmpty() && m.groupValues[2] != id) return false
        val cl = m.groupValues[3].split('.').filter { it.isNotEmpty() }
        return cl.all { it in classes }
    }
}

/** An XPM (X PixMap, version 3) image, still found as an icon in `/usr/share/pixmaps`. */
object Xpm {
    class Image(val width: Int, val height: Int, val argb: IntArray)

    private const val MAX_SIDE = 1024

    /** The double-quoted strings of [t] (backslash escapes kept), by a loop: a regex recurses per character and overflows on 1 MB. */
    fun quoted(t: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (true) {
            val a = t.indexOf('"', i)
            if (a < 0) break
            var j = a + 1
            while (j < t.length && t[j] != '"') j += if (t[j] == '\\') 2 else 1
            if (j >= t.length) break
            out.add(t.substring(a + 1, j))
            i = j + 1
        }
        return out
    }

    fun decode(bytes: ByteArray): Image? {
        val text = String(bytes, Charsets.ISO_8859_1)
        val lines = quoted(text)
        if (lines.isEmpty()) return null
        val head = lines[0].trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
        if (head.size < 4) return null
        val (w, h, n, cpp) = head
        if (w !in 1..MAX_SIDE || h !in 1..MAX_SIDE || n !in 1..4096 || cpp !in 1..4 || lines.size < 1 + n + h) return null
        val colors = HashMap<String, Int>()
        for (i in 1..n) {
            val l = lines[i]
            if (l.length < cpp) return null
            val key = l.substring(0, cpp)
            val toks = l.substring(cpp).trim().split(Regex("\\s+"))
            var value: Int? = null
            var j = 0
            while (j + 1 < toks.size) {
                val k = toks[j]
                if (k == "c" || (k == "g" && value == null)) {
                    val v = toks[j + 1]
                    value = if (v.equals("none", true)) 0 else parseColor(v) ?: value
                    if (k == "c") break
                }
                j += 2
            }
            colors[key] = value ?: 0
        }
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val row = lines[1 + n + y]
            if (row.length < w * cpp) return null
            for (x in 0 until w) px[y * w + x] = colors[row.substring(x * cpp, (x + 1) * cpp)] ?: 0
        }
        return Image(w, h, px)
    }

    private fun parseColor(v: String): Int? {
        if (v.startsWith("#")) {
            val h = v.substring(1)
            val per = h.length / 3
            if (h.length % 3 != 0 || per !in 1..4 || !h.all { it in "0123456789abcdefABCDEF" }) return null
            fun ch(i: Int): Int { val s = h.substring(i * per, (i + 1) * per); return if (per == 1) s.toInt(16) * 17 else s.substring(0, 2).toInt(16) }
            return (0xFF shl 24) or (ch(0) shl 16) or (ch(1) shl 8) or ch(2)
        }
        return SvgColor.parse(v)
    }
}
