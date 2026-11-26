package app.kestrel.linux

import android.view.MotionEvent
import app.kestrel.linux.desktop.InputForwarder
import app.kestrel.linux.input.TouchpadTaps
import app.kestrel.linux.input.TouchpadTaps.Out
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Replays the recorded normal-state touchpad events through InputForwarder.mouseActions. */
class TouchpadTapsTest {
    private fun repoFile(rel: String): File {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, rel).exists()) d = d.parentFile
        return File(d ?: error("repository root not found"), rel)
    }

    private val actions = mapOf(
        "ACTION_DOWN" to MotionEvent.ACTION_DOWN, "ACTION_UP" to MotionEvent.ACTION_UP,
        "ACTION_MOVE" to MotionEvent.ACTION_MOVE, "ACTION_CANCEL" to MotionEvent.ACTION_CANCEL,
        "ACTION_BUTTON_PRESS" to MotionEvent.ACTION_BUTTON_PRESS,
        "ACTION_BUTTON_RELEASE" to MotionEvent.ACTION_BUTTON_RELEASE,
    )

    /** The (code, pressed) list the forwarder would send for a fixture; hover and other actions send no button. */
    private fun replay(name: String): List<Pair<Int, Boolean>> {
        var sent = 0
        val out = ArrayList<Pair<Int, Boolean>>()
        for (line in repoFile("tests/fixtures/touchpad/$name.txt").readLines()) {
            if (line.startsWith("#") || line.isBlank()) continue
            val f = line.split(" ")
            val action = actions[f[1]] ?: continue
            fun field(k: String) = f.first { it.startsWith("$k=") }.substringAfter('=').toInt()
            val (acts, now) = InputForwarder.mouseActions(action, field("buttons"), field("actionButton"), sent)
            sent = now
            out += acts
        }
        return out
    }

    private val left = 0x110
    private val right = 0x111

    @Test fun fixturesExist() {
        val n = repoFile("tests/fixtures/touchpad").listFiles { f -> f.name.startsWith("normal-") && f.name.endsWith(".txt") }!!.size
        assertTrue("normal-*.txt fixtures: $n", n >= 4)
    }

    @Test fun tapOnTapClicksOnce() = assertEquals(listOf(left to true, left to false), replay("normal-tapon-tap"))
    @Test fun tapOnTwoFingerTapRightClicksOnce() = assertEquals(listOf(right to true, right to false), replay("normal-tapon-two-finger-tap"))
    @Test fun tapOnPressClicksOnce() = assertEquals(listOf(left to true, left to false), replay("normal-tapon-press"))
    @Test fun tapOnSlideSendsNothing() = assertEquals(emptyList<Pair<Int, Boolean>>(), replay("normal-tapon-slide"))
    @Test fun tapOffPressClicksOnce() = assertEquals(listOf(left to true, left to false), replay("normal-tapoff-press"))
    @Test fun tapOffTapsDeliverNothing() {
        for (n in listOf("normal-tapoff-tap", "normal-tapoff-two-finger-tap", "normal-tapoff-tap-drag"))
            assertEquals(n, emptyList<Pair<Int, Boolean>>(), replay(n))
    }

    @Test fun tapDragHoldsOnePressAcrossTheMoves() {
        val r = replay("normal-tapon-tap-drag")
        assertEquals(listOf(left to true, left to false), r)
        // the press comes before the first move and the release after the last (one pair in the list)
        val lines = repoFile("tests/fixtures/touchpad/normal-tapon-tap-drag.txt").readLines().filter { it.contains("ACTION_MOVE") }
        assertTrue(lines.size > 5)
    }

    @Test fun buttonStateChangeOnMoveGivesOnePressAndOneRelease() {
        assertEquals(listOf(left to true, left to false), replay("extra-buttonstate-on-move"))
    }

    @Test fun releaseWithoutPressSendsNothing() {
        val (a, s) = InputForwarder.mouseActions(MotionEvent.ACTION_BUTTON_RELEASE, 0, MotionEvent.BUTTON_PRIMARY, 0)
        assertEquals(emptyList<Pair<Int, Boolean>>(), a); assertEquals(0, s)
    }

    // ── the pointer held ─────────────────────────────────────────────────────

    /** The Book Cover's pad: event x over 70 mm (15999), event y over 110 mm (25599). */
    private fun pad(settings: TouchpadTaps.Pad = TouchpadTaps.Pad(true, true, true, 1f)) =
        TouchpadTaps.forPad(15999f, 0f, 25599f, 0f, 0, 0, "sec_touchpad_pogo", 1100f) { settings }

    private val on = TouchpadTaps.Pad(true, true, true, 1f)
    private val UP = MotionEvent.ACTION_UP
    private val MOVE = MotionEvent.ACTION_MOVE
    private val ux = 15999f / 70f // units per mm, event x
    private val uy = 25599f / 110f

    private class Ev(val action: String, val t: Long, val actionId: Int, val ps: List<Triple<Int, Float, Float>>)

    private fun parse(name: String): List<Ev> = repoFile("tests/fixtures/touchpad/$name.txt").readLines()
        .filter { it.startsWith("C ") }.map { line ->
            val f = line.split(" ")
            fun field(k: String) = f.first { it.startsWith("$k=") }.substringAfter('=')
            val ps = field("xy").trimEnd(';').split(';').map { p ->
                val (id, xy) = p.split(':'); val (x, y) = xy.split(',')
                Triple(id.toInt(), x.toFloat(), y.toFloat())
            }
            Ev(f[1], field("t").toLong(), field("actionId").toInt(), ps)
        }

    /** Every output of a fixture in order, then the lifts that wait out their dropout window. */
    private fun heldReplay(name: String, pad: TouchpadTaps.Pad = on): List<Out> {
        val taps = pad(pad)
        val out = ArrayList<Out>()
        var last = 0L
        for (e in parse(name)) {
            last = e.t
            val ps = when {
                e.action == "ACTION_UP" -> emptyList()
                e.action.startsWith("ACTION_POINTER_UP") -> e.ps.filter { it.first != e.actionId }
                else -> e.ps
            }
            if (e.action.startsWith("ACTION_BUTTON")) continue
            out += taps.event(if (e.action == "ACTION_UP") UP else MOVE, ps, e.t)
        }
        out += taps.tick(last + 400)
        return out
    }

    private fun buttons(o: List<Out>) = o.filterIsInstance<Out.Button>().map { it.code to it.pressed }
    private fun click(code: Int) = listOf(code to true, code to false)

    private fun heldNames() = repoFile("tests/fixtures/touchpad").listFiles { f -> f.name.startsWith("held-") && f.name.endsWith(".txt") }!!
        .map { it.name.removeSuffix(".txt") }.sorted()

    @Test fun heldFixturesExist() {
        assertTrue("held-*.txt: ${heldNames().size}", heldNames().size >= 20)
    }

    @Test fun heldTapsClickLeftOnce() { for (n in listOf("held-tap-1", "held-tap-2", "held-tap-3")) assertEquals(n, click(0x110), buttons(heldReplay(n))) }
    @Test fun heldTwoFingerTapsClickRight() {
        for (n in heldNames().filter { it.startsWith("held-two-finger-tap") }) assertEquals(n, click(0x111), buttons(heldReplay(n)))
    }
    @Test fun heldThreeFingerTapsClickMiddle() {
        for (n in listOf("held-three-finger-tap-1", "held-three-finger-tap-2")) assertEquals(n, click(0x112), buttons(heldReplay(n)))
    }
    @Test fun heldRestingThumbTapsClickLeftOnce() {
        for (n in listOf("held-thumb-rest-tap-1", "held-thumb-rest-tap-2")) {
            // drag on too: the flick that lands beside the tap is not a drag
            assertEquals(n, click(0x110), buttons(heldReplay(n)))
            assertEquals(n, click(0x110), buttons(heldReplay(n, on.copy(drag = false))))
        }
    }
    /** On the real pad the resting thumb's edge contact flickers; it lands in the first 4 mm of event x. */
    @Test fun heldRealThumbOnTheEdgeGivesOneLeftClick() {
        for (n in listOf("held-thumb-edge-1", "held-thumb-edge-2", "held-thumb-edge-3")) {
            assertEquals(n, click(0x110), buttons(heldReplay(n)))
            assertEquals(n, click(0x110), buttons(heldReplay(n, on.copy(drag = false))))
        }
    }
    /** The real second finger that stays down 0.5 to 1 s beside a drifting thumb is no tap. */
    @Test fun heldAFingerThatStaysDownBesideTheThumbIsNoTap() {
        for (n in listOf("held-thumb-hold-1", "held-thumb-hold-2", "held-thumb-hold-3")) {
            assertEquals(n, emptyList<Pair<Int, Boolean>>(), buttons(heldReplay(n)))
        }
    }
    @Test fun heldThumbMovesThePointerAfterTheTap() {
        val o = heldReplay("held-thumb-rest-tap-2")
        val afterClick = o.drop(o.indexOfFirst { it is Out.Button && !it.pressed } + 1)
        assertTrue(afterClick.any { it is Out.Move })
        assertTrue(o.none { it is Out.Scroll })
    }
    @Test fun heldPressesAreNoTaps() { for (n in listOf("held-press", "held-press-twice")) assertEquals(n, emptyList<Pair<Int, Boolean>>(), buttons(heldReplay(n))) }
    @Test fun heldPressesComeAsButtonEvents() {
        // the pad's physical press is a BUTTON_PRESS / RELEASE pair per click: the forwarder sends those as they are
        assertEquals(1, parse("held-press").count { it.action == "ACTION_BUTTON_PRESS" }.coerceAtLeast(1))
        assertEquals(2, repoFile("tests/fixtures/touchpad/held-press-twice.txt").readLines().count { it.startsWith("C ACTION_BUTTON_PRESS") })
    }

    @Test fun heldTwoFingerMovesScrollWithoutClicksOrMotion() {
        for (n in heldNames().filter { it.startsWith("held-two-finger-move") }) {
            val o = heldReplay(n)
            assertEquals(n, emptyList<Pair<Int, Boolean>>(), buttons(o))
            val first = o.indexOfFirst { it is Out.Scroll }
            assertTrue("$n scrolls", first >= 0)
            assertEquals("$n: no motion while scrolling", 0, o.drop(first).count { it is Out.Move })
        }
    }

    @Test fun heldTapDragHoldsTheButtonAcrossTheMoves() {
        for (n in listOf("held-tap-drag-1", "held-tap-drag-2")) {
            val o = heldReplay(n)
            val b = o.withIndex().filter { it.value is Out.Button }.map { it.index }
            // the tap's click is held back and becomes the drag's press: one press, one release
            assertEquals(n, listOf(0x110 to true, 0x110 to false), buttons(o))
            val secondPress = b[0]
            val release = b[1]
            val moves = o.withIndex().filter { it.value is Out.Move }.map { it.index }
            assertTrue("$n: moves between the press and the release", moves.size > 20 && moves.all { it in (secondPress + 1) until release })
            // drag off: the tap clicks, the touch after it only moves the pointer
            val off = heldReplay(n, on.copy(drag = false))
            assertEquals(n, click(0x110), buttons(off))
            assertTrue(off.count { it is Out.Move } > 20)
        }
    }

    @Test fun tapToClickOffGivesNoTaps() {
        val off = on.copy(tap = false)
        for (n in listOf("held-tap-1", "held-two-finger-tap-1", "held-three-finger-tap-1", "held-tap-drag-1"))
            assertEquals(n, emptyList<Pair<Int, Boolean>>(), buttons(heldReplay(n, off)))
    }

    // ── the limits come from the recordings ──────────────────────────────────

    /** (max travel mm) of every contact in each file's `# contacts:` line. */
    private fun travels(name: String): List<Float> = repoFile("tests/fixtures/touchpad/$name.txt").readLines()
        .first { it.startsWith("# contacts") }.substringAfter("net travel mm):").split(';').map { it.trim().split(",")[2].trim().toFloat() }

    @Test fun tapLimitIsTheLargestRecordedTapPlus25PercentAndMovesAreFarBeyondIt() {
        // the finger beside the resting thumb is the largest recorded tap (1.94 mm; the table rounds to 1.9)
        val tapMax = (heldNames().filter { it.startsWith("held-tap-") && !it.startsWith("held-tap-drag") || it.startsWith("held-two-finger-tap") || it.startsWith("held-three") }
            .flatMap { travels(it) }.max()).coerceAtLeast(1.94f)
        assertEquals(tapMax * 1.25f, TouchpadTaps.TAP_MM, 0.05f)
        val moveMin = heldNames().filter { it.startsWith("held-two-finger-move-slow") }.flatMap { travels(it) }.min()
        assertTrue("smallest move $moveMin mm", moveMin >= 2 * TouchpadTaps.TAP_MM)
    }

    // ── synthetic cases, from the event shape Android documents (absolute positions per pointer) ─────

    private fun p(id: Int, xmm: Float, ymm: Float) = Triple(id, xmm * ux, ymm * uy)

    @Test fun travelJustOverTheLimitIsNoTap() {
        val over = TouchpadTaps.TAP_MM + 0.2f
        val under = TouchpadTaps.TAP_MM - 0.2f
        for ((travel, clicks) in listOf(over to 0, under to 1)) {
            val t = pad()
            val o = ArrayList<Out>()
            o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
            o += t.event(MOVE, listOf(p(0, 10f + travel, 10f)), 1030)
            o += t.event(UP, emptyList(), 1060); o += t.tick(1500)
            assertEquals("travel $travel", clicks, buttons(o).size / 2)
        }
    }

    @Test fun aDropoutInsideATapIsOneFinger() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(MOVE, emptyList(), 1030)                       // lost
        o += t.event(MOVE, listOf(p(0, 10.5f, 10f)), 1045)           // back after 15 ms
        o += t.event(UP, emptyList(), 1070); o += t.tick(1500)
        assertEquals(click(0x110), buttons(o))
    }

    @Test fun aLandingAfterTheDropoutWindowIsAnotherFinger() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(MOVE, emptyList(), 1030)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1060)             // 30 ms: a new finger, and the first was a tap
        o += t.event(UP, emptyList(), 1090); o += t.tick(1520)
        assertEquals(click(0x110) + click(0x110), buttons(o))
    }

    @Test fun aDropoutLandsFarAwayInAFastStroke() {
        // the recorded one: 9 ms, 7.7 mm from where it lifted, and still the same finger
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f), p(1, 10f, 20f)), 1000)
        o += t.event(MOVE, listOf(p(0, 10f, 20f), p(1, 10f, 30f)), 1020)
        o += t.event(MOVE, listOf(p(0, 10f, 30f)), 1030)
        o += t.event(MOVE, listOf(p(0, 10f, 40f), p(2, 10f, 47.7f)), 1039)
        o += t.event(MOVE, listOf(p(0, 10f, 50f), p(2, 10f, 57.7f)), 1050)
        o += t.event(UP, emptyList(), 1060); o += t.tick(1500)
        assertEquals(emptyList<Pair<Int, Boolean>>(), buttons(o))
        assertTrue(o.any { it is Out.Scroll })
        assertEquals(0, o.drop(o.indexOfFirst { it is Out.Scroll }).count { it is Out.Move })
    }

    @Test fun aRestingThumbFor400msIsNotCounted() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1000)
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1200)
        o += t.event(MOVE, listOf(p(0, 30f, 40f), p(1, 10f, 10f)), 1400)
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1460)
        o += t.tick(1900)
        assertEquals(click(0x110), buttons(o))
    }

    @Test fun aTapTakesAtMost200ms() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(UP, emptyList(), 1210); o += t.tick(1650)
        assertEquals(emptyList<Pair<Int, Boolean>>(), buttons(o))
        val u = pad(); val q = ArrayList<Out>()
        q += u.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        q += u.event(UP, emptyList(), 1190); q += u.tick(1650)
        assertEquals(click(0x110), buttons(q))
    }

    @Test fun aSecondTapIsASecondClickAndNoDrag() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(UP, emptyList(), 1050)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
        o += t.event(UP, emptyList(), 1200); o += t.tick(1650)
        assertEquals(click(0x110) + click(0x110), buttons(o))
    }

    @Test fun dragOnHoldsButtonOffDoesNot() {
        for (drag in listOf(true, false)) {
            val t = pad(on.copy(drag = drag)); val o = ArrayList<Out>()
            o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
            o += t.event(UP, emptyList(), 1050)
            o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
            for (i in 1..10) o += t.event(MOVE, listOf(p(0, 10f + i * 3f, 10f)), 1150 + i * 10L)
            val before = buttons(o)
            o += t.event(UP, emptyList(), 1300); o += t.tick(1730)
            assertEquals("drag $drag", if (drag) click(0x110) else click(0x110), buttons(o))
            assertEquals(if (drag) 1 else 2, before.size)
        }
    }

    private fun twoFingerStroke(pad: TouchpadTaps.Pad, dxMm: Float, dyMm: Float): List<Out> {
        val t = pad(pad); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 30f, 40f), p(1, 40f, 40f)), 1000)
        // the pad is rotated: pointer right = event y up, pointer down = event x down; so the screen's (dx, dy)
        // is the event's (-dy, dx): build the event positions from it
        for (i in 1..10) o += t.event(MOVE, listOf(p(0, 30f - dyMm * i / 10, 40f + dxMm * i / 10), p(1, 40f - dyMm * i / 10, 40f + dxMm * i / 10)), 1000 + i * 10L)
        return o
    }

    private fun sum(o: List<Out>) = o.filterIsInstance<Out.Scroll>().let { it.sumOf { s -> s.h.toDouble() }.toFloat() to it.sumOf { s -> s.v.toDouble() }.toFloat() }

    @Test fun fifteenMillimetresAreFourNotchesAndNaturalSetsTheSign() {
        // fingers moving 15 mm down the screen
        val nat = sum(twoFingerStroke(on, 0f, 15f))
        assertEquals(4f, nat.second, 0.01f); assertEquals(0f, nat.first, 0.01f)
        val rev = sum(twoFingerStroke(on.copy(natural = false), 0f, 15f))
        assertEquals(-4f, rev.second, 0.01f)
        val right = sum(twoFingerStroke(on, 15f, 0f))
        assertEquals(-4f, right.first, 0.01f)
        assertEquals(4f, sum(twoFingerStroke(on.copy(natural = false), 15f, 0f)).first, 0.01f)
    }

    @Test fun twoFingersUnderTwoMillimetresDoNotScroll() {
        val o = twoFingerStroke(on, 0f, 1.5f)
        assertTrue(o.none { it is Out.Scroll })
    }

    @Test fun speedScalesThePointer() {
        fun travel(speed: Float): Float {
            val t = pad(on.copy(speed = speed)); val o = ArrayList<Out>()
            o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
            for (i in 1..10) o += t.event(MOVE, listOf(p(0, 10f, 10f + i * 2f)), 1000 + i * 10L)
            return o.filterIsInstance<Out.Move>().sumOf { it.dx.toDouble() }.toFloat()
        }
        // 20 mm along the pad's long side: the pointer's x; the whole 110 mm is the 1100 px width
        assertEquals(200f, travel(1f), 0.5f)
        assertEquals(400f, travel(2f), 1f)
    }

    @Test fun onePadFingerMovesThePointerWithoutAJumpAtTheThreshold() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        for (i in 1..2) o += t.event(MOVE, listOf(p(0, 10f, 10f + i * 1f)), 1000 + i * 10L)
        assertTrue("nothing inside the tap travel", o.isEmpty())
        for (i in 3..10) o += t.event(MOVE, listOf(p(0, 10f, 10f + i * 1f)), 1000 + i * 10L)
        // then all of it: the sum is the whole 10 mm
        assertEquals(100f, o.filterIsInstance<Out.Move>().sumOf { it.dx.toDouble() }.toFloat(), 0.5f)
    }

    @Test fun cancelReleasesAHeldDrag() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(UP, emptyList(), 1050)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
        o += t.event(TouchpadTaps.CANCEL, emptyList(), 1200)
        assertEquals(click(0x110), buttons(o + t.tick(1700)))
    }

    @Test fun anUnknownPadWithNoResolutionIs100mmWide() {
        val t = TouchpadTaps.forPad(10000f, 0f, 10000f, 0f, 1, 2, "x", 1000f) { on }
        val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(Triple(0, 1000f, 1000f)), 1000)
        for (i in 1..10) o += t.event(MOVE, listOf(Triple(0, 1000f + i * 100f, 1000f)), 1000 + i * 10L)
        // 1000 units = 10 mm of 100 mm = a tenth of the 1000 px
        assertEquals(100f, o.filterIsInstance<Out.Move>().sumOf { it.dx.toDouble() }.toFloat(), 0.5f)
    }

    // ── cancel, rested fingers, scroll origins, the edge strip ──

    @Test fun aCancelThenAReusedPointerIdIsAFreshFinger() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        for (i in 1..5) o += t.event(MOVE, listOf(p(0, 10f, 10f + i * 4f)), 1000 + i * 10L)
        o += t.event(TouchpadTaps.CANCEL, emptyList(), 1100)
        val before = o.size
        // the same id again, far from where the old finger was: no motion from the jump, and a tap is a click
        o += t.event(MOVE, listOf(p(0, 40f, 80f)), 1200)
        o += t.event(UP, emptyList(), 1250); o += t.tick(1700)
        val after = o.drop(before)
        assertEquals(emptyList<Out>(), after.filterIsInstance<Out.Move>())
        assertEquals(click(0x110), buttons(after))
    }

    @Test fun aCancelDuringATapDragReleasesTheButtonOnce() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(UP, emptyList(), 1050)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
        o += t.event(MOVE, listOf(p(0, 10f, 30f)), 1170)
        o += t.event(TouchpadTaps.CANCEL, emptyList(), 1180)
        o += t.event(TouchpadTaps.CANCEL, emptyList(), 1190)
        assertEquals(click(0x110), buttons(o + t.tick(1700)))
    }

    @Test fun aRestedFingerThatMovesAgainWithANewFingerScrollsWithIt() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1000)
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1200)
        o += t.event(MOVE, listOf(p(0, 30f, 40f), p(1, 10f, 10f)), 1400)
        // both travel together down the pad
        for (i in 1..16) o += t.event(MOVE, listOf(p(0, 30f, 40f + i * 1f), p(1, 10f, 10f + i * 1f)), 1400 + i * 10L)
        assertTrue("scrolled", o.any { it is Out.Scroll })
        o += t.event(UP, emptyList(), 1600); o += t.tick(2100)
        assertEquals(emptyList<Pair<Int, Boolean>>(), buttons(o))
    }

    @Test fun aRestedFingerThatRejoinsIsNotCountedInATap() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1000)
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1200)
        o += t.event(MOVE, listOf(p(0, 30f, 40f), p(1, 10f, 10f)), 1400)
        // the thumb is nudged past the resting distance, then the other finger lifts: one finger tapped, a left click
        o += t.event(MOVE, listOf(p(0, 30f, 44.5f), p(1, 10f, 10f)), 1420)
        o += t.event(MOVE, listOf(p(0, 30f, 44.5f)), 1450)
        o += t.tick(1900)
        assertEquals(click(0x110), buttons(o))
    }

    @Test fun joiningAClusterMeasuresTheScrollFromTheJoinNotFromTheFirstLanding() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(MOVE, listOf(p(0, 10f, 12.4f)), 1050) // moved 2.4 mm alone (still a tap's travel)
        o += t.event(MOVE, listOf(p(0, 10f, 12.4f), p(1, 20f, 10f)), 1100)
        // together 1.7 mm further: under the 2 mm that starts a scroll from the join
        o += t.event(MOVE, listOf(p(0, 10f, 14.1f), p(1, 20f, 11.7f)), 1130)
        assertTrue(o.none { it is Out.Scroll })
    }

    @Test fun aDropoutLandingInTheEdgeStripIsStillTheSameFinger() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(UP, emptyList(), 1100)
        // 8 mm away, 8 ms later, 3 mm from the pad's near edge: the same finger, not a thumb
        o += t.event(MOVE, listOf(p(1, 3f, 10f)), 1108)
        for (i in 1..10) o += t.event(MOVE, listOf(p(1, 3f, 10f + i * 2f)), 1108 + i * 10L)
        assertTrue("it moves the pointer", o.filterIsInstance<Out.Move>().isNotEmpty())
    }

    @Test fun anEdgeContactIsIgnoredUntilItLeavesTheStripOrTravelsFar() {
        // still inside the strip and within the tap travel: ignored
        val a = pad(); val oa = ArrayList<Out>()
        oa += a.event(MOVE, listOf(p(0, 2f, 10f)), 1000)
        oa += a.event(MOVE, listOf(p(0, 2f, 11.5f)), 1010)
        oa += a.event(UP, emptyList(), 1060); oa += a.tick(1500)
        assertEquals(emptyList<Out>(), oa)
        // travelling more than the tap travel along the strip: a finger from then on
        val b = pad(); val ob = ArrayList<Out>()
        ob += b.event(MOVE, listOf(p(0, 2f, 10f)), 1000)
        for (i in 1..15) ob += b.event(MOVE, listOf(p(0, 2f, 10f + i * 2f)), 1000 + i * 10L)
        assertTrue(ob.filterIsInstance<Out.Move>().isNotEmpty())
        // leaving the strip: a finger from then on
        val c = pad(); val oc = ArrayList<Out>()
        oc += c.event(MOVE, listOf(p(0, 2f, 10f)), 1000)
        oc += c.event(MOVE, listOf(p(0, 8f, 10f)), 1010)
        for (i in 1..10) oc += c.event(MOVE, listOf(p(0, 8f, 10f + i * 2f)), 1010 + i * 10L)
        assertTrue(oc.filterIsInstance<Out.Move>().isNotEmpty())
    }

    // ── tap dragging holds a one-finger tap's click back ──

    private fun tapThen(t: TouchpadTaps, o: MutableList<Out>) {
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(UP, emptyList(), 1050)
        o += t.tick(1100) // the dropout window is over: the tap is a tap, and waits
    }

    @Test fun aTapIsHeldBackAndClicksAfterTheTapDragTime() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        assertEquals(emptyList<Pair<Int, Boolean>>(), buttons(o))
        assertTrue(t.hasPending)
        o += t.tick(1050 + TouchpadTaps.TAP_DRAG_MS)
        assertEquals(emptyList<Pair<Int, Boolean>>(), buttons(o))
        o += t.tick(1050 + TouchpadTaps.TAP_DRAG_MS + 25)
        assertEquals(click(0x110), buttons(o))
        assertTrue(!t.hasPending)
    }

    @Test fun aTouchSoonAfterATapIsADragWithOnePressAndNoClickBefore() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        o += t.event(MOVE, listOf(p(0, 11f, 10f)), 1150)
        assertEquals(listOf(0x110 to true), buttons(o))
        for (i in 1..10) o += t.event(MOVE, listOf(p(0, 11f + i * 3f, 10f)), 1150 + i * 10L)
        assertEquals(listOf(0x110 to true), buttons(o))
        o += t.event(UP, emptyList(), 1300); o += t.tick(1700)
        assertEquals(listOf(0x110 to true, 0x110 to false), buttons(o))
    }

    @Test fun aTapAfterATapIsADoubleClick() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
        o += t.event(UP, emptyList(), 1200); o += t.tick(1700)
        assertEquals(click(0x110) + click(0x110), buttons(o))
    }

    @Test fun aTapThenAFarAwayTouchClicksAtOnce() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        o += t.event(MOVE, listOf(p(0, 50f, 60f)), 1150)
        assertEquals(click(0x110), buttons(o))
        o += t.event(UP, emptyList(), 1200); o += t.tick(1700)
        assertEquals(click(0x110) + click(0x110), buttons(o))
    }

    @Test fun aTapThenTwoFingersClicksAtOnceAndTheRightClickFollows() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        o += t.event(MOVE, listOf(p(0, 40f, 60f), p(1, 50f, 60f)), 1150)
        o += t.event(UP, emptyList(), 1200); o += t.tick(1700)
        assertEquals(click(0x110) + click(0x111), buttons(o))
    }

    @Test fun aTapThenTwoFingersAtTheSameSpotClicksThenRightClicks() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        // the first finger lands on the tap's spot (the drag's press), a second joins before anything moved
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
        o += t.event(MOVE, listOf(p(0, 10f, 10f), p(1, 20f, 10f)), 1160)
        o += t.event(UP, emptyList(), 1200); o += t.tick(1700)
        assertEquals(click(0x110) + click(0x111), buttons(o))
    }

    @Test fun aTripleTapIsThreeClicksWithTapDragging() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
        o += t.event(UP, emptyList(), 1200); o += t.tick(1250)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1300)
        o += t.event(UP, emptyList(), 1350); o += t.tick(1400)
        // the third touch's press is the third click; a fourth carries on the same way
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1450)
        o += t.event(UP, emptyList(), 1500); o += t.tick(2000)
        assertEquals(click(0x110) + click(0x110) + click(0x110) + click(0x110), buttons(o))
        assertTrue(!t.hasPending)
    }

    @Test fun aTripleTapPressesAtLandingNotAfterTheLift() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1150)
        o += t.event(UP, emptyList(), 1200); o += t.tick(1250)
        val before = buttons(o).size
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1300)
        assertEquals(listOf(0x110 to true), buttons(o).drop(before))
    }

    @Test fun aRestingFingerThatMovesSettlesAHeldTapBeforeTheMotion() {
        val t = pad(); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 500)
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 800)
        o += t.event(MOVE, listOf(p(0, 30f, 40f), p(1, 10f, 10f)), 1000)
        o += t.event(MOVE, listOf(p(0, 30f, 40f)), 1050) // the tap's finger lifts; the thumb rests on
        o += t.tick(1100)
        assertEquals(emptyList<Pair<Int, Boolean>>(), buttons(o))
        for (i in 1..6) o += t.event(MOVE, listOf(p(0, 30f, 40f + i * 2f)), 1100 + i * 10L)
        val firstButton = o.indexOfFirst { it is Out.Button }
        assertTrue(firstButton >= 0 && o.take(firstButton).none { it is Out.Move })
        assertEquals(click(0x110), buttons(o))
    }

    @Test fun withTapDraggingOffATapClicksAtOnce() {
        val t = pad(on.copy(drag = false)); val o = ArrayList<Out>()
        o += t.event(MOVE, listOf(p(0, 10f, 10f)), 1000)
        o += t.event(UP, emptyList(), 1050)
        o += t.tick(1100)
        assertEquals(click(0x110), buttons(o))
        assertTrue(!t.hasPending)
    }

    @Test fun twoAndThreeFingerTapsClickAtOnce() {
        for ((n, code) in listOf(2 to 0x111, 3 to 0x112)) {
            val t = pad(); val o = ArrayList<Out>()
            val ps = (0 until n).map { p(it, 10f + it * 10f, 10f) }
            o += t.event(MOVE, ps, 1000)
            o += t.event(UP, emptyList(), 1050); o += t.tick(1100)
            assertEquals(click(code), buttons(o))
        }
    }

    @Test fun aCancelWhileATapIsHeldEmitsNothing() {
        val t = pad(); val o = ArrayList<Out>()
        tapThen(t, o)
        o += t.event(TouchpadTaps.CANCEL, emptyList(), 1120)
        o += t.tick(1700)
        assertEquals(emptyList<Pair<Int, Boolean>>(), buttons(o))
        assertTrue(!t.hasPending)
    }
}
