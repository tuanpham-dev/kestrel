package app.kestrel.linux.input

import app.kestrel.linux.pad.PadCode

/** What a group is: the D-pad's four buttons, four face buttons, or a row of 2 to 6 keys. */
enum class GroupType { DPAD, DIAMOND, ROW }

/** What the Add picker can add. */
enum class AddKind { BUTTON, STICK, LOOK, DPAD, DIAMOND, ROW }

/**
 * One control of a layout. [origin] is the Gamepad-default id it came from (else null), [group] the id of its [PadGroup] (else null)
 * and [slot] its place there (else 0). [shape] is only meaningful for buttons.
 */
data class PadItem(
    val id: String,
    val kind: Kind,
    val origin: String?,
    val group: String?,
    val slot: Int,
    val shape: Shape,
    val assign: Assign,
)

/** A group of buttons that move and resize as one. [origin] is "dpad" or "abxy" for the defaults, [count] 4 or 2..6 for a row. */
data class PadGroup(
    val id: String,
    val type: GroupType,
    val origin: String?,
    val count: Int,
    val vertical: Boolean,
)

/**
 * A saved place: the centre [x], [y] as fractions of the frame; [size] the height over the frame's shorter side (a group's: of one
 * member), null for the default size of the frame; [aspect] width over height, null for the default (a D-pad or face-button group's: its
 * formation's horizontal over vertical pitch, null for a square one, or with [pitch] null the default places' own); [pitch] (groups only)
 * the horizontal distance between member centres in member sizes, null for the default places' own pitch or the template's.
 */
data class Geom(
    val x: Float,
    val y: Float,
    val size: Float? = null,
    val aspect: Float? = null,
    val pitch: Float? = null,
)

/**
 * A layout as a document: its [items] in document order, its [groups], and the saved places per arrangement
 * ([geom]: arrangement to item id or group id to place). Immutable; every edit makes a new one, which is what Undo keeps.
 */
data class PadDoc(
    val id: String,
    val name: String,
    val items: List<PadItem>,
    val groups: List<PadGroup>,
    val geom: Map<String, Map<String, Geom>>,
    val nextId: Int,
    /** The ready-made layout it was made from (Reset all goes back to it); null for the Gamepad's and the Game controller's defaults. */
    val made: ReadyMade? = null,
)

/** The layouts for a kind of game, played with keys and the mouse. */
enum class ReadyMade { SHOOTER, RACING, PLATFORM }

/** Making and editing [PadDoc]s. Pure. */
object PadDocs {
    const val MAX_BUTTONS = 40
    const val MAX_STICKS = 2
    const val MAX_LOOK = 1

    internal val SLOT_OF = mapOf(
        "dpad_up" to 0, "dpad_left" to 1, "dpad_right" to 2, "dpad_down" to 3,
        "y" to 0, "x" to 1, "b" to 2, "a" to 3,
    )

    /** What a member of a group of [type] looks like: the group templates have no other shape. */
    internal fun memberShape(type: GroupType): Shape = if (type == GroupType.DIAMOND) Shape.CIRCLE else Shape.RECT

    private val SHAPE_OF = mapOf(
        "l1" to Shape.SHOULDER_L, "l2" to Shape.SHOULDER_L, "r1" to Shape.SHOULDER_R, "r2" to Shape.SHOULDER_R,
        "a" to Shape.CIRCLE, "b" to Shape.CIRCLE, "x" to Shape.CIRCLE, "y" to Shape.CIRCLE,
        "select" to Shape.PILL, "start" to Shape.PILL, "combo" to Shape.PILL,
    )

    /** The Gamepad defaults: today's 17 controls with their assignments, the D-pad and the face buttons as groups. */
    fun gamepad(id: String, name: String): PadDoc {
        val items = GamePadLayout.IDS.map { cid ->
            val group = when {
                cid.startsWith("dpad_") -> "dpad"
                cid in setOf("a", "b", "x", "y") -> "abxy"
                else -> null
            }
            PadItem(cid, GamePadLayout.kindOf(cid)!!, cid, group, SLOT_OF[cid] ?: 0, SHAPE_OF[cid] ?: Shape.RECT, GamePadStore.DEFAULTS.getValue(cid))
        }
        val groups = listOf(
            PadGroup("dpad", GroupType.DPAD, "dpad", 4, false),
            PadGroup("abxy", GroupType.DIAMOND, "abxy", 4, false),
        )
        return PadDoc(id, name, items, groups, emptyMap(), 1)
    }

    private val PAD_OF = mapOf(
        "dpad_up" to PadCode.UP, "dpad_left" to PadCode.LEFT, "dpad_right" to PadCode.RIGHT, "dpad_down" to PadCode.DOWN,
        "a" to PadCode.A, "b" to PadCode.B, "x" to PadCode.X, "y" to PadCode.Y,
        "l1" to PadCode.L1, "l2" to PadCode.L2, "l3" to PadCode.L3, "r1" to PadCode.R1, "r2" to PadCode.R2, "r3" to PadCode.R3,
        "select" to PadCode.SELECT, "start" to PadCode.START,
    )

    /** The Game controller layout: a controller's own buttons and its two sticks, for games that know controllers. */
    fun controller(id: String, name: String): PadDoc {
        val d = gamepad(id, name)
        val items = d.items.filter { it.id != "look" && it.id != "combo" } +
            GamePadLayout.EXTRA_IDS.map { PadItem(it, GamePadLayout.kindOf(it)!!, it, null, 0, if (it == "rstick") Shape.RECT else Shape.CIRCLE, Assign()) }
        return d.copy(items = items.map {
            it.copy(assign = when (it.id) {
                "stick" -> Assign(stickPad = StickPad.LEFT)
                "rstick" -> Assign(stickPad = StickPad.RIGHT)
                else -> Assign(Action.Pad(PAD_OF.getValue(it.id)))
            })
        })
    }

    private const val C = 46; private const val E = 18; private const val G = 34; private const val N = 49; private const val R = 19
    private const val V = 47; private const val X = 45; private const val Z = 44; private const val B = 48

    /**
     * A ready-made layout: some of the Gamepad's controls at their places, with the keys most games of the kind start with (the
     * racing one's are SuperTuxKart's, the platform one's SuperTux's).
     */
    fun readyMade(id: String, name: String, made: ReadyMade): PadDoc {
        fun key(c: Int, hold: Hold = Hold.HELD) = Assign(Action.Key(c), hold)
        val arrows = mapOf(
            "stick" to Assign(stickArrows = true),
            "dpad_up" to key(PcLayouts.UP), "dpad_left" to key(PcLayouts.LEFT), "dpad_right" to key(PcLayouts.RIGHT), "dpad_down" to key(PcLayouts.DOWN),
            "start" to key(PcLayouts.ESC),
        )
        val keys = when (made) {
            // fire and aim under the right and left finger, Shift stays on (run) until it is tapped again
            ReadyMade.SHOOTER -> GamePadStore.DEFAULTS - "combo" + mapOf(
                "l1" to key(PcLayouts.SHIFT, Hold.TOGGLE), "l2" to Assign(Action.Mouse(273)), "r1" to key(G),
                "x" to key(E), "y" to key(R),
            )
            ReadyMade.RACING -> arrows + mapOf(
                "a" to key(PcLayouts.UP), "b" to key(PcLayouts.DOWN), "x" to key(PcLayouts.SPACE), "y" to key(N),
                "l1" to key(V), "r1" to key(B), "select" to key(PcLayouts.ENTER),
            )
            ReadyMade.PLATFORM -> arrows + mapOf(
                "a" to key(PcLayouts.SPACE), "b" to key(PcLayouts.CTRL), "x" to key(X), "y" to key(Z),
                "l1" to key(PcLayouts.SHIFT), "r1" to key(C), "select" to key(PcLayouts.ENTER),
            )
        }
        val d = gamepad(id, name)
        return d.copy(items = d.items.filter { it.id in keys }.map { it.copy(assign = keys.getValue(it.id)) }, made = made)
    }

    /** [doc] sends to the virtual controller. */
    fun usesPad(doc: PadDoc) = doc.items.any { it.assign.usesPad }

    // the defaults [doc] was made from: a ready-made one's, else the Game controller's while any of its controls is a controller's
    private fun defaultsOf(doc: PadDoc) = if (doc.made != null) readyMade(doc.id, doc.name, doc.made) else if (usesPad(doc)) controller(doc.id, doc.name) else gamepad(doc.id, doc.name)

    fun blank(id: String, name: String): PadDoc = PadDoc(id, name, emptyList(), emptyList(), emptyMap(), 1)

    /** Null when [what] can be added, else the reason to show ([rowCount] is the key row's count, 2..6). */
    fun canAdd(doc: PadDoc, what: AddKind, rowCount: Int = 0): String? {
        val buttons = doc.items.count { it.kind == Kind.BUTTON }
        val tooMany = "$MAX_BUTTONS buttons is the most a layout holds"
        return when (what) {
            AddKind.BUTTON -> if (buttons + 1 > MAX_BUTTONS) tooMany else null
            AddKind.DPAD, AddKind.DIAMOND -> if (buttons + 4 > MAX_BUTTONS) tooMany else null
            AddKind.ROW -> when {
                rowCount !in 2..6 -> "A key row holds 2 to 6 keys"
                buttons + rowCount > MAX_BUTTONS -> tooMany
                else -> null
            }
            AddKind.STICK -> if (doc.items.count { it.kind == Kind.STICK } >= MAX_STICKS) "A layout holds two sticks" else null
            AddKind.LOOK -> if (doc.items.count { it.kind == Kind.LOOK } >= MAX_LOOK) "Already in this layout" else null
        }
    }

    /**
     * [doc] with [what] added, and the new item's or group's id (`c<n>`, `g<n>`; members `g<n>_<slot>`), with the default starting
     * assignments. No place is set here. When [canAdd] refuses, [doc] comes back unchanged with an empty id.
     */
    fun add(doc: PadDoc, what: AddKind, rowCount: Int = 0, vertical: Boolean = false): Pair<PadDoc, String> {
        if (canAdd(doc, what, rowCount) != null) return doc to ""
        val n = doc.nextId
        val next = doc.copy(nextId = n + 1)
        fun single(kind: Kind, shape: Shape, a: Assign): Pair<PadDoc, String> {
            val id = "c$n"
            return next.copy(items = doc.items + PadItem(id, kind, null, null, 0, shape, a)) to id
        }
        fun group(type: GroupType, count: Int, vert: Boolean, shape: Shape, assign: (Int) -> Assign): Pair<PadDoc, String> {
            val gid = "g$n"
            val members = (0 until count).map { PadItem("${gid}_$it", Kind.BUTTON, null, gid, it, shape, assign(it)) }
            return next.copy(items = doc.items + members, groups = doc.groups + PadGroup(gid, type, null, count, vert)) to gid
        }
        return when (what) {
            AddKind.BUTTON -> single(Kind.BUTTON, Shape.CIRCLE, Assign(action = null))
            AddKind.STICK -> single(Kind.STICK, Shape.RECT, Assign())
            AddKind.LOOK -> single(Kind.LOOK, Shape.RECT, Assign())
            AddKind.DPAD -> group(GroupType.DPAD, 4, false, Shape.RECT) {
                Assign(Action.Key(listOf(PcLayouts.UP, PcLayouts.LEFT, PcLayouts.RIGHT, PcLayouts.DOWN)[it]))
            }
            // the slots are y, x, b, a: R, F, Ctrl, Space as the defaults
            AddKind.DIAMOND -> group(GroupType.DIAMOND, 4, false, Shape.CIRCLE) {
                Assign(Action.Key(listOf(19, 33, PcLayouts.CTRL, PcLayouts.SPACE)[it]))
            }
            AddKind.ROW -> group(GroupType.ROW, rowCount, vertical, Shape.RECT) { Assign(Action.Key(2 + it)) }
        }
    }

    private fun dropGeom(geom: Map<String, Map<String, Geom>>, ids: Set<String>): Map<String, Map<String, Geom>> {
        val out = LinkedHashMap<String, Map<String, Geom>>()
        for ((arr, m) in geom) {
            val kept = m.filterKeys { it !in ids }
            if (kept.isNotEmpty()) out[arr] = kept
        }
        return out
    }

    /**
     * An item id removes that item; a group id, or the id of a group member, removes the group and all its members. Their places go
     * in every arrangement. An unknown id changes nothing.
     */
    fun remove(doc: PadDoc, id: String): PadDoc {
        val item = doc.items.firstOrNull { it.id == id }
        val gid = when {
            doc.groups.any { it.id == id } -> id
            item?.group != null -> item.group
            else -> null
        }
        if (gid != null) {
            val gone = doc.items.filter { it.group == gid }.map { it.id }.toSet()
            return doc.copy(
                items = doc.items.filter { it.group != gid },
                groups = doc.groups.filter { it.id != gid },
                geom = dropGeom(doc.geom, gone + gid),
            )
        }
        if (item == null) return doc
        return doc.copy(items = doc.items - item, geom = dropGeom(doc.geom, setOf(id)))
    }

    private fun mapItem(doc: PadDoc, id: String, f: (PadItem) -> PadItem): PadDoc {
        if (doc.items.none { it.id == id }) return doc
        return doc.copy(items = doc.items.map { if (it.id == id) f(it) else it })
    }

    fun setAssign(doc: PadDoc, itemId: String, a: Assign): PadDoc = mapItem(doc, itemId) { it.copy(assign = a) }

    /** Only a button outside a group has a shape the user picks; anything else is unchanged. */
    fun setShape(doc: PadDoc, itemId: String, shape: Shape): PadDoc =
        mapItem(doc, itemId) { if (it.kind == Kind.BUTTON && it.group == null) it.copy(shape = shape) else it }

    fun setGeom(doc: PadDoc, arr: String, id: String, g: Geom): PadDoc =
        doc.copy(geom = doc.geom + (arr to (doc.geom[arr].orEmpty() + (id to g))))

    fun clearGeom(doc: PadDoc, arr: String, id: String): PadDoc {
        val m = doc.geom[arr] ?: return doc
        if (id !in m) return doc
        val left = m - id
        return doc.copy(geom = if (left.isEmpty()) doc.geom - arr else doc.geom + (arr to left))
    }

    /** Assignment and shape back to the Gamepad default, place removed in every arrangement; only a default item outside a group. */
    fun resetItem(doc: PadDoc, itemId: String): PadDoc {
        val item = doc.items.firstOrNull { it.id == itemId } ?: return doc
        val origin = item.origin ?: return doc
        if (item.group != null) return doc
        val def = defaultsOf(doc).items.firstOrNull { it.id == origin } ?: return doc
        val reset = mapItem(doc, itemId) { it.copy(assign = def.assign, shape = def.shape) }
        return reset.copy(geom = dropGeom(reset.geom, setOf(itemId)))
    }

    /** The defaults it was made from (the Gamepad's, the Game controller's or a ready-made one's) again, keeping the layout's id and name. */
    fun resetAll(doc: PadDoc): PadDoc = defaultsOf(doc)

    fun assigns(doc: PadDoc): Map<String, Assign> = doc.items.associate { it.id to it.assign }
}
