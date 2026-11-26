package app.kestrel.linux.input

/**
 * What each key of the PC keyboard prints and says. Printable keys come from the text the
 * compositor sends for the active layout (`keylabels.rs`: first line `layout <name> level3=<100 or 0>`,
 * then `<code>\t<level 0..3>` lines); the other keys have fixed names. Until the first text arrives a
 * built-in US table labels the keys. Plain Kotlin, so the unit tests use it.
 */
object KeyLabels {
    private class Table(val level3: Int, val keys: Map<Int, List<String>>)

    @Volatile private var table: Table = builtIn()

    /** The code of the AltGr key when the layout has one, else 0. */
    val level3Code: Int get() = table.level3

    /** Takes the compositor's text; null or unreadable text brings back the built-in US table. */
    fun load(text: String?) {
        table = text?.let { parse(it) } ?: builtIn()
    }

    private fun parse(text: String): Table? {
        val lines = text.lineSequence().iterator()
        if (!lines.hasNext()) return null
        val head = lines.next().split(' ')
        if (head.size < 3 || head[0] != "layout") return null
        val l3 = head.firstOrNull { it.startsWith("level3=") }?.removePrefix("level3=")?.toIntOrNull() ?: return null
        val keys = HashMap<Int, List<String>>()
        for (line in lines) {
            val f = line.split('\t')
            val code = f.getOrNull(0)?.toIntOrNull() ?: continue
            keys[code] = List(4) { f.getOrElse(it + 1) { "" } }
        }
        return Table(l3, keys)
    }

    private fun builtIn(): Table {
        val keys = HashMap<Int, List<String>>()
        fun row(first: Int, lower: String, upper: String) {
            lower.forEachIndexed { i, c -> keys[first + i] = listOf(c.toString(), upper[i].toString(), "", "") }
        }
        row(41, "`", "~")
        row(2, "1234567890-=", "!@#$%^&*()_+")
        row(16, "qwertyuiop[]", "QWERTYUIOP{}")
        row(43, "\\", "|")
        row(30, "asdfghjkl;'", "ASDFGHJKL:\"")
        row(44, "zxcvbnm,./", "ZXCVBNM<>?")
        return Table(0, keys)
    }

    private const val SPACE = 57

    private val short = mapOf(
        1 to "Esc", 14 to "⌫", 15 to "Tab", 28 to "Enter", 29 to "Ctrl", 97 to "Ctrl", 42 to "Shift", 54 to "Shift",
        56 to "Alt", 57 to "Space", 58 to "Caps", 99 to "PrtSc", 102 to "Home", 103 to "↑", 104 to "PgUp", 105 to "←",
        106 to "→", 107 to "End", 108 to "↓", 109 to "PgDn", 110 to "Ins", 111 to "Del", 125 to "Super", 126 to "Super", 0 to "Fn",
    )
    private val spoken = mapOf(
        1 to "Escape", 14 to "Backspace", 15 to "Tab", 28 to "Enter", 29 to "Control", 97 to "Right Control", 42 to "Shift",
        54 to "Right Shift", 56 to "Alt", 57 to "Space", 58 to "Caps Lock", 99 to "Print Screen", 102 to "Home",
        103 to "Up", 104 to "Page Up", 105 to "Left", 106 to "Right", 107 to "End", 108 to "Down", 109 to "Page Down",
        110 to "Insert", 111 to "Delete", 125 to "Super", 126 to "Right Super", 0 to "Fn",
    )

    /** F1 to F10 are codes 59 to 68, F11 and F12 are 87 and 88. */
    private fun fNumber(code: Int): Int = when (code) {
        in 59..68 -> code - 58
        87 -> 11
        88 -> 12
        else -> 0
    }

    /** What the key shows. [caps] is Caps Lock; it flips only keys whose two levels are one letter in two cases. */
    fun label(code: Int, shift: Boolean, caps: Boolean, level3: Boolean): String {
        if (code == 100 && table.level3 != 100) return "Alt"
        if (code == 100) return "AltGr"
        fNumber(code).let { if (it != 0) return "F$it" }
        if (code == SPACE) return short.getValue(SPACE)
        val levels = table.keys[code]
        if (levels != null) {
            val want = (if (level3) 2 else 0) + (if (shift) 1 else 0)
            var s = levels[want]
            if (s.isEmpty() && shift) s = levels[want - 1]
            if (s.isEmpty() && level3) s = levels[want - 2]
            if (s.isEmpty()) s = levels[0]
            if (caps && !level3 && isCasePair(levels[0], levels[1])) {
                s = if (shift) levels[0] else levels[1]
            }
            if (s.isNotEmpty()) return s
        }
        return short[code] ?: ""
    }

    private fun isCasePair(a: String, b: String) =
        a.isNotEmpty() && a != b && a.lowercase() == a && a.uppercase() == b

    /** The name a screen reader says. */
    fun spoken(code: Int): String {
        if (code == 100) return if (table.level3 == 100) "AltGr" else "Right Alt"
        fNumber(code).let { if (it != 0) return "F$it" }
        spoken[code]?.let { return it }
        return label(code, shift = false, caps = false, level3 = false)
    }
}
