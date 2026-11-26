package app.kestrel.linux

import app.kestrel.linux.input.Action
import app.kestrel.linux.input.AddKind
import app.kestrel.linux.input.Assign
import app.kestrel.linux.input.GamePadStore
import app.kestrel.linux.input.Geom
import app.kestrel.linux.input.GroupType
import app.kestrel.linux.input.Kind
import app.kestrel.linux.input.PadDoc
import app.kestrel.linux.input.PadDocs
import app.kestrel.linux.input.PcLayouts
import app.kestrel.linux.input.Shape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** The layout document and its edit operations. */
class PadModelTest {
    private fun gp() = PadDocs.gamepad("l1", "Gamepad")

    private fun ids(d: PadDoc) = d.items.map { it.id } + d.groups.map { it.id }

    @Test fun gamepadHasTheSeventeenDefaultsTheTwoGroupsAndTheShapes() {
        val d = gp()
        assertEquals(17, d.items.size)
        assertEquals(listOf("dpad", "abxy"), d.groups.map { it.id })
        assertEquals(GroupType.DPAD, d.groups[0].type); assertEquals(GroupType.DIAMOND, d.groups[1].type)
        for (i in d.items) {
            assertEquals(i.id, i.origin)
            assertEquals(GamePadStore.DEFAULTS.getValue(i.id), i.assign)
        }
        fun shape(id: String) = d.items.first { it.id == id }.shape
        assertEquals(Shape.SHOULDER_L, shape("l1")); assertEquals(Shape.SHOULDER_L, shape("l2"))
        assertEquals(Shape.SHOULDER_R, shape("r1")); assertEquals(Shape.SHOULDER_R, shape("r2"))
        for (id in listOf("a", "b", "x", "y")) assertEquals(Shape.CIRCLE, shape(id))
        for (id in listOf("select", "start", "combo")) assertEquals(Shape.PILL, shape(id))
        for (id in listOf("dpad_up", "dpad_left", "dpad_right", "dpad_down")) assertEquals(Shape.RECT, shape(id))
        fun slot(id: String) = d.items.first { it.id == id }.slot
        assertEquals(listOf(0, 1, 2, 3), listOf("dpad_up", "dpad_left", "dpad_right", "dpad_down").map(::slot))
        assertEquals(listOf(0, 1, 2, 3), listOf("y", "x", "b", "a").map(::slot))
        assertEquals("dpad", d.items.first { it.id == "dpad_up" }.group)
        assertEquals("abxy", d.items.first { it.id == "a" }.group)
        assertNull(d.items.first { it.id == "l1" }.group)
        assertTrue(d.geom.isEmpty())
        assertEquals(Kind.STICK, d.items.first { it.id == "stick" }.kind)
        assertEquals(Kind.LOOK, d.items.first { it.id == "look" }.kind)
    }

    @Test fun blankHasNothing() {
        val d = PadDocs.blank("l2", "Empty")
        assertTrue(d.items.isEmpty() && d.groups.isEmpty() && d.geom.isEmpty())
    }

    @Test fun everyKindAddsWithItsStartingAssignments() {
        var d = PadDocs.blank("l", "L")
        val (d1, b) = PadDocs.add(d, AddKind.BUTTON)
        val bi = d1.items.single { it.id == b }
        assertEquals(Assign(action = null), bi.assign); assertEquals(Shape.CIRCLE, bi.shape); assertNull(bi.origin)
        val (d2, s) = PadDocs.add(d1, AddKind.STICK)
        assertEquals(Kind.STICK, d2.items.single { it.id == s }.kind)
        val (d3, l) = PadDocs.add(d2, AddKind.LOOK)
        assertEquals(Kind.LOOK, d3.items.single { it.id == l }.kind)
        val (d4, g) = PadDocs.add(d3, AddKind.DPAD)
        val dp = d4.items.filter { it.group == g }.sortedBy { it.slot }
        assertEquals(listOf(PcLayouts.UP, PcLayouts.LEFT, PcLayouts.RIGHT, PcLayouts.DOWN), dp.map { (it.assign.action as Action.Key).code })
        assertEquals(listOf("${g}_0", "${g}_1", "${g}_2", "${g}_3"), dp.map { it.id })
        val (d5, g2) = PadDocs.add(d4, AddKind.DIAMOND)
        val dm = d5.items.filter { it.group == g2 }.sortedBy { it.slot }
        // slots y, x, b, a
        assertEquals(listOf(19, 33, PcLayouts.CTRL, PcLayouts.SPACE), dm.map { (it.assign.action as Action.Key).code })
        assertTrue(dm.all { it.shape == Shape.CIRCLE })
        val (d6, g3) = PadDocs.add(d5, AddKind.ROW, 5, vertical = true)
        val row = d6.items.filter { it.group == g3 }.sortedBy { it.slot }
        assertEquals(listOf(2, 3, 4, 5, 6), row.map { (it.assign.action as Action.Key).code })
        val grp = d6.groups.single { it.id == g3 }
        assertEquals(GroupType.ROW, grp.type); assertEquals(5, grp.count); assertTrue(grp.vertical)
        assertTrue(d6.geom.isEmpty())
        d = d6
        assertEquals(d.items.size, d.items.map { it.id }.toSet().size)
    }

    @Test fun idsStayUniqueAfterAddRemoveAdd() {
        var d = PadDocs.blank("l", "L")
        val seen = HashSet<String>()
        repeat(3) {
            val (d1, a) = PadDocs.add(d, AddKind.BUTTON); d = d1
            val (d2, g) = PadDocs.add(d, AddKind.ROW, 3); d = d2
            assertTrue(seen.add(a)); assertTrue(seen.add(g))
            d = PadDocs.remove(d, a)
        }
        assertEquals(d.items.size + d.groups.size, ids(d).toSet().size)
        assertTrue(d.nextId > 3)
    }

    @Test fun limitsAtFortyButtonsTwoSticksOneLook() {
        fun withButtons(n: Int): PadDoc {
            var d = PadDocs.blank("l", "L")
            repeat(n) { d = PadDocs.add(d, AddKind.BUTTON).first }
            return d
        }
        assertEquals(null, PadDocs.canAdd(withButtons(39), AddKind.BUTTON))
        assertEquals("40 buttons is the most a layout holds", PadDocs.canAdd(withButtons(40), AddKind.BUTTON))
        assertNotNull(PadDocs.canAdd(withButtons(36), AddKind.ROW, 6))
        assertNull(PadDocs.canAdd(withButtons(34), AddKind.ROW, 6))
        assertNull(PadDocs.canAdd(withButtons(36), AddKind.DPAD))
        assertNotNull(PadDocs.canAdd(withButtons(37), AddKind.DIAMOND))
        // a refused add changes nothing
        val full = withButtons(40)
        val (same, id) = PadDocs.add(full, AddKind.BUTTON)
        assertSame(full, same); assertEquals("", id)
        var d = PadDocs.blank("l", "L")
        d = PadDocs.add(d, AddKind.STICK).first
        assertNull(PadDocs.canAdd(d, AddKind.STICK))
        d = PadDocs.add(d, AddKind.STICK).first
        assertEquals("A layout holds two sticks", PadDocs.canAdd(d, AddKind.STICK))
        assertNull(PadDocs.canAdd(d, AddKind.LOOK))
        d = PadDocs.add(d, AddKind.LOOK).first
        assertEquals("Already in this layout", PadDocs.canAdd(d, AddKind.LOOK))
        assertNotNull(PadDocs.canAdd(d, AddKind.ROW, 1)); assertNotNull(PadDocs.canAdd(d, AddKind.ROW, 7))
        // the Gamepad defaults hold 15 buttons, one stick and the look area
        assertNull(PadDocs.canAdd(gp(), AddKind.STICK)); assertNotNull(PadDocs.canAdd(gp(), AddKind.LOOK))
    }

    @Test fun removeOfAMemberRemovesTheWholeGroupAndItsPlaces() {
        var d = gp()
        d = PadDocs.setGeom(d, "tablet", "dpad", Geom(0.2f, 0.7f))
        d = PadDocs.setGeom(d, "portrait", "dpad", Geom(0.2f, 0.7f))
        d = PadDocs.setGeom(d, "tablet", "l1", Geom(0.1f, 0.2f))
        val r = PadDocs.remove(d, "dpad_left")
        assertEquals(13, r.items.size)
        assertEquals(listOf("abxy"), r.groups.map { it.id })
        assertTrue(r.items.none { it.id.startsWith("dpad_") })
        assertEquals(mapOf("tablet" to mapOf("l1" to Geom(0.1f, 0.2f))), r.geom)
        // by the group's id too
        assertEquals(r, PadDocs.remove(d, "dpad"))
        // a single item
        val one = PadDocs.remove(d, "l1")
        assertEquals(16, one.items.size); assertFalse(one.geom["tablet"].orEmpty().containsKey("l1"))
        assertSame(d, PadDocs.remove(d, "nothing"))
    }

    @Test fun setShapeOnlyForUngroupedButtons() {
        var d = gp()
        d = PadDocs.setShape(d, "l1", Shape.CIRCLE)
        assertEquals(Shape.CIRCLE, d.items.first { it.id == "l1" }.shape)
        assertEquals(d, PadDocs.setShape(d, "a", Shape.PILL))
        assertEquals(d, PadDocs.setShape(d, "dpad_up", Shape.PILL))
        assertEquals(d, PadDocs.setShape(d, "stick", Shape.PILL))
        assertEquals(d, PadDocs.setShape(d, "look", Shape.PILL))
    }

    @Test fun setAssignAndGeomAndClear() {
        var d = gp()
        d = PadDocs.setAssign(d, "l1", Assign(Action.Key(30)))
        assertEquals(Action.Key(30), d.items.first { it.id == "l1" }.assign.action)
        assertEquals(Action.Key(30), PadDocs.assigns(d).getValue("l1").action)
        assertEquals(17, PadDocs.assigns(d).size)
        d = PadDocs.setGeom(d, "tablet", "l1", Geom(0.3f, 0.4f, size = 0.1f))
        assertEquals(Geom(0.3f, 0.4f, 0.1f), d.geom.getValue("tablet").getValue("l1"))
        d = PadDocs.clearGeom(d, "tablet", "l1")
        assertTrue(d.geom.isEmpty())
        assertSame(d, PadDocs.clearGeom(d, "tablet", "l1"))
    }

    @Test fun resetItemRestoresADefaultItemOnly() {
        var d = gp()
        d = PadDocs.setAssign(d, "r1", Assign(Action.Key(30)))
        d = PadDocs.setShape(d, "r1", Shape.PILL)
        d = PadDocs.setGeom(d, "tablet", "r1", Geom(0.5f, 0.5f))
        d = PadDocs.setGeom(d, "portrait", "r1", Geom(0.5f, 0.5f))
        d = PadDocs.setGeom(d, "tablet", "l1", Geom(0.4f, 0.4f))
        val r = PadDocs.resetItem(d, "r1")
        assertEquals(GamePadStore.DEFAULTS.getValue("r1"), r.items.first { it.id == "r1" }.assign)
        assertEquals(Shape.SHOULDER_R, r.items.first { it.id == "r1" }.shape)
        assertEquals(mapOf("tablet" to mapOf("l1" to Geom(0.4f, 0.4f))), r.geom)
        // an item in a group is not reset by this
        val g = PadDocs.setAssign(d, "dpad_up", Assign(Action.Key(30)))
        assertSame(g, PadDocs.resetItem(g, "dpad_up"))
        // an added item is not either
        val (a, id) = PadDocs.add(d, AddKind.BUTTON)
        val a2 = PadDocs.setGeom(PadDocs.setAssign(a, id, Assign(Action.Key(30))), "tablet", id, Geom(0.2f, 0.2f))
        assertSame(a2, PadDocs.resetItem(a2, id))
    }

    @Test fun resetAllKeepsIdAndName() {
        var d = PadDocs.gamepad("l7", "Racing")
        d = PadDocs.add(d, AddKind.BUTTON).first
        d = PadDocs.setGeom(d, "tablet", "l1", Geom(0.1f, 0.1f))
        val r = PadDocs.resetAll(d)
        assertEquals(PadDocs.gamepad("l7", "Racing"), r)
    }
}
