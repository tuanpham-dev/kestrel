package app.kestrel.linux.pad

/** The evdev codes of a virtual controller (an Xbox 360 one: every game and Wine know it without a set-up). */
object PadCode {
    const val A = 304; const val B = 305; const val X = 307; const val Y = 308
    const val L1 = 310; const val R1 = 311; const val SELECT = 314; const val START = 315; const val MODE = 316
    const val L3 = 317; const val R3 = 318

    /** Not buttons of the device: L2 and R2 drive the trigger axes, the D-pad codes the hat ([PadState.button] translates them). */
    const val L2 = 312; const val R2 = 313
    const val UP = 544; const val DOWN = 545; const val LEFT = 546; const val RIGHT = 547

    const val ABS_X = 0; const val ABS_Y = 1; const val ABS_Z = 2; const val ABS_RX = 3; const val ABS_RY = 4; const val ABS_RZ = 5
    const val HAT_X = 16; const val HAT_Y = 17

    /** The device's own buttons and axes. */
    val BUTTONS = listOf(A, B, X, Y, L1, R1, SELECT, START, MODE, L3, R3)
    val AXES = listOf(ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ, HAT_X, HAT_Y)

    /** What a control of an on-screen layout can be, with the names shown on it. */
    val NAMES: Map<Int, String> = linkedMapOf(
        A to "A", B to "B", X to "X", Y to "Y",
        L1 to "L1", R1 to "R1", L2 to "L2", R2 to "R2", L3 to "L3", R3 to "R3",
        SELECT to "Select", START to "Start", MODE to "Guide",
        UP to "↑", DOWN to "↓", LEFT to "←", RIGHT to "→",
    )

    fun spoken(code: Int): String = when (code) {
        UP -> "controller D-pad up"; DOWN -> "controller D-pad down"; LEFT -> "controller D-pad left"; RIGHT -> "controller D-pad right"
        else -> "controller ${NAMES[code] ?: "button"}"
    }
}
