package app.kestrel.linux.input

/** What [PcKeyState] needs of the modifier store (a fake in tests): [StickyMods] for window [StickyModsFor.root]. */
interface StickyModsApi {
    fun press(code: Int)
    fun lift(code: Int, now: Long, plain: Boolean)
    fun afterKey()
    fun releaseAll()
    /** The modifier is down in Linux: held by a finger, latched or locked. */
    fun active(code: Int): Boolean
}

/** [StickyMods] for the Linux window [root]. */
class StickyModsFor(private val root: Int) : StickyModsApi {
    override fun press(code: Int) = StickyMods.press(code, root)
    override fun lift(code: Int, now: Long, plain: Boolean) = StickyMods.lift(code, root, now, plain)
    override fun afterKey() = StickyMods.afterKey()
    override fun releaseAll() = StickyMods.releaseFor(root)
    override fun active(code: Int) = StickyMods.state(code) != 0 || StickyMods.down(code)
}

/**
 * What the PC keyboard's touches do: one finger owns the key it landed
 * on until it lifts, a key is down in Linux while its finger is, modifiers are [StickyMods], and Fn
 * is local. [send] carries plain keys (evdev code, down); modifiers go through [mods]. Main thread only.
 */
class PcKeyState(
    private val send: (code: Int, down: Boolean) -> Unit,
    private val mods: StickyModsApi,
    private val clock: () -> Long,
) {
    private class Held(val key: PcKey, val downAt: Long, val kind: Kind) {
        enum class Kind { PLAIN, MOD, FN }
        /** The key sent (resolved at touch), and whether it needs Shift with it. */
        var code = key.code
        var needsShift = false
        /** The synthetic Shift went up while this key was still held. */
        var shiftDropped = false
        /** Another key went down while this one was held. */
        var chorded = false
    }

    private val held = LinkedHashMap<Int, Held>()
    private var synthShift = false
    /** How many held keys sent each code: down on 0 to 1, up on 1 to 0 (two Space keys, End twice). */
    private val sentCount = HashMap<Int, Int>()
    private var fnLatch = 0
    private var fnLatchedAt = 0L
    /** Called when [fnState] changes. */
    var onChange: () -> Unit = {}

    /** 0 off, 1 latched, 2 locked, 3 held */
    val fnState: Int get() = if (held.values.any { it.kind == Held.Kind.FN }) 3 else fnLatch

    fun down(pointer: Int, key: PcKey, now: Long = clock()) {
        if (pointer in held || held.size >= MAX_POINTERS || key.role == Role.SPACER) return
        val before = fnState
        // a second plain key while the first is held: the first used the latches
        if (key.role != Role.FN && key.role != Role.MODIFIER || (key.role == Role.MODIFIER && fnState != 0 && key.fn != null)) {
            if (held.values.any { it.kind == Held.Kind.PLAIN }) {
                mods.afterKey()
                if (fnLatch == 1) fnLatch = 0
            }
        }
        val fnOn = fnState != 0
        held.values.forEach { it.chorded = true }
        val kind = when {
            key.role == Role.FN -> Held.Kind.FN
            key.role == Role.MODIFIER && !(fnOn && key.fn != null) -> Held.Kind.MOD
            else -> Held.Kind.PLAIN
        }
        val h = Held(key, now, kind)
        when (kind) {
            Held.Kind.FN -> {}
            Held.Kind.MOD -> mods.press(key.code)
            Held.Kind.PLAIN -> {
                val f = if (fnOn) key.fn else null
                h.code = f?.code ?: key.code
                if (f != null && f.shift) {
                    // the user's own Shift does it when it is down; else one Shift of ours is shared
                    if (!mods.active(SHIFT) && !mods.active(RSHIFT)) {
                        if (!synthShift) { send(SHIFT, true); synthShift = true }
                        h.needsShift = true
                    }
                } else if (synthShift) {
                    send(SHIFT, false); synthShift = false
                    held.values.filter { it.needsShift }.forEach { it.shiftDropped = true }
                }
                val n = sentCount.getOrDefault(h.code, 0)
                sentCount[h.code] = n + 1
                if (n == 0) send(h.code, true)
            }
        }
        held[pointer] = h
        if (fnState != before) onChange()
    }

    fun up(pointer: Int, now: Long = clock()) {
        val h = held.remove(pointer) ?: return
        val before = fnState
        val plain = h.chorded || now - h.downAt >= HOLD_MS
        when (h.kind) {
            Held.Kind.MOD -> mods.lift(h.key.code, now, plain)
            Held.Kind.FN -> if (!plain) {
                fnLatch = when {
                    fnLatch == 0 -> { fnLatchedAt = now; 1 }
                    fnLatch == 1 && now - fnLatchedAt <= StickyMods.DOUBLE_MS -> 2
                    else -> 0
                }
            }
            Held.Kind.PLAIN -> { release(h); mods.afterKey(); fnLatch = if (fnLatch == 1) 0 else fnLatch }
        }
        if (fnState != before) onChange()
    }

    /** Android cancelled the touch: what the finger held is released, nothing latches. */
    fun cancel(pointer: Int) {
        val h = held.remove(pointer) ?: return
        val before = fnState
        when (h.kind) {
            Held.Kind.MOD -> mods.lift(h.key.code, clock(), plain = true)
            Held.Kind.FN -> {}
            Held.Kind.PLAIN -> release(h)
        }
        if (fnState != before) onChange()
    }

    /**
     * The keyboard hides, shrinks, is laid out again or is replaced: everything is released, no latch or lock stays.
     * [keepFn]: a latched or locked Fn stays (a rotation; Fn is never sent to Linux, so keeping it holds no key).
     */
    fun releaseAll(keepFn: Boolean = false) {
        val before = fnState
        for (p in held.keys.toList().asReversed()) cancel(p)
        mods.releaseAll()
        if (!keepFn) fnLatch = 0
        if (fnState != before) onChange()
    }

    /** The key's up, then its synthetic Shift's when it was the last to need it. */
    private fun release(h: Held) {
        val n = sentCount.getOrDefault(h.code, 0) - 1
        if (n > 0) sentCount[h.code] = n else { sentCount.remove(h.code); send(h.code, false) }
        if (h.needsShift && !h.shiftDropped && synthShift && held.values.none { it.needsShift && !it.shiftDropped }) {
            send(SHIFT, false); synthShift = false
        }
    }

    companion object {
        const val MAX_POINTERS = 10
        const val HOLD_MS = StickyMods.HOLD_MS
        private const val SHIFT = 42
        private const val RSHIFT = 54
    }
}
