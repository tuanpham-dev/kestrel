package app.kestrel.linux.input

import java.util.Locale

/**
 * The saved layouts as text: one record per line, fields split by `|`, after a `v2` line. Plain text, not
 * JSON, because `org.json` is a stub in the JVM unit tests and the project takes no new dependency.
 *
 * ```
 * v2
 * current|<docId>
 * layout|<docId>|<nextId>|<name>                      name last, `%`, `|` and line breaks percent-escaped
 * g|<groupId>|<dpad|diamond|row>|<origin or ->|<count>|<h|v>
 * c|<itemId>|<stick|button|look>|<origin or ->|<group or ->|<slot>|<shape>|<key|combo|mouse|pad|none|stick|look>|<codes>|<hold>|<extra>
 * p|<arrangement>|<item or group id>|<x>|<y>|<size or ->|<aspect or ->|<pitch or ->
 * m|<shooter|racing|platform>                         the ready-made layout it was made from (no line: none)
 * ```
 * `g`, `c`, `p` and `m` lines belong to the `layout` line before them.
 */
object PadStore {
    const val PREF = "pc_kbd_pads"
    const val PREF_BAK = "pc_kbd_pads_bak"
    /** Which Linux app opens which layout: a line `<layout id>\t<app id>\t<the app's name>` each. */
    const val PREF_APPS = "pc_kbd_pad_apps"
    const val MAX_LAYOUTS = 20
    const val NAME_MAX = 24
    private const val VERSION = "v2"

    /** The upper bound of a saved size share: a tall look area in portrait is taller than the frame is wide. */
    private const val SIZE_MAX = 4f

    class Loaded(val layouts: List<PadDoc>, val current: String, val foreign: Boolean)

    private val SPEEDS = listOf(0.5f, 1f, 2f)
    private val SHAPE_TAGS = mapOf(
        Shape.CIRCLE to "circle", Shape.RECT to "rect", Shape.PILL to "pill", Shape.SHOULDER_L to "shl", Shape.SHOULDER_R to "shr",
    )
    private val GROUP_TAGS = mapOf(GroupType.DPAD to "dpad", GroupType.DIAMOND to "diamond", GroupType.ROW to "row")
    private val KIND_TAGS = mapOf(Kind.STICK to "stick", Kind.BUTTON to "button", Kind.LOOK to "look")
    private val ORIGIN_OF_GROUP = mapOf(GroupType.DPAD to "dpad", GroupType.DIAMOND to "abxy")

    // --- names

    /** A layout name as typed: trimmed, inner spaces collapsed, cut to [NAME_MAX]; null when nothing is left. */
    fun cleanName(raw: String): String? {
        val s = raw.trim().replace(Regex("\\s+"), " ")
        if (s.isEmpty()) return null
        return s.take(NAME_MAX).trimEnd()
    }

    /** [want] if no name in [existing] equals it (ignoring case), else with " 2", " 3", ... added, the base cut so the result fits [NAME_MAX]. */
    fun uniqueName(want: String, existing: List<String>): String {
        fun clash(n: String) = existing.any { it.equals(n, ignoreCase = true) }
        if (!clash(want)) return want
        var k = 2
        while (true) {
            val suffix = " $k"
            val cand = want.take(NAME_MAX - suffix.length).trimEnd() + suffix
            if (!clash(cand)) return cand
            k++
        }
    }

    private fun esc(s: String) = buildString {
        for (c in s) when (c) {
            '%' -> append("%25"); '|' -> append("%7C"); '\n' -> append("%0A"); '\r' -> append("%0D")
            else -> append(c)
        }
    }

    private fun unesc(s: String): String = Regex("%(25|7C|0A|0D)").replace(s) {
        when (it.groupValues[1]) { "25" -> "%"; "7C" -> "|"; "0A" -> "\n"; else -> "\r" }
    }

    // --- writing

    private fun num(v: Float?) = if (v == null) "-" else String.format(Locale.ROOT, "%.4f", v)

    private fun actionFields(i: PadItem): String {
        val a = i.assign
        return when (i.kind) {
            Kind.STICK -> "stick||held|" + when (a.stickPad) {
                StickPad.LEFT -> "padl"; StickPad.RIGHT -> "padr"; StickPad.NONE -> if (a.stickArrows) "arrows" else "wasd"
            }
            Kind.LOOK -> "look||held|" + speedText(a.lookSpeed)
            Kind.BUTTON -> {
                val (tag, codes) = when (val act = a.action) {
                    is Action.Key -> "key" to listOf(act.code)
                    is Action.Combo -> "combo" to act.codes
                    is Action.Mouse -> "mouse" to listOf(act.button)
                    is Action.Pad -> "pad" to listOf(act.code)
                    null -> "none" to emptyList()
                }
                tag + "|" + codes.joinToString(",") + "|" + a.hold.name.lowercase(Locale.ROOT) + "|"
            }
        }
    }

    private fun speedText(s: Float) = if (s == Math.round(s).toFloat()) Math.round(s).toString() else s.toString()

    fun save(layouts: List<PadDoc>, current: String): String {
        val sb = StringBuilder(VERSION)
        sb.append("\ncurrent|").append(current)
        for (d in layouts) {
            sb.append("\nlayout|").append(d.id).append('|').append(d.nextId).append('|').append(esc(d.name))
            d.made?.let { sb.append("\nm|").append(it.name.lowercase(Locale.ROOT)) }
            for (g in d.groups) {
                sb.append("\ng|").append(g.id).append('|').append(GROUP_TAGS.getValue(g.type)).append('|').append(g.origin ?: "-")
                    .append('|').append(g.count).append('|').append(if (g.vertical) "v" else "h")
            }
            for (i in d.items) {
                sb.append("\nc|").append(i.id).append('|').append(KIND_TAGS.getValue(i.kind)).append('|').append(i.origin ?: "-")
                    .append('|').append(i.group ?: "-").append('|').append(i.slot).append('|').append(SHAPE_TAGS.getValue(i.shape))
                    .append('|').append(actionFields(i))
            }
            for (arr in GamePadLayout.ARRANGEMENTS) {
                val m = d.geom[arr] ?: continue
                for ((id, g) in m) {
                    sb.append("\np|").append(arr).append('|').append(id).append('|').append(num(g.x)).append('|').append(num(g.y))
                        .append('|').append(num(g.size)).append('|').append(num(g.aspect)).append('|').append(num(g.pitch))
                }
            }
        }
        return sb.toString()
    }

    // --- reading

    private class Draft(val id: String, val nextId: Int, val name: String) {
        val groups = ArrayList<PadGroup>()
        val items = ArrayList<PadItem>()
        val geom = ArrayList<List<String>>()
        var made: ReadyMade? = null
    }

    private fun foreignResult() = Loaded(listOf(PadDocs.gamepad("l1", "Gamepad")), "l1", true)

    fun load(text: String?): Loaded {
        if (text.isNullOrBlank()) return Loaded(listOf(PadDocs.gamepad("l1", "Gamepad")), "l1", false)
        val lines = text.lines().map { it.trimEnd('\r') }
        if (lines.first().trim() != VERSION) return foreignResult()
        val (docs, current) = read(lines)
        if (docs.isEmpty()) return Loaded(listOf(PadDocs.gamepad("l1", "Gamepad")), "l1", false)
        return Loaded(docs, current?.takeIf { c -> docs.any { it.id == c } } ?: docs.first().id, false)
    }

    /** The valid layouts in the [lines] of a v2 text (maybe none), and the id its `current` line names. */
    private fun read(lines: List<String>): Pair<List<PadDoc>, String?> {
        var current: String? = null
        val drafts = ArrayList<Draft>()
        var open: Draft? = null // the layout whose lines are being read; null after a bad layout line
        for (line in lines.drop(1)) {
            val f = line.split("|")
            when (f[0]) {
                "current" -> if (f.size == 2) current = f[1]
                "layout" -> {
                    open = null
                    if (f.size < 4) continue
                    val id = f[1]
                    val next = f[2].toIntOrNull()?.takeIf { it >= 1 } ?: continue
                    // the name is last; a stray `|` in a damaged line is kept as part of it
                    val name = cleanName(unesc(f.drop(3).joinToString("|"))) ?: continue
                    if (id.isEmpty() || drafts.any { it.id == id }) continue
                    open = Draft(id, next, name).also { drafts += it }
                }
                "g" -> open?.let { d -> parseGroup(f)?.let { d.groups += it } }
                "c" -> open?.let { d -> parseItem(f)?.let { d.items += it } }
                "p" -> open?.geom?.add(f)
                "m" -> open?.made = ReadyMade.entries.firstOrNull { it.name.lowercase(Locale.ROOT) == f.getOrNull(1) }
            }
        }
        return drafts.take(PadStore.MAX_LAYOUTS).map { build(it) } to current
    }

    private fun parseGroup(f: List<String>): PadGroup? {
        if (f.size != 6) return null
        val id = f[1].takeIf { it.isNotEmpty() } ?: return null
        val type = GROUP_TAGS.entries.firstOrNull { it.value == f[2] }?.key ?: return null
        val origin = f[3].takeIf { it != "-" }
        if (origin != null && origin != ORIGIN_OF_GROUP[type]) return null
        val count = f[4].toIntOrNull() ?: return null
        if (type == GroupType.ROW) { if (count !in 2..6) return null } else if (count != 4) return null
        val vertical = when (f[5]) { "h" -> false; "v" -> true; else -> return null }
        return PadGroup(id, type, origin, count, vertical)
    }

    private fun parseItem(f: List<String>): PadItem? {
        if (f.size != 11) return null
        val id = f[1].takeIf { it.isNotEmpty() } ?: return null
        val kind = KIND_TAGS.entries.firstOrNull { it.value == f[2] }?.key ?: return null
        val origin = f[3].takeIf { it != "-" }
        if (origin != null && GamePadLayout.kindOf(origin) != kind) return null
        val group = f[4].takeIf { it != "-" }
        val slot = f[5].toIntOrNull()?.takeIf { it in 0..5 } ?: return null
        val shape = SHAPE_TAGS.entries.firstOrNull { it.value == f[6] }?.key ?: return null
        val type = f[7]
        val codes = if (f[8].isEmpty()) emptyList() else f[8].split(",").map { it.trim().toIntOrNull() ?: return null }
        val hold = when (f[9]) { "held" -> Hold.HELD; "toggle" -> Hold.TOGGLE; "repeat" -> Hold.REPEAT; else -> return null }
        val assign = when (kind) {
            Kind.STICK -> {
                if (type != "stick" || codes.isNotEmpty() || hold != Hold.HELD) return null
                when (f[10]) {
                    "wasd" -> Assign(); "arrows" -> Assign(stickArrows = true)
                    "padl" -> Assign(stickPad = StickPad.LEFT); "padr" -> Assign(stickPad = StickPad.RIGHT)
                    else -> return null
                }
            }
            Kind.LOOK -> {
                if (type != "look" || codes.isNotEmpty() || hold != Hold.HELD) return null
                Assign(lookSpeed = f[10].toFloatOrNull()?.takeIf { it in SPEEDS } ?: return null)
            }
            Kind.BUTTON -> {
                val action: Action? = when (type) {
                    "key" -> Action.Key(codes.singleOrNull()?.takeIf { it in GamePadStore.PICKABLE } ?: return null)
                    "combo" -> Action.Combo(codes.takeIf { it.size in 2..4 && it.distinct().size == it.size && it.all { c -> c in GamePadStore.PICKABLE } } ?: return null)
                    "mouse" -> Action.Mouse(codes.singleOrNull()?.takeIf { it in 272..274 } ?: return null)
                    "pad" -> Action.Pad(codes.singleOrNull()?.takeIf { it in app.kestrel.linux.pad.PadCode.NAMES } ?: return null)
                    "none" -> if (codes.isEmpty()) null else return null
                    else -> return null
                }
                Assign(action, hold)
            }
        }
        if (group != null && kind != Kind.BUTTON) return null
        return PadItem(id, kind, origin, group, slot, shape, assign)
    }

    // Checks the pieces against each other: a group needs all its members, an item its group, ids are unique, places point at something.
    private fun build(d: Draft): PadDoc {
        val groupIds = HashSet<String>()
        val groups = d.groups.filter { groupIds.add(it.id) }
        val seen = HashSet<String>()
        val items = d.items.filter { seen.add(it.id) && it.id !in groupIds }
        val bad = HashSet<String>()
        for (g in groups) {
            val ms = items.filter { it.group == g.id }
            val countOk = if (g.type == GroupType.ROW) g.count in 2..6 else g.count == 4
            val membersOk = ms.all { m ->
                m.kind == Kind.BUTTON && m.shape == PadDocs.memberShape(g.type) &&
                    when (g.origin) {
                        null -> m.origin == null
                        "dpad" -> m.origin?.startsWith("dpad_") == true && PadDocs.SLOT_OF[m.origin] == m.slot
                        "abxy" -> m.origin in setOf("a", "b", "x", "y") && PadDocs.SLOT_OF[m.origin] == m.slot
                        else -> false
                    }
            }
            if (!countOk || !membersOk || ms.map { it.slot }.sorted() != (0 until g.count).toList()) bad += g.id
        }
        // what a layout may hold is kept in document order: a unit that would pass a limit is dropped whole
        var buttons = 0; var sticks = 0; var looks = 0
        val over = HashSet<String>()
        val counted = HashSet<String>()
        for (it in items) {
            val g = it.group
            if (g != null && (g !in groupIds || g in bad)) continue
            when {
                g != null -> if (counted.add(g)) {
                    val n = items.count { m -> m.group == g }
                    if (buttons + n > PadDocs.MAX_BUTTONS) over += g else buttons += n
                }
                it.kind == Kind.BUTTON -> if (buttons + 1 > PadDocs.MAX_BUTTONS) over += it.id else buttons++
                it.kind == Kind.STICK -> if (sticks + 1 > PadDocs.MAX_STICKS) over += it.id else sticks++
                else -> if (looks + 1 > PadDocs.MAX_LOOK) over += it.id else looks++
            }
        }
        val okGroups = groups.filter { it.id !in bad && it.id !in over }
        val okItems = items.filter { (it.group == null && it.id !in over) || (it.group in groupIds && it.group !in bad && it.group !in over) }
        val geom = LinkedHashMap<String, LinkedHashMap<String, Geom>>()
        val unitIds = okItems.filter { it.group == null }.map { it.id }.toSet() + okGroups.map { it.id }
        for (f in d.geom) {
            if (f.size != 8 || f[1] !in GamePadLayout.ARRANGEMENTS || f[2] !in unitIds) continue
            val x = f[3].toFloatOrNull()?.takeIf { it in 0f..1f } ?: continue
            val y = f[4].toFloatOrNull()?.takeIf { it in 0f..1f } ?: continue
            val size = if (f[5] == "-") null else f[5].toFloatOrNull()?.takeIf { it > 0f && it <= SIZE_MAX } ?: continue
            val aspect = if (f[6] == "-") null else f[6].toFloatOrNull()?.takeIf { it in 0.2f..8f } ?: continue
            val pitch = if (f[7] == "-") null else f[7].toFloatOrNull()?.takeIf { it in 1f..2f } ?: continue
            geom.getOrPut(f[1]) { LinkedHashMap() }[f[2]] = Geom(x, y, size, aspect, pitch)
        }
        // ids made by `add` end in numbers: a damaged next id must not hand one out twice
        val top = (okItems.map { it.id } + okGroups.map { it.id }).mapNotNull { Regex("^[cg](\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 0
        return PadDoc(d.id, d.name, okItems, okGroups, geom, maxOf(d.nextId, top + 1), d.made)
    }

    // --- one layout as a file

    const val FILE_MAX = 256 * 1024
    private const val FILE_EXT = ".kestrel-layout"

    /** The file's name for layout [name]: what no file system takes is left out. */
    fun fileName(name: String): String =
        name.map { if (it in "\\/:*?\"<>|%" || it < ' ') '_' else it }.joinToString("").trim('.', ' ').ifEmpty { "Layout" } + FILE_EXT

    /** [doc] as a file: the saved text with this one layout. The apps it opens with stay here. */
    fun toFile(doc: PadDoc): String = save(listOf(doc.copy(id = "l1")), "l1") + "\n"

    /**
     * The layout in a file's [text] (its first), or null when it is no layout file or nothing in it can be used. The text comes from
     * anywhere: [read] drops what is not valid, and the name keeps no invisible characters.
     */
    fun fromFile(text: String): PadDoc? {
        if (text.length > FILE_MAX) return null
        val lines = text.removePrefix("\uFEFF").lines().map { it.trimEnd('\r') }
        if (lines.first().trim() != VERSION) return null
        val d = read(lines).first.firstOrNull()?.takeIf { it.items.isNotEmpty() } ?: return null
        val name = d.name.filter { !it.isISOControl() && it.category != CharCategory.FORMAT }
        return d.copy(name = cleanName(name) ?: "Layout")
    }

    // --- migration

    /**
     * The saved v1 text (`pc_kbd_pad`) as the first layout "Gamepad": its assignments, its moved places (the centre only: size and
     * aspect stay the frame's defaults, as they were) and its hidden controls removed. A group whose members were moved or hidden is
     * dissolved into single controls. A null or foreign text gives the plain Gamepad layout.
     */
    fun migrate(v1Text: String?): PadDoc {
        var d = PadDocs.gamepad("l1", "Gamepad")
        val old = GamePadStore.load(v1Text)
        if (old.foreign) return d
        for ((id, a) in old.map) d = PadDocs.setAssign(d, id, a)
        val p = old.placement
        val dissolve = d.groups.filter { g ->
            val ids = d.items.filter { it.group == g.id }.map { it.id }
            ids.any { it in p.hidden || p.pos.values.any { m -> m.containsKey(it) } }
        }.map { it.id }.toSet()
        if (dissolve.isNotEmpty()) {
            d = d.copy(
                items = d.items.map { if (it.group in dissolve) it.copy(group = null, shape = if (it.group == "dpad") Shape.RECT else Shape.CIRCLE) else it },
                groups = d.groups.filter { it.id !in dissolve },
            )
        }
        for (id in d.items.map { it.id }) if (id in p.hidden) d = PadDocs.remove(d, id)
        for ((arr, m) in p.pos) for ((id, xy) in m) {
            if (d.items.none { it.id == id && it.group == null }) continue
            d = PadDocs.setGeom(d, arr, id, Geom(xy.first, xy.second))
        }
        return d
    }
}
