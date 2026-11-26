package app.kestrel.linux.input

/** How far the picture slides up so the text cursor stays visible above Android's keyboard. */
object CursorSlide {
    /**
     * The slide, in pixels (0 or more, the picture moves up by it). The cursor ([top], [bottom], in
     * the picture's own pixels) must end [margin] above [visibleBottom] (the bottom of the picture
     * that is not under the keyboard or the key row): nothing slides while it already is, and
     * never so far that the cursor's top leaves the screen. [limit] is the picture's height.
     */
    fun shift(top: Float, bottom: Float, visibleBottom: Float, margin: Float, limit: Float = Float.MAX_VALUE): Float {
        // a cursor below the picture's own end (a window partly off the screen) cannot be shown by sliding
        val need = minOf(bottom, limit) + margin - visibleBottom
        if (need <= 0f) return 0f
        return need.coerceAtMost(top.coerceAtLeast(0f))
    }

    /**
     * Lift mode: the picture slides up by [lift] (what the keyboard and row cover), but never so far that the cursor
     * ([top]) comes closer than [margin] to the top of the screen: it slides back down just enough.
     */
    fun liftShift(lift: Float, top: Float, margin: Float): Float = lift.coerceAtMost((top - margin).coerceAtLeast(0f)).coerceAtLeast(0f)

    /**
     * Lift mode with the cursor known (like Android's adjustPan): only as far as the cursor ([top]..[bottom], in the
     * unlifted picture [viewH] tall) needs to stay [below] above what the keyboard and row cover ([lift]); nothing when it
     * is already clear of them. Never more than [lift], and never so far that the cursor comes closer than [margin] to the top.
     */
    fun liftFor(lift: Float, top: Float, bottom: Float, viewH: Float, margin: Float, below: Float): Float =
        (bottom + below - (viewH - lift)).coerceIn(0f, lift.coerceAtLeast(0f)).coerceAtMost(liftShift(lift, top, margin))

    /**
     * Where the Copy / Paste bubble goes: its top left, for a bubble [w] x [h] at the selection's
     * lift position ([x], [y]) in a view [viewW] wide. All in one coordinate space, the picture's after
     * its current lift: [visibleTop] and [visibleBottom] are where the picture is on screen (the top of
     * the screen, and its bottom less Android's keyboard and the key row). It sits [margin] above the
     * point and is centred on it, below the point when the room above would cross [visibleTop], and
     * always inside the width and between the two limits.
     */
    fun bubble(x: Float, y: Float, w: Float, h: Float, viewW: Float, visibleTop: Float, visibleBottom: Float, margin: Float): Pair<Float, Float> {
        val left = (x - w / 2).coerceAtMost(viewW - w).coerceAtLeast(0f)
        var top = y - margin - h
        if (top < visibleTop) top = y + margin
        // never under the keyboard or the key row, and never above the screen (the top wins if both cannot hold)
        top = top.coerceAtMost(visibleBottom - h).coerceAtLeast(visibleTop)
        return left to top
    }

    /**
     * Where the quick panel goes: its top left, for a panel [w] x [h] centred on ([cx], [cy]), then moved so it lies
     * inside [margin, [viewW] - margin] across and between [visibleTop] + [margin] and [visibleBottom] - [margin] down
     * ([visibleBottom] is the picture's bottom less Android's keyboard and the key row). A view too narrow for the panel and
     * its margins centres it across; one too short puts its top at the top limit.
     */
    fun panel(cx: Float, cy: Float, w: Float, h: Float, viewW: Float, visibleTop: Float, visibleBottom: Float, margin: Float): Pair<Float, Float> {
        val minX = margin
        val maxX = viewW - margin - w
        val left = if (maxX < minX) (viewW - w) / 2 else (cx - w / 2).coerceIn(minX, maxX)
        val minY = visibleTop + margin
        val maxY = visibleBottom - margin - h
        val top = if (maxY < minY) minY else (cy - h / 2).coerceIn(minY, maxY)
        return left to top
    }

    /**
     * How tall the quick panel's cells are in a window with [availDp] of height for the card: [full] when the whole card
     * fits, else shrunk down to [min]; and whether the grid must scroll because even [min] does not fit. A card is [pad]
     * dp of padding each side and three rows of cell plus [gap].
     */
    fun panelCell(availDp: Float, pad: Int, gap: Int, full: Int, min: Int): Pair<Int, Boolean> {
        val cell = (((availDp - 2 * pad) / 3f).toInt() - gap).coerceIn(min, full)
        return cell to (2 * pad + 3 * (cell + gap) > availDp)
    }

    /**
     * The centre of the visible Linux picture: the middle across [viewW] and halfway between [visibleTop] and
     * [visibleBottom] (the picture's bottom less Android's keyboard and the key row, in the picture's lifted coordinates).
     */
    fun centre(viewW: Float, visibleTop: Float, visibleBottom: Float): Pair<Float, Float> = viewW / 2 to (visibleTop + visibleBottom) / 2
}
