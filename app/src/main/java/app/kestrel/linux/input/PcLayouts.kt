package app.kestrel.linux.input

import kotlin.math.max

/** What a key does: [KEY] is a plain key, [MODIFIER] is sticky, [FN] is the keyboard's own Fn layer key, [SPACER] draws nothing. */
enum class Role { KEY, MODIFIER, FN, SPACER }

/** The key the Fn layer gives: [code], sent as Left Shift plus [code] when [shift]. */
data class Fn(val code: Int, val shift: Boolean = false)

/** A key of the PC keyboard: an evdev [code], its width in row units ([weight]) and its Fn-layer key. */
data class PcKey(val code: Int, val weight: Float = 1f, val role: Role = Role.KEY, val fn: Fn? = null)

enum class Anchor { FULL, LEFT, RIGHT }

/** Rows drawn together: the whole width ([Anchor.FULL]) or one half ([Anchor.LEFT], [Anchor.RIGHT]). */
class Block(val anchor: Anchor, val rows: List<List<PcKey>>)

class PcLayout(val id: String, val blocks: List<Block>) {
    val rowCount get() = blocks.first().rows.size
    /** The tablet layouts have a function row, drawn lower and tighter. */
    val tablet get() = id.startsWith("tablet")
}

/** The layouts. */
object PcLayouts {
    /** The display's smallest side in dp: a small per-app window on a tablet is still a tablet (its own configuration says otherwise). */
    fun displaySmallestDp(ctx: android.content.Context): Int {
        val b = ctx.getSystemService(android.view.WindowManager::class.java).maximumWindowMetrics.bounds
        return Math.round(minOf(b.width(), b.height()) / ctx.resources.displayMetrics.density)
    }

    /** The display is a tablet (smallest side 600 dp or more): the Settings split switch and the controller use this one test. */
    fun isTablet(ctx: android.content.Context): Boolean = displaySmallestDp(ctx) >= 600

    const val ESC = 1; const val BACKSPACE = 14; const val TAB = 15; const val ENTER = 28; const val CTRL = 29
    const val SHIFT = 42; const val RSHIFT = 54; const val ALT = 56; const val SPACE = 57; const val CAPS = 58
    const val RCTRL = 97; const val PRTSC = 99; const val ALTGR = 100; const val HOME = 102; const val UP = 103
    const val PGUP = 104; const val LEFT = 105; const val RIGHT = 106; const val END = 107; const val DOWN = 108
    const val PGDN = 109; const val INS = 110; const val DEL = 111; const val SUPER = 125
    private const val F11 = 87; private const val F12 = 88
    private const val BACKSLASH = 43; private const val GRAVE = 41; private const val EQUAL = 13
    private const val MINUS = 12; private const val SLASH = 53; private const val COMMA = 51; private const val PERIOD = 52

    // evdev codes of the letter rows and the digits
    private const val QROW = "qwertyuiop"; private const val AROW = "asdfghjkl"; private const val ZROW = "zxcvbnm"
    private fun letter(c: Char): Int = when (c) {
        in QROW -> 16 + QROW.indexOf(c)
        in AROW -> 30 + AROW.indexOf(c)
        else -> 44 + ZROW.indexOf(c)
    }

    private fun k(code: Int, w: Float = 1f, fn: Fn? = null) = PcKey(code, w, Role.KEY, fn)
    private fun m(code: Int, w: Float = 1f, fn: Fn? = null) = PcKey(code, w, Role.MODIFIER, fn)
    private fun g(w: Float) = PcKey(0, w, Role.SPACER)
    private val fnKey = PcKey(0, 1f, Role.FN)
    private fun fnKey(w: Float) = PcKey(0, w, Role.FN)
    private fun fk(code: Int, shift: Boolean = false) = Fn(code, shift)
    private fun letters(s: String, fns: List<Fn?> = emptyList()) = s.mapIndexed { i, c -> k(letter(c), 1f, fns.getOrNull(i)) }
    private fun digit(d: Int) = if (d == 0) 11 else d + 1
    private fun digits(range: IntRange, fns: List<Fn?> = emptyList()) = range.mapIndexed { i, d -> k(digit(d), 1f, fns.getOrNull(i)) }
    private fun fkeys(vararg n: Int) = n.map { if (it <= 10) 58 + it else if (it == 11) F11 else F12 }

    // Fn layers of the phone, left to right
    private val digitsFn = fkeys(1, 2, 3, 4, 5, 6, 7, 8, 9, 10).map { fk(it) }
    private val qFn = listOf(fk(F11), fk(F12), fk(GRAVE), fk(EQUAL), fk(26), fk(27), fk(26, true), fk(27, true), fk(BACKSLASH, true), fk(GRAVE, true))
    private val aFn = listOf(fk(39), fk(39, true), fk(40), fk(40, true), fk(COMMA, true), fk(PERIOD, true), fk(SLASH, true), fk(2, true), fk(3, true))
    private val zFn = listOf(fk(4, true), fk(5, true), fk(6, true), fk(7, true), fk(8, true), fk(9, true), fk(EQUAL, true))

    private fun tabletRows(split: Boolean, nav: Boolean): List<List<PcKey>> {
        val arrows = listOf(k(LEFT, 1f, fk(HOME)), k(DOWN, 1f, fk(PGDN)), k(RIGHT, 1f, fk(END)))
        val up = k(UP, 1f, fk(PGUP))
        val f = (1..12).map { k(fkeys(it)[0]) }
        val r1 = listOf(k(ESC)) + f + listOf(k(PRTSC), k(INS), k(DEL))
        val r2 = listOf(k(GRAVE)) + digits(1..10) + listOf(k(MINUS), k(EQUAL), k(BACKSPACE, 2f))
        val r3 = listOf(k(TAB, 1.5f)) + letters(QROW) + listOf(k(26), k(27), k(BACKSLASH, 1.5f))
        val r4 = listOf(k(CAPS, 1.75f)) + letters(AROW) + listOf(k(39), k(40), k(ENTER, 2.25f))
        val r5 = listOf(m(SHIFT, 2.25f)) + letters(ZROW) + listOf(k(COMMA), k(PERIOD), k(SLASH), m(RSHIFT, 1.75f), up)
        val r6 = listOf(m(CTRL, 1.25f), fnKey, m(SUPER), m(ALT), k(SPACE, 5.5f), m(ALTGR), m(RCTRL)) + arrows
        val rows = listOf(r1, r2, r3, r4, r5, r6)
        if (!nav) return rows
        val col = listOf(null, HOME, PGUP, PGDN, END, null)
        return rows.mapIndexed { i, r -> r + g(0.25f) + (col[i]?.let { m2 -> k(m2, 1.2f) } ?: g(1.2f)) }
    }

    /** Halves cut after 6 / T / G / B, Space in both, row 1 cut after F7. */
    private fun splitBlocks(): List<Block> {
        val l = listOf(
            listOf(k(ESC)) + (1..7).map { k(fkeys(it)[0]) },
            listOf(k(GRAVE)) + digits(1..6),
            listOf(k(TAB, 1.5f)) + letters("qwert"),
            listOf(k(CAPS, 1.75f)) + letters("asdfg"),
            listOf(m(SHIFT, 2.25f)) + letters("zxcvb"),
            listOf(m(CTRL, 1.25f), fnKey, m(SUPER), m(ALT), k(SPACE, 2.5f)),
        )
        val r = listOf(
            (8..12).map { k(fkeys(it)[0]) } + listOf(k(PRTSC), k(INS), k(DEL)),
            digits(7..10) + listOf(k(MINUS), k(EQUAL), k(BACKSPACE, 2f)),
            letters("yuiop") + listOf(k(26), k(27), k(BACKSLASH, 1.5f)),
            letters("hjkl") + listOf(k(39), k(40), k(ENTER, 2.25f)),
            letters("nm") + listOf(k(COMMA), k(PERIOD), k(SLASH), m(RSHIFT, 1.75f), k(UP, 1f, fk(PGUP))),
            listOf(k(SPACE, 2.5f), m(ALTGR), m(RCTRL), k(LEFT, 1f, fk(HOME)), k(DOWN, 1f, fk(PGDN)), k(RIGHT, 1f, fk(END))),
        )
        return listOf(Block(Anchor.LEFT, l), Block(Anchor.RIGHT, r))
    }

    private fun phoneRows(): List<List<PcKey>> = listOf(
        listOf(k(ESC), k(SLASH, 1f, fk(BACKSLASH)), k(MINUS, 1f, fk(MINUS, true)), k(HOME, 1f, fk(INS)), k(UP), k(END, 1f, fk(DEL)), k(PGUP, 1f, fk(PRTSC))),
        listOf(k(TAB), m(CTRL), m(ALT), k(LEFT), k(DOWN), k(RIGHT), k(PGDN, 1f, fk(SUPER))),
        digits(1..10, digitsFn),
        letters(QROW, qFn),
        listOf(g(0.5f)) + letters(AROW, aFn) + g(0.5f),
        listOf(m(SHIFT, 1.5f, fk(CAPS))) + letters(ZROW, zFn) + k(BACKSPACE, 1.5f),
        listOf(fnKey(1.5f), k(COMMA, 1f, fk(10, true)), k(SPACE, 5f), k(PERIOD, 1f, fk(11, true)), k(ENTER, 1.5f)),
    )

    /** Two halves, five or six units wide; the arrows and the Fn key sit in the right half; /, -, comma and Ins, Del, PrtSc, Super sit on the split Space keys. */
    private fun landBlocks(): List<Block> {
        val l = listOf(
            listOf(k(ESC), k(TAB), m(CTRL), m(ALT), k(SLASH, 1f, fk(BACKSLASH))),
            digits(1..5, digitsFn.take(5)),
            letters("qwert", qFn.take(5)),
            letters("asdfg", aFn.take(5)),
            listOf(m(SHIFT, 1f, fk(CAPS))) + letters("zxcv", zFn.take(4)),
            listOf(k(SPACE, 2.5f, fk(INS)), k(SPACE, 2.5f, fk(DEL))),
        )
        val r = listOf(
            listOf(k(LEFT, 1f, fk(HOME)), k(DOWN, 1f, fk(PGDN)), k(UP, 1f, fk(PGUP)), k(RIGHT, 1f, fk(END)), fnKey),
            digits(6..10, digitsFn.drop(5)),
            letters("yuiop", qFn.drop(5)),
            letters("hjkl", aFn.drop(5)) + k(MINUS, 1f, fk(MINUS, true)) + k(ENTER),
            letters("bnm", zFn.drop(4)) + k(COMMA, 1f, fk(10, true)) + k(PERIOD, 1f, fk(11, true)) + k(BACKSPACE),
            listOf(k(SPACE, 2.5f, fk(PRTSC)), k(SPACE, 2.5f, fk(SUPER))),
        )
        return listOf(Block(Anchor.LEFT, l), Block(Anchor.RIGHT, r))
    }

    val TABLET = PcLayout("tablet", listOf(Block(Anchor.FULL, tabletRows(split = false, nav = false))))
    val TABLET_NAV = PcLayout("tablet_nav", listOf(Block(Anchor.FULL, tabletRows(split = false, nav = true))))
    val TABLET_SPLIT = PcLayout("tablet_split", splitBlocks())
    val PHONE = PcLayout("phone", listOf(Block(Anchor.FULL, phoneRows())))
    val PHONE_LAND = PcLayout(PcKeyboardPolicy.PHONE_LAND_ID, landBlocks())

    /** The narrowest key of phone landscape's six-key rows that is still comfortable. */
    const val MIN_LAND_KEY_DP = 30f

    /** The layout for a window [wDp] by [hDp] on a device whose smallest width is [smallestWidthDp] (the Game layout is the gamepad, not here). */
    fun pick(smallestWidthDp: Int, wDp: Int, hDp: Int, split: Boolean): PcLayout = when {
        smallestWidthDp >= 600 && wDp >= 600 -> when {
            split && wDp >= 900 && wDp > hDp -> TABLET_SPLIT
            wDp >= 960 -> TABLET_NAV
            else -> TABLET
        }
        wDp > hDp && PcGeometry.landKeyDp(wDp) >= MIN_LAND_KEY_DP -> PHONE_LAND
        else -> PHONE
    }
}

/** A key with its rectangle in pixels, relative to the keyboard's top left. */
data class Placed(val key: PcKey, val x: Float, val y: Float, val w: Float, val h: Float)

object PcGeometry {
    private const val PAD = 6f
    private const val GAP = 4f
    /** The tablet layouts' gap between keys, in the function row too. */
    private const val TABLET_GAP = 6f
    private const val HALF = 0.375f
    /** tablet_nav's column (Home, PgUp, PgDn, End) and the room before it, in key units of the Tab row. */
    private const val NAV_COL = 1.2f
    private const val NAV_SPACE = 0.25f
    /** The narrowest tablet key the gaps make room for. */
    private const val MIN_TABLET_KEY = 34.5f

    /** Width in dp of a key in a six-key row of one half of phone landscape in a window [wDp] wide. */
    fun landKeyDp(wDp: Int): Float = (wDp * HALF - PAD - GAP * 5) / 6

    /** A key row's height in dp for the preset [height] (`s`, `m` or `l`; anything else is Medium). */
    fun rowDp(layout: PcLayout, height: String): Float {
        val i = when (height) { "s" -> 0; "l" -> 2; else -> 1 }
        // the tablet layouts' keys are 50 dp, the function row too
        return (if (layout.tablet) floatArrayOf(42f, 50f, 58f) else floatArrayOf(38f, 44f, 50f))[i]
    }

    private fun gapDp(layout: PcLayout) = if (layout.tablet) TABLET_GAP else GAP

    /** What the keys take in dp besides their rows: the padding above and below and the gaps between rows. */
    fun fixedDp(layout: PcLayout): Float = PAD * 2 + gapDp(layout) * (layout.rowCount - 1)

    /** The keys' height in dp with rows [rowDp] tall. */
    fun heightDp(layout: PcLayout, rowDp: Float): Float = fixedDp(layout) + rowDp * layout.rowCount

    fun height(layout: PcLayout, density: Float, height: String): Int = heightForRow(layout, density, rowDp(layout, height))

    /** The keys' height in pixels with rows [rowDp] tall (a dragged height). */
    fun heightForRow(layout: PcLayout, density: Float, rowDp: Float): Int = Math.round(heightDp(layout, rowDp) * density)

    /** Every key but the spacers, with its rectangle, in a keyboard [wPx] wide. */
    fun rects(layout: PcLayout, wPx: Int, density: Float, height: String): List<Placed> = rectsForRow(layout, wPx, density, rowDp(layout, height))

    /** [rects] with rows [rowDp] tall: every row scales, the padding and gaps stay. */
    fun rectsForRow(layout: PcLayout, wPx: Int, density: Float, rowDp: Float): List<Placed> {
        val out = ArrayList<Placed>()
        val pad = PAD * density
        val gap = gapDp(layout) * density
        val h = rowDp * density
        // tablet_nav: the column is laid out on its own, so every row's main keys end at the same x
        val nav = layout.id == "tablet_nav"
        for (b in layout.blocks) {
            val bw = if (b.anchor == Anchor.FULL) wPx - 2 * pad else wPx * HALF - pad
            val x0 = if (b.anchor == Anchor.RIGHT) wPx - pad - bw else pad
            var mainW = bw
            var colW = 0f
            if (nav) {
                val ref = b.rows[2]
                val unit = (bw - gap * (ref.size - 1)) / ref.sumOf { it.weight.toDouble() }.toFloat()
                colW = NAV_COL * unit
                mainW = bw - colW - NAV_SPACE * unit - 2 * gap
            }
            var y = pad
            for (full in b.rows) {
                val row = if (nav) full.dropLast(2) else full
                val units = row.sumOf { it.weight.toDouble() }.toFloat()
                // a narrow tablet window: the gaps shrink (to 2 dp at least) before a key gets narrower than MIN_TABLET_KEY
                var g = gap
                if (layout.tablet && (mainW - g * (row.size - 1)) / units < MIN_TABLET_KEY * density) {
                    g = ((mainW - MIN_TABLET_KEY * density * units) / (row.size - 1)).coerceIn(2 * density, gap)
                }
                val unit = (mainW - g * (row.size - 1)) / units
                val end = x0 + mainW
                var x = x0
                for ((i, key) in row.withIndex()) {
                    // the last key ends exactly at the row's end, so every row is flush
                    val w = if (i == row.size - 1) end - x else unit * key.weight
                    if (key.role != Role.SPACER) out += Placed(key, x, y, w, h)
                    x += w + g
                }
                if (nav) full.last().takeIf { it.role != Role.SPACER }?.let { out += Placed(it, x0 + bw - colW, y, colW, h) }
                y += h + gap
            }
        }
        return out
    }

    /**
     * The key under ([x], [y]). [exact]: only inside the drawn shape; else the nearest key, so a
     * finger between two keys still presses one (within [reach] px of it when given).
     */
    fun hit(placed: List<Placed>, x: Float, y: Float, exact: Boolean, reach: Float = Float.MAX_VALUE): Placed? {
        var best: Placed? = null
        var bestD = Float.MAX_VALUE
        for (p in placed) {
            val dx = max(max(p.x - x, x - (p.x + p.w)), 0f)
            val dy = max(max(p.y - y, y - (p.y + p.h)), 0f)
            val d = dx * dx + dy * dy
            if (d == 0f) return p
            if (d < bestD) { bestD = d; best = p }
        }
        return if (exact || best == null || bestD > reach * reach) null else best
    }
}

/**
 * The resize handle's numbers, pure. A height is saved per orientation as text: a preset (`s`, `m`, `l`) or a custom key-row
 * height in dp (`"47.5"`). Limits are in key-row dp of the current layout: Small at least; at most the larger of Large and the
 * height that makes the whole keyboard (strip and keys) [MAX_SHARE] of the window, so a drag reaches whatever Settings can;
 * then, unless the keys are drawn over the picture, never so tall that less than [MIN_PICTURE_DP] is left above it. Where the
 * window is too short for that, Small wins. */
object PcResize {
    const val MAX_SHARE = 0.5f
    const val MIN_PICTURE_DP = 160f
    val PRESETS = listOf("s", "m", "l")
    /** A custom height this close to a preset's row (dp) is saved as that preset. */
    private const val SAME_DP = 0.5f

    /** The prefs key of the height for a window in landscape ([landscape]) or portrait. */
    fun key(landscape: Boolean): String = if (landscape) PcPrefs.HEIGHT_L else PcPrefs.HEIGHT_P

    fun isPreset(v: String?): Boolean = v in PRESETS

    /** A saved custom row height in dp, or null for a preset, nothing or bad text. */
    fun custom(v: String?): Float? = if (v == null || isPreset(v)) null else v.toFloatOrNull()?.takeIf { it.isFinite() && it > 0f }

    /** What an orientation's saved [v] means: its own text when valid, else the global preset [global] (older saves have only it). */
    fun effective(v: String?, global: String?): String = when {
        isPreset(v) || custom(v) != null -> v!!
        isPreset(global) -> global!!
        else -> PcPrefs.DEFAULT_HEIGHT
    }

    /** Key-row dp of the [layout] for the effective saved text [v] (unclamped). */
    fun rowDp(layout: PcLayout, v: String): Float = custom(v) ?: PcGeometry.rowDp(layout, v)

    /** The row height in dp that makes the whole keyboard (a strip [stripDp] tall and the keys) [totalDp] tall. */
    fun rowForTotal(layout: PcLayout, totalDp: Float, stripDp: Float): Float = (totalDp - stripDp - PcGeometry.fixedDp(layout)) / layout.rowCount

    /**
     * The row-dp range for [layout] in a window [windowHDp] tall with a strip [stripDp] tall above the keys. [overPicture]: the
     * keys are drawn over the picture (phone landscape), which keeps its size, so the [MIN_PICTURE_DP] rule does not apply.
     */
    fun limits(layout: PcLayout, windowHDp: Float, stripDp: Float, overPicture: Boolean = false): ClosedFloatingPointRange<Float> {
        val min = PcGeometry.rowDp(layout, "s")
        val half = rowForTotal(layout, windowHDp * MAX_SHARE, stripDp)
        val picture = if (overPicture) Float.MAX_VALUE else rowForTotal(layout, windowHDp - MIN_PICTURE_DP, stripDp)
        val max = minOf(maxOf(PcGeometry.rowDp(layout, "l"), half), picture)
        return min..maxOf(min, max)
    }

    /** [rowDp] within [range]. */
    fun clamp(rowDp: Float, range: ClosedFloatingPointRange<Float>): Float = rowDp.coerceIn(range.start, range.endInclusive)

    /** The text to save for a dragged row height: a preset's letter when it is (within half a dp) that preset's, else the dp. */
    fun toSaved(layout: PcLayout, rowDp: Float): String {
        for (p in PRESETS) if (Math.abs(PcGeometry.rowDp(layout, p) - rowDp) < SAME_DP) return p
        return String.format(java.util.Locale.ROOT, "%.1f", rowDp)
    }

    /** Settings' Small / Medium / Large index: the preset both orientations have, or -1 (none selected) when either is custom or they differ. */
    fun settingsIndex(portrait: String?, landscape: String?, global: String?): Int {
        val p = effective(portrait, global)
        val l = effective(landscape, global)
        return if (p == l && isPreset(p)) PRESETS.indexOf(p) else -1
    }

    /**
     * TalkBack's step from [rowDp] taller ([up]) or shorter: to the next preset's row height that lies within [range], or the
     * range's end when no preset is left that way. Null at the end already.
     */
    fun step(layout: PcLayout, rowDp: Float, up: Boolean, range: ClosedFloatingPointRange<Float>): Float? {
        val stops = (PRESETS.map { PcGeometry.rowDp(layout, it) }.filter { it in range } + range.start + range.endInclusive).distinct().sorted()
        return if (up) stops.firstOrNull { it > rowDp + SAME_DP } else stops.lastOrNull { it < rowDp - SAME_DP }
    }

    /** The row height after the handle moved [dyDp] (down positive) from a drag that started at [startRowDp]: the top edge follows the finger. */
    fun dragged(layout: PcLayout, startRowDp: Float, dyDp: Float): Float = startRowDp - dyDp / layout.rowCount
}
