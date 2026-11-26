package app.kestrel.linux.desktop

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The Linux system's cursor theme: finds a shape's file in the theme (and the themes it
 * inherits from, then `default`) inside the root filesystem and parses the Xcursor format. No Android
 * classes: pixels stay ARGB ints, the overlay makes bitmaps of them.
 */
class XCursorTheme(private val rootfs: File, private val home: File, theme: String) {
    class Frame(val argb: IntArray, val width: Int, val height: Int, val hotX: Int, val hotY: Int, val delayMs: Int)

    /** The frames of one shape at the nominal size nearest the wanted one (pixels straight, not premultiplied). */
    class Frames(val nominal: Int, val frames: List<Frame>)

    private val dirs: List<File> = themeDirs(theme)

    /** Shapes this theme does not have: looked up once, not at every draw. */
    private val missing = HashSet<String>()

    /** How many shapes were searched for in the files (a missing one counts once). */
    @Volatile internal var lookups = 0

    /** The shape [shape] (a cursor-shape name such as `pointer`), by that name first, then its legacy names; null when the theme has none. */
    fun load(shape: String, wantPx: Int): Frames? {
        synchronized(missing) { if (shape in missing) return null }
        lookups++
        for (name in listOf(shape) + (LEGACY[shape] ?: emptyList())) {
            val f = find(name) ?: continue
            val frames = try { parse(f.readBytes(), wantPx) } catch (_: Exception) { null }
            if (frames != null) return frames
        }
        synchronized(missing) { missing.add(shape) }
        return null
    }

    private fun find(name: String): File? {
        for (d in dirs) {
            val f = inRoot(File(d, name)) ?: continue
            if (f.isFile && f.length() <= MAX_FILE) return f
        }
        return null
    }

    private fun themeDirs(theme: String): List<File> {
        val out = ArrayList<File>()
        val seen = HashSet<String>()
        fun add(name: String, depth: Int) {
            if (depth > MAX_DEPTH || !validName(name) || !seen.add(name)) return
            val bases = listOf(File(home, ".icons/$name"), File(home, ".local/share/icons/$name"), File(rootfs, "usr/share/icons/$name"))
            for (b in bases) {
                val c = inRoot(File(b, "cursors"))
                if (c != null && c.isDirectory) out.add(c)
            }
            for (b in bases) {
                val idx = inRoot(File(b, "index.theme")) ?: continue
                if (!idx.isFile || idx.length() > 64 * 1024) continue
                inherits(idx.readText()).forEach { add(it, depth + 1) }
            }
        }
        add(theme, 0)
        add("default", 1)
        return out
    }

    /**
     * [f] with every symbolic link resolved inside the root: an absolute target is taken relative to
     * the root, a link that leaves it makes null. Paths are walked part by part.
     */
    private fun inRoot(f: File): File? {
        val root = rootfs.canonicalFile
        val abs = f.absoluteFile
        // paths under the home or the root are walked from the root's own start
        // the root is named by its path or by its canonical one (the directories this class returns carry the latter:
        // on Android the files directory is reached through the symbolic link /data/user/0)
        val prefix = listOf(rootfs.absolutePath, root.path).firstOrNull { abs.path == it || abs.path.startsWith("$it/") } ?: return null
        val rel = abs.path.removePrefix(prefix).trimStart('/')
        var cur = root
        var todo = ArrayDeque(rel.split('/').filter { it.isNotEmpty() })
        var links = 0
        while (todo.isNotEmpty()) {
            val part = todo.removeFirst()
            if (part == "." ) continue
            if (part == "..") { if (cur == root) return null; cur = cur.parentFile ?: return null; continue }
            val next = File(cur, part)
            val target = try { java.nio.file.Files.readSymbolicLink(next.toPath()).toString() } catch (_: Exception) { null }
            if (target == null) { cur = next; continue }
            if (++links > 16) return null
            val parts = target.split('/').filter { it.isNotEmpty() }
            if (target.startsWith("/")) cur = root
            todo = ArrayDeque(parts + todo)
        }
        val real = try { cur.canonicalFile } catch (_: Exception) { return null }
        return if (real.path == root.path || real.path.startsWith(root.path + "/")) cur else null
    }

    companion object {
        private const val MAX_FILE = 16L * 1024 * 1024 // Adwaita's animated wait and progress are 4.7 MB
        private const val MAX_IMAGE = 256
        private const val MAX_DEPTH = 4
        private const val MAX_NOMINAL = 512
        private const val MAX_FRAMES = 128
        private const val MAX_PIXELS = 2_000_000L // all frames of a shape together
        private const val MAX_DELAY_MS = 10_000
        /** The largest side of a bitmap the overlay makes from a frame. */
        const val MAX_SCALED_PX = 512
        /** Total pixels of the bitmaps of one shape. */
        const val MAX_SCALED_TOTAL = 4_000_000L

        /** The factor [k] kept so that a [w] x [h] image does not grow past [MAX_SCALED_PX]. */
        fun clampScale(k: Float, w: Int, h: Int): Float = Math.min(k, MAX_SCALED_PX.toFloat() / Math.max(1, Math.max(w, h)))
        private const val MAGIC = 0x72756358 // "Xcur", read little-endian
        private const val IMAGE = 0xfffd0002.toInt()
        private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._ -]{0,63}")

        fun validName(n: String) = NAME.matches(n) && !n.contains("..")

        private fun inherits(index: String): List<String> =
            index.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("Inherits=") }
                ?.substringAfter('=')?.split(',', ';')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()

        /** Shape names and their legacy X names, in the order they are tried. */
        val LEGACY: Map<String, List<String>> = mapOf(
            "default" to listOf("left_ptr"),
            "text" to listOf("xterm", "ibeam"),
            "vertical-text" to listOf("vertical-text", "xterm"),
            "pointer" to listOf("hand2", "hand1"),
            "grab" to listOf("openhand", "hand1"),
            "grabbing" to listOf("closedhand"),
            "move" to listOf("fleur"),
            "wait" to listOf("watch"),
            "progress" to listOf("left_ptr_watch"),
            "crosshair" to listOf("cross"),
            "not-allowed" to listOf("crossed_circle"),
            "help" to listOf("question_arrow"),
            "n-resize" to listOf("top_side"), "s-resize" to listOf("bottom_side"),
            "w-resize" to listOf("left_side"), "e-resize" to listOf("right_side"),
            "nw-resize" to listOf("top_left_corner"), "ne-resize" to listOf("top_right_corner"),
            "sw-resize" to listOf("bottom_left_corner"), "se-resize" to listOf("bottom_right_corner"),
        )

        /**
         * Parses an Xcursor file: the image chunks (type 0xfffd0002) of the nominal size nearest [wantPx], as
         * straight ARGB. Null for a file that is not Xcursor, has no image, or holds an image over 256 x 256.
         */
        fun parse(bytes: ByteArray, wantPx: Int): Frames? {
            if (bytes.size > MAX_FILE) return null
            val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            if (bytes.size < 16 || b.getInt(0) != MAGIC) return null
            val n = b.getInt(12)
            if (n < 0 || n > 4096 || 16L + 12L * n > bytes.size) return null
            class Toc(val size: Int, val pos: Int)
            val images = ArrayList<Toc>()
            for (i in 0 until n) {
                val o = 16 + 12 * i
                // a nominal size of 0 or beyond 512 is not a cursor size: its images are ignored
                if (b.getInt(o) == IMAGE && b.getInt(o + 4) in 1..MAX_NOMINAL) images.add(Toc(b.getInt(o + 4), b.getInt(o + 8)))
            }
            val best = images.minByOrNull { Math.abs(it.size - wantPx) }?.size ?: return null
            val frames = ArrayList<Frame>()
            var pixels = 0L
            for (t in images) {
                if (t.size != best) continue
                // a table with the same image over and over, or thousands of frames: the first ones are used
                if (frames.size >= MAX_FRAMES) break
                val p = t.pos
                if (p < 0 || p.toLong() + 36 > bytes.size) return null
                if (b.getInt(p + 4) != IMAGE || b.getInt(p + 8) != t.size) return null
                val w = b.getInt(p + 16); val h = b.getInt(p + 20)
                if (w <= 0 || h <= 0 || w > MAX_IMAGE || h > MAX_IMAGE) return null
                if (p.toLong() + 36 + 4L * w * h > bytes.size) return null
                if (frames.isNotEmpty() && pixels + w.toLong() * h > MAX_PIXELS) break
                pixels += w.toLong() * h
                val px = IntArray(w * h)
                for (k in px.indices) px[k] = unpremultiply(b.getInt(p + 36 + 4 * k))
                frames.add(Frame(px, w, h, b.getInt(p + 24).coerceIn(0, w - 1), b.getInt(p + 28).coerceIn(0, h - 1), b.getInt(p + 32).coerceIn(0, MAX_DELAY_MS)))
            }
            return if (frames.isEmpty()) null else Frames(best, frames)
        }

        private fun unpremultiply(c: Int): Int {
            val a = c ushr 24
            if (a == 0 || a == 255) return c
            fun ch(v: Int) = minOf(255, (v * 255 + a / 2) / a)
            return (a shl 24) or (ch((c shr 16) and 255) shl 16) or (ch((c shr 8) and 255) shl 8) or ch(c and 255)
        }
    }
}
