package app.kestrel.linux.window

/**
 * Checks on a guest's SVG before any renderer sees it (no Android classes, so JVM tests cover it): no DOCTYPE or
 * ENTITY in any encoding, bounded depth and element count, and no `<use>` chain that draws more than [MAX_VISITS] nodes.
 */
object SvgGuard {
    const val MAX_ELEMENTS = 20000
    const val MAX_DEPTH = 40
    /** Nodes one drawing may visit, `<use>` copies included. */
    const val MAX_VISITS = 50000

    /** The SVG text when [raw] is safe to hand to a renderer, else null. */
    fun check(raw: ByteArray): String? {
        val text = decode(raw) ?: return null
        if (text.contains("<!DOCTYPE", true) || text.contains("<!ENTITY", true)) return null
        return if (scan(text)) text else null
    }

    /** BOM-aware text of [b]; null for encodings we do not read (UTF-32, declared legacy code pages). */
    fun decode(b: ByteArray): String? {
        fun u(i: Int) = if (i < b.size) b[i].toInt() and 0xFF else -1
        val cs = when {
            u(0) == 0xEF && u(1) == 0xBB && u(2) == 0xBF -> return String(b, 3, b.size - 3, Charsets.UTF_8)
            u(0) == 0xFF && u(1) == 0xFE && u(2) == 0 && u(3) == 0 -> return null
            u(0) == 0 && u(1) == 0 && u(2) == 0xFE && u(3) == 0xFF -> return null
            u(0) == 0xFF && u(1) == 0xFE -> return String(b, 2, b.size - 2, Charsets.UTF_16LE)
            u(0) == 0xFE && u(1) == 0xFF -> return String(b, 2, b.size - 2, Charsets.UTF_16BE)
            // no BOM: a `<` with a NUL beside it is UTF-16, two NULs UTF-32
            u(0) == 0x3C && u(1) == 0 && u(2) == 0 -> return null
            u(0) == 0 && u(1) == 0 -> return null
            u(0) == 0x3C && u(1) == 0 -> Charsets.UTF_16LE
            u(0) == 0 && u(1) == 0x3C -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        val text = String(b, cs)
        // a declared code page (EBCDIC and the like) could spell DOCTYPE in bytes we did not look at
        val enc = Regex("^\\s*<\\?xml[^>]*encoding\\s*=\\s*[\"']([^\"']*)[\"']").find(text.take(300))?.groupValues?.get(1)?.lowercase()
        if (enc != null && enc !in setOf("utf-8", "utf8", "us-ascii", "ascii", "iso-8859-1", "latin1", "utf-16", "utf-16le", "utf-16be")) return null
        return text
    }

    private class N(val id: String?, val href: String?) { val kids = ArrayList<N>(); var size = -1L; var busy = false }

    /** A tag-level walk of [t]: depth, element count and `<use>` expansion within the limits. */
    fun scan(t: String): Boolean {
        val root = N(null, null)
        val stack = ArrayList<N>().also { it.add(root) }
        val ids = HashMap<String, N>()
        val uses = ArrayList<N>()
        var count = 0
        var i = 0
        while (true) {
            i = t.indexOf('<', i)
            if (i < 0) break
            when {
                t.startsWith("<!--", i) -> { val e = t.indexOf("-->", i + 4); if (e < 0) return false; i = e + 3 }
                t.startsWith("<![CDATA[", i) -> { val e = t.indexOf("]]>", i + 9); if (e < 0) return false; i = e + 3 }
                t.startsWith("<?", i) -> { val e = t.indexOf("?>", i + 2); if (e < 0) return false; i = e + 2 }
                t.startsWith("<!", i) -> { val e = t.indexOf('>', i + 2); if (e < 0) return false; i = e + 1 }
                t.startsWith("</", i) -> {
                    val e = t.indexOf('>', i + 2); if (e < 0) return false
                    if (stack.size <= 1) return false
                    stack.removeAt(stack.size - 1)
                    i = e + 1
                }
                else -> {
                    val e = tagEnd(t, i + 1); if (e < 0) return false
                    val selfClosing = t[e - 1] == '/'
                    if (++count > MAX_ELEMENTS) return false
                    val head = t.substring(i + 1, e)
                    val tag = head.takeWhile { !it.isWhitespace() && it != '/' }.substringAfter(':')
                    val n = N(attr(head, "id"), (attr(head, "xlink:href") ?: attr(head, "href"))?.removePrefix("#"))
                    stack.last().kids.add(n)
                    n.id?.let { ids.putIfAbsent(it, n) }
                    if (tag == "use" && n.href != null) uses.add(n)
                    if (!selfClosing) { stack.add(n); if (stack.size - 1 > MAX_DEPTH) return false }
                    i = e + 1
                }
            }
        }
        if (stack.size != 1) return false
        // expanded size of every element, `use` counted as the node it draws; a loop or too many nodes fails
        val target = HashMap<N, N>()
        for (u in uses) ids[u.href]?.let { if (it !== u) target[u] = it }
        fun size(n: N): Long {
            if (n.size >= 0) return n.size
            if (n.busy) return MAX_VISITS + 1L
            n.busy = true
            var s = 1L
            for (k in n.kids) { s += size(k); if (s > MAX_VISITS) break }
            target[n]?.let { if (s <= MAX_VISITS) s += size(it) }
            n.busy = false
            n.size = minOf(s, MAX_VISITS + 1L)
            return n.size
        }
        return size(root) <= MAX_VISITS
    }

    /** Index of the `>` closing the tag that starts at [from], skipping quoted values; -1 when none. */
    private fun tagEnd(t: String, from: Int): Int {
        var q = 0.toChar()
        var j = from
        while (j < t.length) {
            val c = t[j]
            if (q != 0.toChar()) { if (c == q) q = 0.toChar() } else if (c == '"' || c == '\'') q = c else if (c == '>') return j
            j++
        }
        return -1
    }

    private fun attr(head: String, name: String): String? {
        var from = 0
        while (true) {
            val k = head.indexOf(name, from)
            if (k < 0) return null
            from = k + name.length
            if (k > 0 && !head[k - 1].isWhitespace()) continue
            var j = from
            while (j < head.length && head[j].isWhitespace()) j++
            if (j >= head.length || head[j] != '=') continue
            j++
            while (j < head.length && head[j].isWhitespace()) j++
            if (j >= head.length || (head[j] != '"' && head[j] != '\'')) continue
            val e = head.indexOf(head[j], j + 1)
            return if (e < 0) null else head.substring(j + 1, e)
        }
    }
}
