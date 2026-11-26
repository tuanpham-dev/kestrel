package app.kestrel.linux

import app.kestrel.linux.input.Action
import app.kestrel.linux.input.Assign
import app.kestrel.linux.input.Control
import app.kestrel.linux.input.GamePadLayout
import app.kestrel.linux.input.GamePadState
import app.kestrel.linux.input.GamePadState.Effect
import app.kestrel.linux.input.GamePadStore
import app.kestrel.linux.input.Geom
import app.kestrel.linux.input.Hold
import app.kestrel.linux.input.Kind
import app.kestrel.linux.input.PadAnchor
import app.kestrel.linux.input.PadDocs
import app.kestrel.linux.input.PadGeometry
import app.kestrel.linux.input.PadMove
import app.kestrel.linux.input.PcLayouts
import app.kestrel.linux.input.Placement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The gamepad's state machine and store as exact effect sequences. */
class GamePadTest {
    private val fx = mutableListOf<Effect>()
    private lateinit var st: GamePadState
    private fun gp() = PadDocs.gamepad("l1", "Gamepad")
    private fun laid(w: Int, h: Int, tablet: Boolean = true) = PadGeometry.controls(gp(), w, h, tablet).controls
    private val ctl: Map<String, Control> = laid(1280, 800).associateBy { it.id }

    @Before fun setUp() {
        fx.clear()
        st = GamePadState(8f, 12f) { fx += it }
    }

    // Effects that reach Linux, as short strings; haptics and repaints are left out.
    private fun log(): List<String> = fx.mapNotNull {
        when (it) {
            is Effect.KeyDown -> "+${it.code}"
            is Effect.KeyUp -> "-${it.code}"
            is Effect.ButtonDown -> "B+${it.button}"
            is Effect.ButtonUp -> "B-${it.button}"
            is Effect.Motion -> "M(${it.dx},${it.dy})"
            is Effect.Tap -> "T(${it.x},${it.y})"
            else -> null
        }
    }

    private fun down(id: String, p: Int = 1, t: Long = 0, x: Float = 0f, y: Float = 0f) = st.down(p, ctl.getValue(id), x, y, t)
    private fun set(vararg a: Pair<String, Assign>) { st.assigns = GamePadStore.DEFAULTS + a }

    @Test fun everyDefaultButtonDownAndUp() {
        val expect = mapOf(
            "dpad_up" to listOf("+2", "-2"), "dpad_left" to listOf("+3", "-3"), "dpad_right" to listOf("+4", "-4"),
            "dpad_down" to listOf("+5", "-5"), "a" to listOf("+57", "-57"), "b" to listOf("+29", "-29"),
            "x" to listOf("+33", "-33"), "y" to listOf("+19", "-19"), "l1" to listOf("+42", "-42"),
            "l2" to listOf("+16", "-16"), "r1" to listOf("+18", "-18"), "r2" to listOf("B+272", "B-272"),
            "select" to listOf("+15", "-15"), "start" to listOf("+1", "-1"),
        )
        for ((id, want) in expect) {
            fx.clear()
            down(id); st.up(1, 10)
            assertEquals(id, want, log())
        }
    }

    @Test fun comboPressesInOrderAndReleasesInReverse() {
        down("combo")
        assertEquals(listOf("+29", "+31"), log())
        fx.clear(); st.up(1, 10)
        assertEquals(listOf("-31", "-29"), log())
    }

    @Test fun twoQuickTapsOnBLatchNothing() {
        down("b"); st.up(1, 50); down("b", t = 100); st.up(1, 150)
        assertEquals(listOf("+29", "-29", "+29", "-29"), log())
        fx.clear(); st.releaseAll()
        assertEquals(emptyList<String>(), log())
    }

    private fun stick(x: Float, y: Float, t: Long = 0) = st.move(1, x, y, t)

    @Test fun stickSectorsAndDeadZone() {
        st.down(1, ctl.getValue("stick"), 500f, 400f, 0, 500f, 500f, 100f)
        assertEquals(listOf("+17"), log()); fx.clear()
        stick(570f, 430f)                       // up-right
        assertEquals(listOf("+32"), log()); fx.clear()
        stick(600f, 500f)                       // right
        assertEquals(listOf("-17"), log()); fx.clear()
        stick(510f, 510f)                       // dead zone
        assertEquals(listOf("-32"), log()); fx.clear()
        stick(-300f, 500f)                      // far left, past the rim
        assertEquals(listOf("+30"), log()); fx.clear()
        stick(-900f, 520f)                      // still left
        assertEquals(emptyList<String>(), log())
        st.up(1, 100)
        assertEquals(listOf("-30"), log())
    }

    @Test fun stickDiagonalFromRestPressesVerticalFirst() {
        st.down(1, ctl.getValue("stick"), 570f, 570f, 0, 500f, 500f, 100f)
        assertEquals(listOf("+31", "+32"), log())
        fx.clear(); st.up(1, 5)
        assertEquals(listOf("-32", "-31"), log())
    }

    @Test fun stickArrows() {
        set("stick" to Assign(stickArrows = true))
        st.down(1, ctl.getValue("stick"), 500f, 400f, 0, 500f, 500f, 100f)
        stick(570f, 430f); stick(600f, 500f); stick(510f, 510f); stick(300f, 500f); st.up(1, 9)
        assertEquals(listOf("+103", "+106", "-103", "-106", "+105", "-105"), log())
    }

    @Test fun twoSticksUnderTwoFingersHoldTheirOwnKeys() {
        // an added stick (W A S D on one, arrows on the other) follows its own finger; lifting one leaves the other
        val s1 = Control("stick", Kind.STICK, "Movement stick", 0.2f, 0.5f, 0.2f, PadAnchor.LEFT)
        val s2 = Control("c1", Kind.STICK, "Stick", 0.6f, 0.5f, 0.2f, PadAnchor.RIGHT)
        st.assigns = GamePadStore.DEFAULTS + ("c1" to Assign(stickArrows = true))
        st.down(1, s1, 100f, 100f, 0, 100f, 100f, 80f); st.move(1, 100f, 20f, 10)
        st.down(2, s2, 500f, 100f, 20, 500f, 100f, 80f); st.move(2, 580f, 100f, 30)
        assertEquals(listOf("+17", "+${PcLayouts.RIGHT}"), log())
        st.up(1, 40)
        assertEquals(listOf("+17", "+${PcLayouts.RIGHT}", "-17"), log())
        st.move(2, 500f, 180f, 50)
        st.up(2, 60)
        assertEquals(listOf("+17", "+${PcLayouts.RIGHT}", "-17", "+${PcLayouts.DOWN}", "-${PcLayouts.RIGHT}", "-${PcLayouts.DOWN}"), log())
    }

    @Test fun lookMovesBySpeedAndPressesNoButton() {
        for ((speed, k) in listOf(0.5f to 0.5f, 1f to 1f, 2f to 2f)) {
            fx.clear()
            set("look" to Assign(lookSpeed = speed))
            down("look", x = 100f, y = 100f)
            st.move(1, 120f, 100f, 50)
            st.move(1, 130f, 110f, 80)
            st.up(1, 400)
            assertEquals("speed $speed", listOf("M(${20 * k},0.0)", "M(${10 * k},${10 * k})"), log())
            st.up(1, 0)
        }
    }

    @Test fun stillTouchOnLookIsATap() {
        down("look", x = 100f, y = 120f); st.up(1, 100)
        assertEquals(listOf(Effect.Tap(100f, 120f)), fx)
    }

    @Test fun slowOrMovedLookTouchIsNoTap() {
        down("look", x = 100f, y = 100f); st.up(1, 500)
        assertEquals(emptyList<Effect>(), fx)
        down("look", x = 100f, y = 100f); st.move(1, 120f, 100f, 50); st.up(1, 100)
        assertEquals(listOf(Effect.Motion(20f, 0f)), fx)
    }

    @Test fun toggle() {
        set("l1" to Assign(Action.Key(42), Hold.TOGGLE))
        down("l1"); st.up(1, 20)
        assertEquals(listOf("+42"), log()); assertTrue(st.isOn("l1"))
        fx.clear(); down("l1", t = 100); st.up(1, 120)
        assertEquals(listOf("-42"), log()); assertFalse(st.isOn("l1"))
    }

    @Test fun repeatTenPressesASecondAndEndsReleased() {
        set("a" to Assign(Action.Key(57), Hold.REPEAT))
        down("a")
        assertTrue(st.hasRepeat())
        for (t in 50L..1950L step 50) st.repeatTick(t)
        st.up(1, 2000)
        val l = log()
        assertEquals(20, l.count { it == "+57" }); assertEquals(20, l.count { it == "-57" })
        assertEquals("-57", l.last()); assertFalse(st.hasRepeat())
        fx.clear()
        down("a", t = 3000); st.repeatTick(3050); st.repeatTick(3100)   // down again
        st.up(1, 3120)
        assertEquals(listOf("+57", "-57", "+57", "-57"), log())
    }

    @Test fun sharedKeyGoesDownOnceAndUpWithTheLast() {
        set("x" to Assign(Action.Key(57)))
        down("a", 1); down("x", 2)
        assertEquals(listOf("+57"), log()); fx.clear()
        st.up(1, 10); assertEquals(emptyList<String>(), log())
        st.up(2, 20); assertEquals(listOf("-57"), log())
    }

    @Test fun releaseAllLetsGoOfEverything() {
        set("l1" to Assign(Action.Key(42), Hold.TOGGLE), "y" to Assign(Action.Key(19), Hold.REPEAT))
        st.down(1, ctl.getValue("stick"), 500f, 400f, 0, 500f, 500f, 100f)
        down("b", 2)
        down("l1", 3); st.up(3, 5)
        down("y", 4)
        st.releaseAll()
        val held = HashSet<String>()
        for (e in log()) if (e.startsWith("+")) held += e.substring(1) else if (e.startsWith("-")) held -= e.substring(1)
        assertEquals(emptySet<String>(), held)
        assertFalse(st.isOn("l1")); assertFalse(st.hasRepeat())
        fx.clear(); st.up(2, 9); st.up(1, 9)
        assertEquals(emptyList<String>(), log())
    }

    @Test fun leavingEditModeWithAFingerOnTheStickSendsNothingAndDoesNotThrow() {
        st.editing = true
        st.down(1, ctl.getValue("stick"), 100f, 100f, 0, 100f, 100f, 80f)
        st.editing = false
        st.move(1, 150f, 100f, 10)
        st.up(1, 20)
        assertEquals(emptyList<String>(), log())
    }

    @Test fun shoulderRowStartsBelowTheDroppedStripOnEveryArrangement() {
        for ((w, h, tab) in listOf(Triple(1280, 800, true), Triple(915, 412, false), Triple(2000, 1000, true))) {
            val strip = PadMove.stripBox(w, tab)
            for (c in laid(w, h, tab).filter { it.id in setOf("l2", "r2") }) {
                val b = PadMove.rect(c, w, h)
                assertTrue("$w x $h ${c.id} top ${b.t} under ${strip.b}", b.t >= strip.b)
            }
        }
    }


    @Test fun editingSendsNothingButRepaintsAndFindsLongPress() {
        down("a")
        st.editing = true
        assertEquals(listOf("+57", "-57"), log())       // starting Edit mode released the key
        fx.clear()
        down("a", 2, 100, 50f, 50f); st.up(2, 130)
        assertTrue(fx.all { it == Effect.Repaint } && fx.isNotEmpty())
        fx.clear()
        down("a", 3, 1000, 50f, 50f)
        assertNull(st.longPressed(3, 1449)); assertEquals("a", st.longPressed(3, 1450))
        st.move(3, 70f, 50f, 1100)
        assertNull(st.longPressed(3, 1600))
        st.up(3, 1700)
        assertTrue(fx.all { it == Effect.Repaint })
        st.editing = false
        down("a", 4); assertEquals(listOf("+57"), log())
    }

    @Test fun storeLoadsEveryKindOfV1Line() {
        // the v1 text an older build wrote (GamePadStore is only read now, for the migration to v2)
        val text = "v1\nstick|stick||held|arrows\na|key|34|repeat|\ncombo|combo|29,42,37|toggle|\ny|mouse|273|held|\nlook|look||held|0.5"
        val m = GamePadStore.DEFAULTS + mapOf(
            "a" to Assign(Action.Key(34), Hold.REPEAT),
            "combo" to Assign(Action.Combo(listOf(29, 42, 37)), Hold.TOGGLE),
            "y" to Assign(Action.Mouse(273)),
            "stick" to Assign(stickArrows = true),
            "look" to Assign(lookSpeed = 0.5f),
        )
        val back = GamePadStore.load(text)
        assertFalse(back.foreign); assertEquals(m, back.map)
        assertEquals(GamePadStore.DEFAULTS, GamePadStore.load(null).map)
        assertEquals(GamePadStore.DEFAULTS, GamePadStore.load("v1").map)
    }

    @Test fun damagedAndInvalidLinesFallBackPerControl() {
        val text = "v1\na|key|0|held|\nb|key|9999|held|\nx|mouse|275|held|\ny|combo|29,29|held|\nzz|key|30|held|\n" +
            "l1|key|30|toggle|\nlook|look||held|3\nstart|combo|29,30,31,32,33|held|\nselect|key|abc|held|\ngarbage\nr1|key|30|bogus|"
        val m = GamePadStore.load(text).map
        val d = GamePadStore.DEFAULTS
        assertEquals(17, m.size)
        for (id in listOf("a", "b", "x", "y", "look", "start", "select", "r1")) assertEquals(id, d[id], m[id])
        assertEquals(Assign(Action.Key(30), Hold.TOGGLE), m["l1"])
    }

    @Test fun defaultsArePickableAndMatchTheDefaultSet() {
        for (a in GamePadStore.DEFAULTS.values) when (val x = a.action) {
            is Action.Key -> assertTrue(x.code in GamePadStore.PICKABLE)
            is Action.Combo -> assertTrue(x.codes.all { it in GamePadStore.PICKABLE })
            else -> {}
        }
        assertEquals(Action.Combo(listOf(29, 31)), GamePadStore.DEFAULTS["combo"]!!.action)
        assertEquals(Action.Mouse(272), GamePadStore.DEFAULTS["r2"]!!.action)
        assertFalse(0 in GamePadStore.PICKABLE)
    }

    @Test fun completeTurnsASelectionIntoAnAction() {
        val k = GamePadStore.Pick.KEYS
        assertNull(GamePadStore.complete(k, emptyList()))
        assertEquals(Action.Key(30), GamePadStore.complete(k, listOf(30)))
        assertEquals(Action.Combo(listOf(29, 42)), GamePadStore.complete(k, listOf(29, 42)))
        assertEquals(Action.Key(29), GamePadStore.complete(k, listOf(29, 29)))
        assertNull(GamePadStore.complete(k, listOf(29, 42, 30, 31, 32)))
        assertNull(GamePadStore.complete(k, listOf(9999)))
        assertEquals(Action.Mouse(273), GamePadStore.complete(GamePadStore.Pick.MOUSE, listOf(273)))
        assertNull(GamePadStore.complete(GamePadStore.Pick.MOUSE, listOf(30)))
    }


    @Test fun aNewerVersionReadsAsForeignWithTheDefaults() {
        val l = GamePadStore.load("v2\nsomething new")
        assertTrue(l.foreign); assertEquals(GamePadStore.DEFAULTS, l.map)
        assertEquals(Placement(), l.placement)
    }

    @Test fun layoutsHaveEveryControlAtLeast44dpInsideAndApart() {
        for ((w, h) in listOf(1280 to 800, 960 to 600, 960 to 412, 844 to 390, 780 to 360, 390 to 844, 360 to 780, 800 to 1280)) {
            val cs = laid(w, h, w >= 1100 && h >= 700)
            assertEquals("$w x $h", GamePadLayout.IDS.toSet(), cs.map { it.id }.toSet())
            val short = minOf(w, h).toFloat()
            class R(val id: String, val l: Float, val t: Float, val r: Float, val b: Float)
            val rs = cs.map {
                val ch = it.size * short; val cw = ch * it.aspect
                assertTrue("$w x $h ${it.id} ${cw}x$ch", cw >= 43.99f && ch >= 43.99f)
                R(it.id, it.x * w - cw / 2, it.y * h - ch / 2, it.x * w + cw / 2, it.y * h + ch / 2)
            }
            for (r in rs) assertTrue("$w x $h ${r.id} inside", r.l >= -0.5f && r.t >= -0.5f && r.r <= w + 0.5f && r.b <= h + 0.5f)
            for (i in rs.indices) for (j in i + 1 until rs.size) {
                val a = rs[i]; val b = rs[j]
                assertFalse("$w x $h ${a.id} overlaps ${b.id}", a.l < b.r - 0.5f && b.l < a.r - 0.5f && a.t < b.b - 0.5f && b.t < a.b - 0.5f)
            }
            assertEquals(Kind.STICK, cs.first { it.id == "stick" }.kind)
        }
    }

    @Test fun aHeldButtonTicksOnceAtTouchAndNotAtLift() {
        down("a", t = 0)
        assertEquals(1, fx.count { it === Effect.Tick })
        st.up(1, 1500)
        assertEquals("no tick at lift or while held", 1, fx.count { it === Effect.Tick })
        fx.clear()
        // the stick ticks when it enters a new direction, not while it rests in one
        val s = ctl.getValue("stick")
        st.down(2, s, 100f, 100f, 0, 100f, 100f, 100f)
        st.move(2, 100f, 20f, 10); st.move(2, 102f, 18f, 20)
        assertEquals(1, fx.count { it === Effect.Tick })
    }

    // --- the default places (the geometry of documents is in PadGeometryTest)

    private fun at(id: String, w: Int = 1280, h: Int = 800, tablet: Boolean = true) = laid(w, h, tablet).first { it.id == id }
    // the centre of the unit (its group, or the control itself) as fractions
    private fun unitCentre(cs: List<Control>, c: Control, w: Int, h: Int): Pair<Float, Float> {
        val ms = cs.filter { (it.group ?: it.id) == (c.group ?: c.id) }.map { PadMove.rect(it, w, h) }
        return (ms.minOf { it.l } + ms.maxOf { it.r }) / 2 / w to (ms.minOf { it.t } + ms.maxOf { it.b }) / 2 / h
    }
    private fun overlapCount(cs: List<Control>, w: Int, h: Int): Int {
        var n = 0
        for (i in cs.indices) for (j in i + 1 until cs.size) {
            if (cs[i].kind == Kind.LOOK || cs[j].kind == Kind.LOOK) continue
            if (PadMove.rect(cs[i], w, h).overlaps(PadMove.rect(cs[j], w, h))) n++
        }
        return n
    }

    @Test fun arrangementPicksByDisplayClassAndOrientation() {
        assertEquals("portrait", GamePadLayout.arrangement(true, 800, 1280))
        assertEquals("portrait", GamePadLayout.arrangement(false, 360, 780))
        assertEquals("tablet", GamePadLayout.arrangement(true, 1280, 800))
        assertEquals("tablet", GamePadLayout.arrangement(true, 700, 500))
        assertEquals("phone_land", GamePadLayout.arrangement(false, 915, 412))
    }




    @Test fun clampKeepsTheWholeBoxInsideAtEachEdge() {
        val c = at("a")
        val (l, _) = PadMove.clamp(c, -1f, 0.5f, 1280, 800)
        val (r, _) = PadMove.clamp(c, 2f, 0.5f, 1280, 800)
        val (_, t) = PadMove.clamp(c, 0.5f, -1f, 1280, 800)
        val (_, b) = PadMove.clamp(c, 0.5f, 2f, 1280, 800)
        assertEquals(0f, PadMove.rect(c, 1280, 800, l, 0.5f).l, 1e-3f)
        assertEquals(1280f, PadMove.rect(c, 1280, 800, r, 0.5f).r, 1e-3f)
        assertEquals(0f, PadMove.rect(c, 1280, 800, 0.5f, t).t, 1e-3f)
        assertEquals(800f, PadMove.rect(c, 1280, 800, 0.5f, b).b, 1e-3f)
    }


    @Test fun buttonOverTheLookAreaIsNotBlockedButTwoButtonsOverItStillBlock() {
        val cs = laid(1280, 800)
        val look = cs.first { it.id == "look" }
        assertFalse(PadGeometry.moveBlocked(cs, "select", look.x, look.y, 1280, 800, null))
        // the look area itself is not blocked by a button either
        val sel = cs.first { it.id == "select" }
        assertFalse(PadGeometry.moveBlocked(cs, "look", sel.x, sel.y, 1280, 800, null))
        val doc = PadDocs.setGeom(gp(), "tablet", "select", Geom(look.x, look.y))
        val placed = PadGeometry.controls(doc, 1280, 800, true).controls
        assertEquals(look.x, placed.first { it.id == "select" }.x, 1e-6f)
        assertTrue(PadGeometry.moveBlocked(placed, "start", look.x, look.y, 1280, 800, null))
    }

    @Test fun lookAreaGivesWayToTheStickDpadAndFaceButtonsInANarrowTabletFrame() {
        // a per-app window on the tablet (1280 x 960 px at 1.75: 731 x 549 dp) keeps the tablet arrangement
        val (w, h) = 731 to 549
        val cs = laid(w, h, true)
        val look = PadMove.rect(cs.first { it.id == "look" }, w, h)
        for (id in listOf("stick", "dpad_up", "dpad_left", "dpad_right", "dpad_down", "x", "y", "a", "b")) {
            assertFalse("look under $id", look.overlaps(PadMove.rect(cs.first { it.id == id }, w, h)))
        }
        assertTrue(look.r - look.l >= 44f && look.b - look.t >= 44f)
        // on the full tablet screen the arrangement's place is kept
        val full = PadMove.rect(laid(1691, 1056, true).first { it.id == "look" }, 1691, 1056)
        assertEquals(1691f - 600f, full.l, 0.5f); assertEquals(210f, full.t, 0.5f)
        assertEquals(1691f - 340f, full.r, 0.5f); assertEquals(410f, full.b, 0.5f)
    }

    @Test fun narrowPerAppTabletFramesHaveNoOverlapsAndKeepTheFullBoard() {
        // per-app windows on the tablet keep the tablet arrangement: the default 731 x 549 dp (1280 x 960 px at 1.75), smaller and
        // larger ones, and a sweep of landscape frames down to 540 x 400 dp
        val frames = mutableListOf(731 to 549, 640 to 480, 700 to 500, 800 to 600, 960 to 600, 1024 to 640, 1200 to 750, 1280 to 800, 1691 to 1000, 1691 to 1056)
        for (w in 540..1700 step 23) for (h in 400..1060 step 19) if (w >= h) frames += w to h
        for ((w, h) in frames) {
            val cs = laid(w, h, true)
            assertEquals("$w x $h", GamePadLayout.IDS.toSet(), cs.map { it.id }.toSet())
            val strip = PadMove.stripBox(w, true)
            for (c in cs) {
                val r = PadMove.rect(c, w, h)
                assertTrue("$w x $h ${c.id} 44 dp", r.r - r.l >= 43.99f && r.b - r.t >= 43.99f)
                assertTrue("$w x $h ${c.id} inside", r.l >= -0.5f && r.t >= -0.5f && r.r <= w + 0.5f && r.b <= h + 0.5f)
                if (c.kind != Kind.LOOK) assertFalse("$w x $h ${c.id} on the strip", r.overlaps(strip))
            }
            assertEquals("$w x $h overlaps", 0, overlapCount(cs, w, h))
            val look = PadMove.rect(cs.first { it.id == "look" }, w, h)
            for (id in listOf("stick", "dpad_up", "dpad_left", "dpad_right", "dpad_down", "x", "y", "a", "b")) {
                assertFalse("$w x $h look under $id", look.overlaps(PadMove.rect(cs.first { it.id == id }, w, h)))
            }
        }
        // the full screen keeps the arrangement's bottom row
        val (w, h) = 1691 to 1056
        val cs = laid(w, h, true)
        fun c(id: String) = PadMove.rect(cs.first { it.id == id }, w, h)
        assertEquals(w / 2f - 56f, (c("select").l + c("select").r) / 2, 0.5f)
        assertEquals(w / 2f + 56f, (c("start").l + c("start").r) / 2, 0.5f)
        // raised clear of XFCE's dock (GamePadLayout.TABLET_DOCK_DP)
        assertEquals(h - GamePadLayout.TABLET_DOCK_DP - 22f, (c("select").t + c("select").b) / 2, 0.5f)
        assertEquals(w - 330f, c("combo").r, 0.5f); assertEquals(h - GamePadLayout.TABLET_DOCK_DP, c("combo").b, 0.5f)
        // the default per-app window keeps the arrangement's sizes (scale 1)
        assertEquals(200f, PadMove.rect(laid(731, 549, true).first { it.id == "stick" }, 731, 549).let { it.r - it.l }, 0.5f)
    }

    @Test fun defaultsOfAllThreeArrangementsAreNotBlocked() {
        for ((w, h, tab) in listOf(Triple(1280, 800, true), Triple(731, 549, true), Triple(640, 480, true), Triple(915, 412, false), Triple(390, 844, false), Triple(800, 1280, true))) {
            val cs = laid(w, h, tab)
            val strip = PadMove.stripBox(w, tab)
            // a group member is checked as its unit (the group moves as one)
            for (c in cs) {
                val (ux, uy) = unitCentre(cs, c, w, h)
                assertFalse("$w x $h ${c.id}", PadGeometry.moveBlocked(cs, c.group ?: c.id, ux, uy, w, h, strip))
            }
        }
    }







    @Test fun placementLinesLoadTwoArrangementsTwoHiddenAndCommaLocale() {
        val p = Placement(
            mapOf("tablet" to mapOf("a" to (0.1234f to 0.5f)), "portrait" to mapOf("look" to (0.25f to 0.75f))),
            setOf("x", "combo"),
        )
        val old = java.util.Locale.getDefault()
        try {
            java.util.Locale.setDefault(java.util.Locale.GERMANY)
            val back = GamePadStore.load("v1\n@pos|tablet|a|0.1234|0.5000\n@pos|portrait|look|0.2500|0.7500\n@hide|x\n@hide|combo")
            assertEquals(p, back.placement)
            assertEquals(GamePadStore.DEFAULTS, back.map)
        } finally { java.util.Locale.setDefault(old) }
    }

    @Test fun badPlacementLinesAreSkippedAndAssignmentsStillLoad() {
        val text = "v1\na|key|34|held|\n" +
            "@pos|nowhere|a|0.1|0.1\n@pos|tablet|nobody|0.1|0.1\n@pos|tablet|a|1.5|0.1\n@pos|tablet|a|x|0.1\n@pos|tablet|a|0.1\n@hide|nobody\n@hide\n@pos|tablet|b|0.2|0.3\n@hide|y"
        val l = GamePadStore.load(text)
        assertEquals(Placement(mapOf("tablet" to mapOf("b" to (0.2f to 0.3f))), setOf("y")), l.placement)
        assertEquals(Action.Key(34), l.map["a"]!!.action)
    }

}
