package app.kestrel.linux.input

/**
 * Names for Linux (evdev) key codes, as Settings → Key mappings shows them: the
 * groups of Linux keys a mapping can send, the keys the picker lists for a keyboard that cannot be
 * pressed, and the suggestions. Plain Kotlin, so the unit tests use it.
 */
object KeyNames {
    const val NOTHING = 0
    const val ESC = 1
    const val CTRL = 29
    const val CAPS = 58
    const val ALT_RIGHT = 100
    const val SUPER = 125
    const val LANGUAGE = 122
    // Search 217 and Back 158 are the Linux codes of those keys; unverified on the user's keyboards
    // (neither the Galaxy Book Cover nor the MX Keys Mini has them), so the pick list offers them.
    const val SEARCH = 217
    const val BACK = 158

    class Group(val name: String, val keys: List<Pair<Int, String>>)

    /** The Linux keys step 2 of a mapping offers, by group. */
    val groups: List<Group> = listOf(
        Group("Modifiers", listOf(29 to "Ctrl", 42 to "Shift", 56 to "Alt", 100 to "AltGr", 125 to "Super")),
        Group("Editing", listOf(1 to "Esc", 15 to "Tab", 28 to "Enter", 14 to "Backspace", 111 to "Delete", 110 to "Insert", 58 to "Caps Lock", 127 to "Menu")),
        Group("Moving", listOf(102 to "Home", 107 to "End", 104 to "Page Up", 109 to "Page Down", 105 to "←", 103 to "↑", 108 to "↓", 106 to "→")),
        Group("Function keys", (1..12).map { (if (it <= 10) 58 + it else 76 + it) to "F$it" }),
        Group("Other", listOf(NOTHING to "Nothing")),
    )

    private val targets: Map<Int, String> = groups.flatMap { it.keys }.toMap()

    /** Source keys that differ from their target name (left and right keys, the Windows key). */
    private val sources: Map<Int, String> = buildMap {
        val letters = "ASDFGHJKL"
        put(16, "Q"); put(17, "W"); put(18, "E"); put(19, "R"); put(20, "T"); put(21, "Y"); put(22, "U"); put(23, "I"); put(24, "O"); put(25, "P")
        for ((i, c) in letters.withIndex()) put(30 + i, c.toString())
        put(44, "Z"); put(45, "X"); put(46, "C"); put(47, "V"); put(48, "B"); put(49, "N"); put(50, "M")
        for (i in 1..9) put(1 + i, "$i"); put(11, "0")
        put(12, "-"); put(13, "="); put(26, "["); put(27, "]"); put(39, ";"); put(40, "'"); put(41, "`"); put(43, "\\")
        put(51, ","); put(52, "."); put(53, "/"); put(57, "Space")
        put(29, "Left Ctrl"); put(97, "Right Ctrl"); put(42, "Left Shift"); put(54, "Right Shift")
        put(56, "Left Alt"); put(100, "Right Alt"); put(125, "Super"); put(126, "Right Super")
        put(LANGUAGE, "Language switch"); put(SEARCH, "Search"); put(BACK, "Back")
        put(99, "Print Screen"); put(70, "Scroll Lock"); put(119, "Pause"); put(69, "Num Lock")
        for (i in 13..24) put(183 + (i - 13), "F$i")
    }

    /** The name of a key a person presses (the source side of a mapping). */
    fun source(code: Int): String = sources[code] ?: targets[code]?.takeIf { code != NOTHING } ?: "Key $code"

    /** The name of the key Linux receives instead (the target side). */
    fun target(code: Int): String = targets[code] ?: sources[code] ?: "Key $code"

    /** A short note for a mapping row. */
    fun note(from: Int, to: Int): String = when {
        to == NOTHING -> "The key does nothing in Linux, and Android does not get it either"
        from == CAPS && to == CTRL -> "Caps Lock no longer locks capitals"
        from == ALT_RIGHT && to == SUPER -> "For keyboards without a Windows key"
        from == BACK && to == ESC -> "The keyboard’s Back key only"
        else -> ""
    }

    /** Keys offered in step 1 for a person without a keyboard at hand, or for a key Android keeps. */
    val samples: List<Int> = listOf(CAPS, ALT_RIGHT, BACK, SEARCH, LANGUAGE, 125, 183)

    class Suggestion(val from: Int, val to: Int) { val label get() = "${source(from)} → ${target(to)}" }

    /** The suggested mappings the Key mappings page offers. */
    val suggestions = listOf(
        Suggestion(CAPS, CTRL), Suggestion(ALT_RIGHT, SUPER), Suggestion(LANGUAGE, SUPER),
        Suggestion(SEARCH, SUPER), Suggestion(BACK, ESC),
    )

}
