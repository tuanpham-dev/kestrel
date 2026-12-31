package app.kestrel.linux

import app.kestrel.linux.input.Action
import app.kestrel.linux.input.AddKind
import app.kestrel.linux.input.Assign
import app.kestrel.linux.input.GamePadStore
import app.kestrel.linux.input.Geom
import app.kestrel.linux.input.Hold
import app.kestrel.linux.input.PadDoc
import app.kestrel.linux.input.PadDocs
import app.kestrel.linux.input.PadHistory
import app.kestrel.linux.input.PadRepo
import app.kestrel.linux.input.PadStore
import app.kestrel.linux.input.ReadyMade
import app.kestrel.linux.input.Shape
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

/** Saving, migration, names, the repository and Undo stacks. */
class PadStoreTest {
    private class FakePrefs : PadRepo.Prefs {
        val m = HashMap<String, String>()
        override fun get(key: String) = m[key]
        override fun put(key: String, value: String) { m[key] = value }
        override fun remove(key: String) { m.remove(key) }
    }

    private val prefs = FakePrefs()
    private val heard = ArrayList<Triple<String?, Boolean, Any?>>()
    private val listener = object : PadRepo.Listener {
        override fun padsChanged(docId: String?, currentChanged: Boolean, by: Any?) { heard += Triple(docId, currentChanged, by) }
    }

    @Before fun setUp() { PadRepo.clearForTest() }
    @After fun tearDown() { PadRepo.clearForTest() }

    private fun rich(): List<PadDoc> {
        var a = PadDocs.gamepad("l1", "Gamepad")
        a = PadDocs.setShape(a, "l1", Shape.PILL)
        a = PadDocs.setAssign(a, "l2", Assign(Action.Combo(listOf(29, 31)), Hold.TOGGLE))
        a = PadDocs.setAssign(a, "r2", Assign(Action.Mouse(273), Hold.REPEAT))
        a = PadDocs.setAssign(a, "stick", Assign(stickArrows = true))
        a = PadDocs.setAssign(a, "look", Assign(lookSpeed = 0.5f))
        a = PadDocs.setGeom(a, "tablet", "dpad", Geom(0.25f, 0.7f, 0.0625f, null, 1.0451f))
        a = PadDocs.setGeom(a, "portrait", "r1", Geom(0.5f, 0.3f, 0.0875f, 2.5f, null))
        var b = PadDocs.blank("l2", "Racing | 100%")
        for (k in listOf(AddKind.BUTTON, AddKind.STICK, AddKind.LOOK, AddKind.DPAD, AddKind.DIAMOND)) b = PadDocs.add(b, k).first
        b = PadDocs.add(b, AddKind.ROW, 4, vertical = true).first
        b = PadDocs.add(b, AddKind.BUTTON).first
        for ((n, sh) in listOf(Shape.CIRCLE, Shape.RECT, Shape.PILL, Shape.SHOULDER_L, Shape.SHOULDER_R).withIndex()) {
            b = PadDocs.add(b, AddKind.BUTTON).first
            b = PadDocs.setShape(b, b.items.last().id, sh)
            b = PadDocs.setAssign(b, b.items.last().id, Assign(Action.Key(30 + n)))
        }
        b = PadDocs.setGeom(b, "tablet", "c1", Geom(0.1f, 0.2f))
        b = PadDocs.setGeom(b, "phone_land", "g6", Geom(0.9f, 0.8f, 0.1f, null, 1.08f))
        b = PadDocs.setGeom(b, "phone_land", "c3", Geom(0.4f, 0.4f, 0.5f, 3f, null))
        return listOf(a, b)
    }

    @Test fun roundTripOfTwoLayoutsAlsoUnderGermanLocale() {
        val old = Locale.getDefault()
        try {
            Locale.setDefault(Locale.GERMANY)
            val docs = rich()
            val text = PadStore.save(docs, "l2")
            assertTrue(text, !text.contains("0,"))
            val l = PadStore.load(text)
            assertFalse(l.foreign)
            assertEquals("l2", l.current)
            assertEquals(docs, l.layouts)
            assertEquals(text, PadStore.save(l.layouts, l.current))
        } finally { Locale.setDefault(old) }
    }

    @Test fun aButtonWithoutAnActionRoundTrips() {
        val (d, id) = PadDocs.add(PadDocs.blank("l1", "x"), AddKind.BUTTON)
        val l = PadStore.load(PadStore.save(listOf(d), "l1"))
        assertNull(l.layouts[0].items.first { it.id == id }.assign.action)
        assertEquals(d, l.layouts[0])
    }

    @Test fun namesWithPipePercentAndTwentyFourCharacters() {
        val n24 = "abcdefghij|klmno%pqrstuv"
        assertEquals(24, n24.length)
        val d = PadDocs.blank("l1", n24)
        val l = PadStore.load(PadStore.save(listOf(d), "l1"))
        assertEquals(n24, l.layouts[0].name)
        val e = PadDocs.blank("l1", "100%|%7C")
        assertEquals("100%|%7C", PadStore.load(PadStore.save(listOf(e), "l1")).layouts[0].name)
    }

    @Test fun damagedLinesAreDroppedPerLine() {
        val ok = PadStore.save(rich(), "l1").lines()
        // a bad key code drops that item; a group that lost a member is dropped whole; a bad place is skipped
        val text = ok.map { line ->
            when {
                line.startsWith("c|dpad_left|") -> "c|dpad_left|button|dpad_left|dpad|1|rect|key|9999|held|"
                line.startsWith("p|portrait|r1|") -> "p|portrait|r1|1.5|0.3|-|-|-"
                else -> line
            }
        }.joinToString("\n")
        val a = PadStore.load(text).layouts[0]
        assertTrue(a.items.none { it.group == "dpad" || it.id == "dpad_left" })
        assertTrue(a.groups.none { it.id == "dpad" })
        assertEquals(setOf("abxy"), a.groups.map { it.id }.toSet())
        assertNull(a.geom["portrait"]?.get("r1"))
        assertNull(a.geom["tablet"]?.get("dpad"))
        // a bad layout line drops the layout; none left gives the Gamepad layout
        val none = PadStore.load("v2\ncurrent|x\nlayout|x|0|bad\nc|a|button|-|-|0|rect|key|30|held|")
        assertEquals(listOf("Gamepad"), none.layouts.map { it.name }); assertFalse(none.foreign)
        // an unknown current becomes the first layout
        assertEquals("l1", PadStore.load(PadStore.save(rich(), "zz")).current)
    }

    @Test fun foreignTextShowsGamepad() {
        val l = PadStore.load("v3\nsomething new")
        assertTrue(l.foreign)
        assertEquals(listOf(PadDocs.gamepad("l1", "Gamepad")), l.layouts)
    }

    // --- migration

    private fun v1(vararg lines: String) = (listOf("v1") + lines).joinToString("\n")

    @Test fun migrationKeepsAssignmentsAndPlacesAndRemovesHidden() {
        val old = v1("a|key|34|held|", "@pos|tablet|start|0.4000|0.9000", "@hide|select")
        val d = PadStore.migrate(old)
        assertEquals("Gamepad", d.name); assertEquals("l1", d.id)
        assertEquals(setOf("dpad", "abxy"), d.groups.map { it.id }.toSet())
        assertTrue(d.items.none { it.id == "select" })
        assertEquals(Action.Key(34), d.items.first { it.id == "a" }.assign.action)
        assertEquals(Geom(0.4f, 0.9f), d.geom["tablet"]?.get("start"))
        assertEquals(1, d.geom.size)
        assertNotNull(d.items.firstOrNull { it.id == "start" })
    }

    @Test fun movingOneDpadButtonDissolvesOnlyTheDpad() {
        val old = v1("@pos|portrait|dpad_up|0.3000|0.6000")
        val d = PadStore.migrate(old)
        assertEquals(listOf("abxy"), d.groups.map { it.id })
        val up = d.items.first { it.id == "dpad_up" }
        assertNull(up.group); assertEquals(Shape.RECT, up.shape); assertEquals("dpad_up", up.origin)
        assertTrue(d.items.filter { it.id.startsWith("dpad_") }.all { it.group == null })
        assertEquals(Geom(0.3f, 0.6f), d.geom["portrait"]?.get("dpad_up"))
        assertNull(d.geom["portrait"]?.get("dpad_left"))
        assertEquals(Shape.CIRCLE, d.items.first { it.id == "a" }.shape)
    }

    @Test fun movingTheComboKeepsBothGroups() {
        val old = v1("@pos|tablet|combo|0.5000|0.8000")
        val d = PadStore.migrate(old)
        assertEquals(setOf("dpad", "abxy"), d.groups.map { it.id }.toSet())
        assertEquals(Geom(0.5f, 0.8f), d.geom["tablet"]?.get("combo"))
    }

    @Test fun hiddenFaceButtonDissolvesTheDiamondAndIsRemoved() {
        val d = PadStore.migrate(v1("@hide|x"))
        assertEquals(listOf("dpad"), d.groups.map { it.id })
        assertTrue(d.items.none { it.id == "x" })
        assertEquals(listOf("y", "b", "a").sorted(), d.items.filter { it.origin in setOf("a", "b", "x", "y") }.map { it.id }.sorted())
        assertTrue(d.items.filter { it.origin in setOf("a", "b", "y") }.all { it.group == null && it.shape == Shape.CIRCLE })
    }

    @Test fun migrationOfNothingOrForeignIsThePlainGamepad() {
        assertEquals(PadDocs.gamepad("l1", "Gamepad"), PadStore.migrate(null))
        assertEquals(PadDocs.gamepad("l1", "Gamepad"), PadStore.migrate("v2\nstuff"))
        assertEquals(PadDocs.gamepad("l1", "Gamepad"), PadStore.migrate(v1()))
    }

    // --- names

    @Test fun cleanNameTrimsCollapsesAndCuts() {
        assertNull(PadStore.cleanName("   "))
        assertEquals("a b", PadStore.cleanName("  a    b "))
        assertEquals(24, PadStore.cleanName("x".repeat(40))!!.length)
    }

    @Test fun uniqueNameIgnoresCaseAndStaysWithin24() {
        assertEquals("Racing", PadStore.uniqueName("Racing", listOf("Other")))
        assertEquals("Racing 2", PadStore.uniqueName("Racing", listOf("racing")))
        assertEquals("Racing 3", PadStore.uniqueName("Racing", listOf("racing", "Racing 2")))
        val long = "n".repeat(24)
        val u = PadStore.uniqueName(long, listOf(long))
        assertEquals(24, u.length); assertTrue(u.endsWith(" 2")); assertTrue(u != long)
        assertEquals(24, PadStore.uniqueName(long, listOf(long, u)).length)
    }

    // --- repository

    @Test fun firstRunMigratesTheOldKeyAndLeavesItAlone() {
        val old = v1("a|key|34|held|")
        prefs.put(GamePadStore.PREF, old)
        PadRepo.init(prefs)
        assertEquals(34, (PadRepo.current.items.first { it.id == "a" }.assign.action as Action.Key).code)
        assertEquals(old, prefs.get(GamePadStore.PREF))
        assertNotNull(prefs.get(PadStore.PREF))
        // init once: a second call changes nothing
        prefs.put(PadStore.PREF, "v2\ncurrent|zz")
        PadRepo.init(prefs)
        assertEquals("Gamepad", PadRepo.current.name)
        // the next process reads the new key and ignores the old one
        PadRepo.clearForTest()
        prefs.put(PadStore.PREF, PadStore.save(listOf(PadDocs.blank("l9", "Mine")), "l9"))
        PadRepo.init(prefs)
        assertEquals("Mine", PadRepo.current.name)
    }

    @Test fun foreignTextIsBackedUpOnceOnTheFirstChange() {
        prefs.put(PadStore.PREF, "v3\nsomething new")
        PadRepo.init(prefs)
        assertEquals("Gamepad", PadRepo.current.name)
        assertNull(prefs.get(PadStore.PREF_BAK))
        assertEquals("v3\nsomething new", prefs.get(PadStore.PREF))
        PadRepo.rename("l1", "Mine")
        assertEquals("v3\nsomething new", prefs.get(PadStore.PREF_BAK))
        assertTrue(prefs.get(PadStore.PREF)!!.startsWith("v2"))
        PadRepo.rename("l1", "Mine 2")
        assertEquals("v3\nsomething new", prefs.get(PadStore.PREF_BAK))
        // a later foreign text does not replace the backup
        prefs.put(PadStore.PREF, "v9\nlater")
        PadRepo.rename("l1", "Mine 3")
        assertEquals("v3\nsomething new", prefs.get(PadStore.PREF_BAK))
    }

    @Test fun theBackupIsOverwrittenByTheFirstWriteAfterAForeignLoadAndNeverBlank() {
        prefs.put(PadStore.PREF_BAK, "older backup")
        prefs.put(PadStore.PREF, "v3\nnewer")
        PadRepo.init(prefs)
        PadRepo.rename("l1", "Mine")
        assertEquals("v3\nnewer", prefs.get(PadStore.PREF_BAK))
        PadRepo.clearForTest()
        // blank text: nothing to keep, the earlier backup stays
        val p2 = FakePrefs()
        p2.put(PadStore.PREF_BAK, "keep me")
        p2.put(PadStore.PREF, "  \n")
        PadRepo.init(p2)
        PadRepo.rename("l1", "Mine")
        assertEquals("keep me", p2.get(PadStore.PREF_BAK))
        assertTrue(p2.get(PadStore.PREF)!!.startsWith("v2"))
    }

    @Test fun createDuplicateRenameAndUseTakeTheCaller() {
        PadRepo.init(prefs)
        PadRepo.addListener(listener)
        val me = Any()
        val a = PadRepo.create("A", PadRepo.Start.BLANK, me)!!
        PadRepo.duplicate(a.id, me)
        PadRepo.rename(a.id, "B", me)
        PadRepo.use(a.id, me)
        assertEquals(listOf<Any?>(me, me, me, me), heard.map { it.third })
    }

    @Test fun undoStepsGoOnlyForAnotherWindowsContentChangeOrADelete() {
        PadRepo.init(prefs)
        val me = Any(); val other = Any()
        val h = PadHistory()
        val l = object : PadRepo.Listener {
            override fun padsChanged(docId: String?, currentChanged: Boolean, by: Any?) = h.heard(docId, by, me, PadRepo.layouts)
        }
        PadRepo.addListener(l)
        val d0 = PadRepo.current
        fun step() { h.push("l1", PadRepo.current); PadRepo.edit("l1", me) { PadDocs.setGeom(it, "tablet", "l1", Geom(0.1f, 0.2f)) } }
        step()
        assertTrue(h.canUndo("l1"))
        // a switch, a new layout, another window's rename and this window's rename keep the steps
        val b = PadRepo.create("B", PadRepo.Start.BLANK, other)!!
        PadRepo.use(b.id, other); PadRepo.use("l1", other)
        PadRepo.rename("l1", "Other name", other)
        PadRepo.rename("l1", "My name", me)
        assertTrue(h.canUndo("l1"))
        // another window's change of the content drops them
        PadRepo.edit("l1", other) { PadDocs.setGeom(it, "tablet", "l1", Geom(0.5f, 0.5f)) }
        assertFalse(h.canUndo("l1"))
        // so does a delete (by nobody) and a reset
        val c = PadRepo.create("C", PadRepo.Start.BLANK, me)!!
        h.push(c.id, c)
        PadRepo.delete(c.id)
        assertFalse(h.canUndo(c.id))
        step(); assertTrue(h.canUndo("l1"))
        PadRepo.resetForTest(prefs)
        assertFalse(h.canUndo("l1"))
        assertTrue(d0.id == "l1")
    }

    @Test fun loadDropsWhatPassesTheLimitsAndMembersThatDoNotMatchTheirGroup() {
        // too many sticks: the third is dropped
        var d = PadDocs.blank("l1", "L")
        for (i in 1..2) d = PadDocs.add(d, AddKind.STICK).first
        val three = d.copy(items = d.items + d.items[0].copy(id = "c9"))
        assertEquals(2, PadStore.load(PadStore.save(listOf(three), "l1")).layouts[0].items.count { it.kind == app.kestrel.linux.input.Kind.STICK })
        // too many look areas
        val looks = PadDocs.add(PadDocs.blank("l1", "L"), AddKind.LOOK).first.let { it.copy(items = it.items + it.items[0].copy(id = "c9")) }
        assertEquals(1, PadStore.load(PadStore.save(listOf(looks), "l1")).layouts[0].items.size)
        // too many buttons: 40 stay, a 41st single is dropped
        var b = PadDocs.blank("l1", "L")
        repeat(PadDocs.MAX_BUTTONS) { b = PadDocs.add(b, AddKind.BUTTON).first }
        val over = b.copy(items = b.items + b.items[0].copy(id = "c99"))
        assertEquals(PadDocs.MAX_BUTTONS, PadStore.load(PadStore.save(listOf(over), "l1")).layouts[0].items.size)
        // a member whose shape does not match its group's takes the group out
        val g = PadDocs.add(PadDocs.blank("l1", "L"), AddKind.DPAD).first
        val odd = g.copy(items = g.items.mapIndexed { i, it -> if (i == 1) it.copy(shape = Shape.PILL) else it })
        val got = PadStore.load(PadStore.save(listOf(odd), "l1")).layouts[0]
        assertTrue(got.items.isEmpty() && got.groups.isEmpty())
        // a member whose origin does not match (a default group's member with another origin) likewise
        val gp = PadDocs.gamepad("l1", "G")
        val bad = gp.copy(items = gp.items.map { if (it.id == "dpad_up") it.copy(origin = "a") else it })
        val got2 = PadStore.load(PadStore.save(listOf(bad), "l1")).layouts[0]
        assertTrue(got2.groups.none { it.id == "dpad" } && got2.items.none { it.group == "dpad" })
        assertTrue(got2.groups.any { it.id == "abxy" })
        // the plain Gamepad is untouched
        assertEquals(gp, PadStore.load(PadStore.save(listOf(gp), "l1")).layouts[0])
    }

    @Test fun createDuplicateRenameDeleteAndTheLimit() {
        PadRepo.init(prefs)
        PadRepo.addListener(listener)
        val b = PadRepo.create("Blank", PadRepo.Start.BLANK)!!
        assertTrue(b.items.isEmpty())
        val g = PadRepo.create("gamepad", PadRepo.Start.GAMEPAD)!!
        assertEquals("gamepad 2", g.name)  // "Gamepad" exists
        PadRepo.edit("l1", this) { PadDocs.setAssign(it, "l1", Assign(Action.Key(34))) }
        val c = PadRepo.create("Copy", PadRepo.Start.COPY)!!
        assertEquals(Action.Key(34), c.items.first { it.id == "l1" }.assign.action)
        assertEquals(setOf(b.id, g.id, c.id, "l1").size, 4)
        val dup = PadRepo.duplicate("l1")!!
        assertEquals("Gamepad copy", dup.name)
        assertEquals(dup.id, PadRepo.layouts[1].id) // right after the original
        assertEquals("Gamepad copy 2", PadRepo.duplicate("l1")!!.name)
        assertFalse(PadRepo.rename("l1", "  "))
        assertTrue(PadRepo.rename(b.id, "BLANK 2 "))
        assertEquals("BLANK 2", PadRepo.layouts.first { it.id == b.id }.name)
        while (PadRepo.layouts.size < PadStore.MAX_LAYOUTS) assertNotNull(PadRepo.create("n", PadRepo.Start.BLANK))
        assertNull(PadRepo.create("one more", PadRepo.Start.BLANK))
        assertNull(PadRepo.duplicate("l1"))
        // what is on disk is what is in memory
        assertEquals(PadRepo.layouts, PadStore.load(prefs.get(PadStore.PREF)).layouts)
        assertTrue(heard.isNotEmpty())
    }

    @Test fun duplicateOfALongNameShortensTheNameAndKeepsCopy() {
        PadRepo.init(prefs)
        val long = PadRepo.create("Abcdefghij Klmnopqrstuvw", PadRepo.Start.BLANK)!!
        assertEquals(24, long.name.length)
        val d = PadRepo.duplicate(long.id)!!
        assertEquals("Abcdefghij Klmnopqr copy", d.name)
        assertEquals(PadStore.NAME_MAX, d.name.length)
        // a space where the name is cut does not stay before " copy"
        val spaced = PadRepo.create("Abcdefghijklmnopqr stu", PadRepo.Start.BLANK)!!
        assertEquals("Abcdefghijklmnopqr copy", PadRepo.duplicate(spaced.id)!!.name)
        // a second copy is numbered and still fits
        val again = PadRepo.duplicate(long.id)!!.name
        assertEquals("Abcdefghij Klmnopqr co 2", again)
        assertTrue(again.length <= PadStore.NAME_MAX)
    }

    @Test fun deleteOfTheLastIsRefusedAndOfTheCurrentMakesTheFirstCurrent() {
        PadRepo.init(prefs)
        assertFalse(PadRepo.delete("l1"))
        val a = PadRepo.create("A", PadRepo.Start.BLANK)!!
        val b = PadRepo.create("B", PadRepo.Start.BLANK)!!
        PadRepo.use(b.id)
        assertEquals(b.id, PadRepo.current.id)
        PadRepo.addListener(listener)
        assertTrue(PadRepo.delete(b.id))
        assertEquals("l1", PadRepo.current.id)
        assertEquals(Triple<String?, Boolean, Any?>(b.id, true, null), heard.last())
        assertTrue(PadRepo.delete(a.id))
        assertFalse(PadRepo.delete("l1"))
        assertFalse(PadRepo.delete("nope"))
        // a deleted layout does not come back, and its id is not handed out again
        val c = PadRepo.create("C", PadRepo.Start.BLANK)!!
        assertTrue(c.id != a.id && c.id != b.id)
        assertEquals(listOf("l1", c.id), PadStore.load(prefs.get(PadStore.PREF)).layouts.map { it.id })
        assertEquals("l1", PadStore.load(prefs.get(PadStore.PREF)).current)
    }

    @Test fun editTellsEveryoneWhoAskedAndSkipsNoChange() {
        PadRepo.init(prefs)
        PadRepo.addListener(listener)
        PadRepo.edit("l1", "me") { PadDocs.setGeom(it, "tablet", "l1", Geom(0.1f, 0.2f)) }
        assertEquals(Triple<String?, Boolean, Any?>("l1", false, "me"), heard.single())
        PadRepo.edit("l1", "me") { it }
        PadRepo.edit("zz", "me") { it.copy(name = "x") }
        assertEquals(1, heard.size)
        PadRepo.removeListener(listener)
        PadRepo.edit("l1", "me") { PadDocs.clearGeom(it, "tablet", "l1") }
        assertEquals(1, heard.size)
        PadRepo.edit("l1", "me") { it.copy(id = "other") }
        assertEquals("l1", PadRepo.current.id)
    }

    @Test fun resetForTestStartsAgain() {
        prefs.put(PadStore.PREF_BAK, "x")
        PadRepo.init(prefs)
        PadRepo.create("A", PadRepo.Start.BLANK)
        PadRepo.resetForTest(prefs)
        assertEquals(1, PadRepo.layouts.size)
        assertNull(prefs.get(PadStore.PREF_BAK))
    }

    // --- Undo

    @Test fun historyKeepsThirtyPerLayout() {
        val h = PadHistory()
        val d = PadDocs.gamepad("l1", "G")
        for (i in 1..35) h.push("l1", d.copy(nextId = i))
        h.push("l2", d.copy(nextId = 99))
        var n = 0
        var last = 0
        while (h.canUndo("l1")) { val s = h.undo("l1")!!; if (n == 0) assertEquals(35, s.nextId); last = s.nextId; n++ }
        assertEquals(30, n)
        assertEquals("the five oldest are gone", 6, last)
        assertNull(h.undo("l1"))
        assertTrue(h.canUndo("l2"))
        h.clear("l2")
        assertFalse(h.canUndo("l2"))
    }

    @Test fun undoKeepsTheNewName() {
        PadRepo.init(prefs)
        val hist = PadHistory()
        val before = PadRepo.current
        hist.push("l1", before)
        PadRepo.edit("l1", this) { PadDocs.setGeom(it, "tablet", "l1", Geom(0.1f, 0.2f)) }
        PadRepo.rename("l1", "Renamed")
        val snap = hist.undo("l1")!!
        PadRepo.edit("l1", this) { cur -> snap.copy(name = cur.name) }
        assertEquals("Renamed", PadRepo.current.name)
        assertTrue(PadRepo.current.geom.isEmpty())
        assertFalse(hist.canUndo("l1"))
    }

    // --- a layout per app

    private fun threeLayouts() {
        PadRepo.init(prefs); PadRepo.addListener(listener)
        PadRepo.create("Racing", PadRepo.Start.CONTROLLER); PadRepo.create("Strategy", PadRepo.Start.BLANK)
        heard.clear()
    }
    private fun byName(n: String) = PadRepo.layouts.first { it.name == n }.id

    @Test fun `an app opens its own layout and the general one comes back`() {
        threeLayouts()
        val general = PadRepo.current.id
        PadRepo.appFocused("race.exe")
        PadRepo.assignApp("race.exe", "Race", byName("Racing"))
        assertEquals(byName("Racing"), PadRepo.current.id)
        PadRepo.appFocused("") // a window without a name
        assertEquals(byName("Racing"), PadRepo.current.id)
        PadRepo.appFocused("firefox"); assertEquals(general, PadRepo.current.id)
        PadRepo.appFocused("race.exe"); assertEquals(byName("Racing"), PadRepo.current.id)
        assertEquals(3, heard.count { it.second })
        PadRepo.assignApp("race.exe", "Race", null); assertEquals(general, PadRepo.current.id)
        assertNull(prefs.m[PadStore.PREF_APPS])
    }

    @Test fun `a pick in an app with its own layout lasts until the focus leaves it`() {
        threeLayouts()
        val general = PadRepo.current.id
        PadRepo.appFocused("race.exe"); PadRepo.assignApp("race.exe", "Race", byName("Racing"))
        PadRepo.use(byName("Strategy")); assertEquals(byName("Strategy"), PadRepo.current.id)
        PadRepo.appFocused("race.exe"); assertEquals("the same app", byName("Strategy"), PadRepo.current.id)
        PadRepo.appFocused("firefox"); assertEquals(general, PadRepo.current.id)
        PadRepo.use(byName("Strategy")) // a general pick
        PadRepo.appFocused("race.exe"); PadRepo.appFocused("gimp"); assertEquals(byName("Strategy"), PadRepo.current.id)
    }

    @Test fun `app layouts survive a restart and the general one is what is saved`() {
        threeLayouts()
        val general = PadRepo.current.id; val racing = byName("Racing")
        PadRepo.assignApp("race.exe", "Race\tme", racing); PadRepo.appFocused("race.exe")
        PadRepo.edit(racing, this) { it.copy(name = "Racing 2") }
        PadRepo.clearForTest(); PadRepo.init(prefs)
        assertEquals(general, PadRepo.current.id)
        assertEquals("Race me", PadRepo.appsOf(racing).single().name)
        PadRepo.appFocused("race.exe"); assertEquals(racing, PadRepo.current.id)
        // the app was in front before the layouts were read
        PadRepo.clearForTest(); PadRepo.appFocused("race.exe"); PadRepo.init(prefs); assertEquals(racing, PadRepo.current.id)
    }

    @Test fun `a deleted layout goes from its apps`() {
        threeLayouts()
        val general = PadRepo.current.id; val racing = byName("Racing")
        PadRepo.assignApp("race.exe", "Race", racing); PadRepo.appFocused("race.exe")
        assertTrue(PadRepo.delete(racing)); assertEquals(general, PadRepo.current.id)
        assertNull(prefs.m[PadStore.PREF_APPS])
        PadRepo.appFocused("x"); PadRepo.appFocused("race.exe"); assertEquals(general, PadRepo.current.id)
    }

    @Test fun `a switch waits while a window edits`() {
        threeLayouts()
        val general = PadRepo.current.id; val racing = byName("Racing")
        PadRepo.assignApp("race.exe", "Race", racing)
        PadRepo.hold(this, true); PadRepo.appFocused("race.exe"); assertEquals(general, PadRepo.current.id)
        PadRepo.hold(this, false); assertEquals(racing, PadRepo.current.id)
        PadRepo.hold(this, true); PadRepo.appFocused("x"); PadRepo.use(byName("Strategy")); PadRepo.hold(this, false)
        assertEquals("a pick made meanwhile wins", byName("Strategy"), PadRepo.current.id)
    }

    // --- ready-made layouts, layouts as files

    @Test fun readyMadeLayoutsHoldOnlyKeysAndMouseAndGoBackToThemselves() {
        for (made in ReadyMade.entries) {
            val d = PadDocs.readyMade("l1", "N", made)
            assertFalse(PadDocs.usesPad(d))
            assertEquals(listOf(d), PadStore.load(PadStore.save(listOf(d), "l1")).layouts)
            assertTrue(d.items.all { it.kind != app.kestrel.linux.input.Kind.BUTTON || it.assign.action != null })
            val emptied = d.copy(items = emptyList(), groups = emptyList())
            assertEquals(d, PadDocs.resetAll(emptied))
            val changed = PadDocs.setAssign(d, "l1", Assign(Action.Key(30)))
            assertEquals(d, PadDocs.resetItem(changed, "l1"))
        }
        val s = PadDocs.readyMade("l1", "N", ReadyMade.SHOOTER)
        assertEquals(Action.Mouse(273), PadDocs.assigns(s)["l2"]?.action)
        assertTrue(s.items.any { it.id == "look" })
        assertTrue(PadDocs.readyMade("l1", "N", ReadyMade.RACING).items.none { it.id == "look" || it.id == "l2" })
    }

    @Test fun aLayoutGoesThroughAFileAndGetsItsOwnIdAndName() {
        PadRepo.init(prefs)
        val a = PadRepo.create("Käse | 100%", PadRepo.Start.RACING)!!
        PadRepo.edit(a.id, this) { PadDocs.setGeom(it, "tablet", "stick", Geom(0.2f, 0.7f, 0.3f)) }
        val src = PadRepo.layouts.first { it.id == a.id }
        val read = PadStore.fromFile(PadStore.toFile(src))!!
        assertEquals(src.copy(id = "l1"), read)
        val b = PadRepo.addCopy(read)!!
        assertEquals("Käse | 100% 2", b.name)
        assertEquals(src.copy(id = b.id, name = b.name), b)
        assertEquals(PadRepo.layouts.size, PadRepo.layouts.map { it.id }.toSet().size)
        assertEquals(PadRepo.layouts, PadStore.load(prefs.m[PadStore.PREF]).layouts)
        while (PadRepo.layouts.size < PadStore.MAX_LAYOUTS) PadRepo.create("n", PadRepo.Start.BLANK)
        assertNull(PadRepo.addCopy(read))
    }

    @Test fun aFileThatIsNoLayoutIsRefused() {
        val good = PadStore.toFile(PadDocs.readyMade("l7", "Shooter", ReadyMade.SHOOTER))
        for (t in listOf("", "hello", "v1\n" + good.substringAfter('\n'), "v2", "v2\ncurrent|l1", "v2\nlayout|l1|x|Broken",
            PadStore.toFile(PadDocs.blank("l1", "Blank")), good + "#".repeat(PadStore.FILE_MAX))) assertNull(t.take(40), PadStore.fromFile(t))
        // a file edited on Windows, with unknown lines
        assertEquals("Shooter", PadStore.fromFile("\uFEFF" + good.replace("\n", "\r\n") + "zz|1\r\n")!!.name)
        // a name of only invisible characters, and one with some
        assertEquals("Layout", PadStore.fromFile(good.replace("|Shooter", "|\u202e\u200b"))!!.name)
        assertEquals("Shooter", PadStore.fromFile(good.replace("|Shooter", "|Sho\u202eoter"))!!.name)
    }

    @Test fun fileNamesHoldNothingAFileSystemRefuses() {
        assertEquals("a_b_c_.kestrel-layout", PadStore.fileName("a/b:c?"))
        assertEquals("Layout.kestrel-layout", PadStore.fileName(".."))
        assertEquals("My game 2.kestrel-layout", PadStore.fileName("My game 2"))
    }
}
