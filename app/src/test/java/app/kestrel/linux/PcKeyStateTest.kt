package app.kestrel.linux

import app.kestrel.linux.input.Fn
import app.kestrel.linux.input.PcKey
import app.kestrel.linux.input.PcKeyState
import app.kestrel.linux.input.PcLayouts
import app.kestrel.linux.input.Role
import app.kestrel.linux.input.StickyMods
import app.kestrel.linux.input.StickyModsFor
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/** What touches on the PC keyboard send to Linux, as exact sequences; modifiers go through the real [StickyMods]. */
class PcKeyStateTest {
    private val sent = mutableListOf<Pair<Int, Boolean>>()
    private lateinit var s: PcKeyState

    private val ctrl = PcKey(29, role = Role.MODIFIER)
    private val shift = PcKey(42, role = Role.MODIFIER)
    private val alt = PcKey(56, role = Role.MODIFIER)
    private val fn = PcKey(0, role = Role.FN)
    private val c = PcKey(46)
    private val v = PcKey(47)
    private val w = PcKey(17)
    private val tab = PcKey(15)
    private val space = PcKey(57)
    private val one = PcKey(2, fn = Fn(59))
    private val two = PcKey(3, fn = Fn(60))
    private val lbrace = PcKey(26, fn = Fn(26, shift = true))
    private val rbrace = PcKey(27, fn = Fn(27, shift = true))
    private val colon = PcKey(39, fn = Fn(39, shift = true))
    private val quote = PcKey(40, fn = Fn(40))
    private val phoneShift = PcLayouts.PHONE.blocks[0].rows[5][0]

    @Before fun setUp() {
        sent.clear()
        StickyMods.sender = { _, code, d -> sent += code to d }
        s = PcKeyState({ code, d -> sent += code to d }, StickyModsFor(0), { 0L })
    }

    @After fun tearDown() { s.releaseAll(); StickyMods.releaseAll(); StickyMods.sender = { _, _, _ -> }; StickyMods.listeners.clear() }

    private fun tap(p: Int, k: PcKey, at: Long, len: Long = 50) { s.down(p, k, at); s.up(p, at + len) }
    private fun d(code: Int) = code to true
    private fun u(code: Int) = code to false

    @Test fun tapCtrlThenC() {
        tap(0, ctrl, 0)
        assertEquals(1, StickyMods.state(29))
        tap(0, c, 500)
        assertEquals(listOf(d(29), d(46), u(46), u(29)), sent)
    }

    @Test fun tapWaitTapReleases() {
        tap(0, ctrl, 0)
        tap(0, ctrl, 1000)
        assertEquals(listOf(d(29), u(29)), sent)
    }

    @Test fun doubleTapLocks() {
        tap(0, ctrl, 0)
        tap(0, ctrl, 150)
        assertEquals(2, StickyMods.state(29))
        tap(0, c, 1000); tap(0, v, 1200)
        tap(0, ctrl, 2000)
        assertEquals(listOf(d(29), d(46), u(46), d(47), u(47), u(29)), sent)
    }

    @Test fun aLongShiftHoldIsPlain() {
        s.down(0, shift, 0); s.up(0, 2000)
        tap(0, PcKey(30), 2100)
        assertEquals(listOf(d(42), u(42), d(30), u(30)), sent)
        assertEquals(0, StickyMods.state(42))
    }

    @Test fun altHeldWhileTabIsTappedThreeTimes() {
        s.down(0, alt, 0)
        for (i in 0 until 3) tap(1, tab, 100L + i * 100)
        s.up(0, 600)
        assertEquals(listOf(d(56), d(15), u(15), d(15), u(15), d(15), u(15), u(56)), sent)
        assertEquals(0, StickyMods.state(56))
    }

    @Test fun wShiftSpaceHeldAndLiftedInOrder() {
        s.down(0, w, 0); s.down(1, shift, 100); s.down(2, space, 200)
        s.up(0, 300); s.up(1, 400); s.up(2, 500)
        assertEquals(listOf(d(17), d(42), d(57), u(17), u(42), u(57)), sent)
        assertEquals(0, StickyMods.state(42))
    }

    @Test fun aSecondDownOnTheSamePointerIsIgnored() {
        s.down(0, c, 0); s.down(0, v, 10)
        s.up(0, 100)
        assertEquals(listOf(d(46), u(46)), sent)
    }

    @Test fun fnLatchedGivesOneKeyFromTheFnLayer() {
        tap(0, fn, 0)
        assertEquals(1, s.fnState)
        tap(0, one, 500)
        assertEquals(0, s.fnState)
        tap(0, one, 1000)
        assertEquals(listOf(d(59), u(59), d(2), u(2)), sent)
    }

    @Test fun fnLockedStays() {
        tap(0, fn, 0); tap(0, fn, 150)
        assertEquals(2, s.fnState)
        tap(0, one, 500); tap(0, two, 700)
        assertEquals(2, s.fnState)
        assertEquals(listOf(d(59), u(59), d(60), u(60)), sent)
        tap(0, fn, 1000)
        assertEquals(0, s.fnState)
    }

    @Test fun aSlowSecondFnTapReleasesTheLatch() {
        tap(0, fn, 0); tap(0, fn, 1000)
        assertEquals(0, s.fnState)
    }

    @Test fun fnHeldThenLiftedBeforeTheKeyReleasesTheFnKey() {
        s.down(0, fn, 0)
        assertEquals(3, s.fnState)
        s.down(1, one, 100)
        s.up(0, 200)
        assertEquals(0, s.fnState)
        s.up(1, 300)
        assertEquals(listOf(d(59), u(59)), sent)
    }

    @Test fun aShiftedFnKeyIsShiftWithTheKey() {
        tap(0, fn, 0)
        tap(0, lbrace, 500)
        assertEquals(listOf(d(42), d(26), u(26), u(42)), sent)
    }

    @Test fun aShiftedFnKeyWhileShiftIsLockedSendsNoExtraShift() {
        tap(0, shift, 0); tap(0, shift, 100)
        assertEquals(2, StickyMods.state(42))
        sent.clear()
        tap(0, fn, 500)
        tap(0, lbrace, 800)
        assertEquals(listOf(d(26), u(26)), sent)
    }

    @Test fun shiftedAndUnshiftedKeysHeldTogether() {
        tap(0, fn, 0); tap(0, fn, 100)
        s.down(0, colon, 500)
        s.down(1, quote, 600)
        s.up(0, 700); s.up(1, 800)
        assertEquals(listOf(d(42), d(39), u(42), d(40), u(39), u(40)), sent)
    }

    @Test fun twoShiftedKeysShareOneShift() {
        tap(0, fn, 0); tap(0, fn, 100)
        s.down(0, lbrace, 500); s.down(1, rbrace, 600)
        s.up(0, 700); s.up(1, 800)
        assertEquals(listOf(d(42), d(26), d(27), u(26), u(27), u(42)), sent)
    }

    @Test fun releaseAllWithAKeyHeldAndCtrlLocked() {
        tap(0, ctrl, 0); tap(0, ctrl, 100)
        s.down(1, w, 500)
        s.releaseAll()
        assertEquals(listOf(d(29), d(17), u(17), u(29)), sent)
        assertEquals(0, StickyMods.state(29))
        assertEquals(0, s.fnState)
    }

    @Test fun releaseAllClearsAnFnLockAndASyntheticShift() {
        tap(0, fn, 0); tap(0, fn, 100)
        s.down(0, lbrace, 500)
        s.releaseAll()
        assertEquals(listOf(d(42), d(26), u(26), u(42)), sent)
        assertEquals(0, s.fnState)
    }

    @Test fun releaseAllKeepingFnKeepsTheLockAndReleasesTheRest() {
        tap(0, fn, 0); tap(0, fn, 100)
        tap(0, ctrl, 200); tap(0, ctrl, 300)
        s.down(1, lbrace, 500)
        s.releaseAll(keepFn = true)
        assertEquals(listOf(d(29), d(42), d(26), u(26), u(42), u(29)), sent)
        assertEquals(0, StickyMods.state(29))
        assertEquals(2, s.fnState)
        // the layer is still on: 1 sends F1
        sent.clear()
        tap(0, one, 1000)
        assertEquals(listOf(d(59), u(59)), sent)
    }

    @Test fun releaseAllKeepingFnKeepsALatch() {
        tap(0, fn, 0)
        s.releaseAll(keepFn = true)
        assertEquals(1, s.fnState)
        tap(0, one, 1000)
        assertEquals(listOf(d(59), u(59)), sent)
        assertEquals(0, s.fnState)
    }

    @Test fun anEleventhPointerIsIgnored() {
        for (i in 0 until 10) s.down(i, PcKey(16 + i), 0)
        s.down(10, c, 10)
        s.up(10, 20)
        assertEquals(10, sent.size)
        assertEquals(false, sent.any { it.first == 46 })
    }

    @Test fun cancelReleasesWithoutLatching() {
        s.down(0, ctrl, 0)
        s.cancel(0)
        assertEquals(listOf(d(29), u(29)), sent)
        assertEquals(0, StickyMods.state(29))
        s.down(1, w, 100)
        s.cancel(1)
        assertEquals(listOf(d(29), u(29), d(17), u(17)), sent)
    }

    @Test fun phoneShiftIsCapsLockOnTheFnLayer() {
        tap(0, fn, 0); tap(0, fn, 100)
        tap(0, phoneShift, 500)
        assertEquals(listOf(d(58), u(58)), sent)
        assertEquals(0, StickyMods.state(42))
        assertEquals(2, s.fnState)
    }

    @Test fun phoneShiftIsAShiftOffTheFnLayer() {
        tap(0, phoneShift, 0)
        assertEquals(1, StickyMods.state(42))
    }

    // a latch is used by the first plain key, also under rollover
    @Test fun latchedShiftWithOverlappingKeysGivesCapitalThenSmall() {
        val h = PcKey(35); val e = PcKey(18)
        tap(0, shift, 0)
        s.down(0, h, 500); s.down(1, e, 520); s.up(0, 560); s.up(1, 570)
        assertEquals(listOf(d(42), d(35), u(42), d(18), u(35), u(18)), sent)
    }

    @Test fun latchedFnWithOverlappingKeysGivesF1Then2() {
        tap(0, fn, 0)
        s.down(0, one, 500); s.down(1, two, 520); s.up(0, 560); s.up(1, 570)
        assertEquals(listOf(d(59), d(3), u(59), u(3)), sent)
    }

    // held keys are counted per sent code
    private fun spaces(l: app.kestrel.linux.input.PcLayout) =
        l.blocks.flatMap { b -> b.rows.flatMap { it } }.filter { it.code == 57 }

    @Test fun bothSpaceKeysOfTheSplitLayoutSendOnePair() {
        val (a, b) = spaces(PcLayouts.TABLET_SPLIT).take(2)
        s.down(0, a, 0); s.down(1, b, 10); s.up(0, 60); sentCheck(listOf(d(57)))
        s.up(1, 70)
        assertEquals(listOf(d(57), u(57)), sent)
    }

    @Test fun bothSpaceKeysOfPhoneLandscapeSendOnePair() {
        val (a, b) = spaces(PcLayouts.PHONE_LAND).take(2)
        s.down(0, a, 0); s.down(1, b, 10); s.up(1, 60); sentCheck(listOf(d(57)))
        s.up(0, 70)
        assertEquals(listOf(d(57), u(57)), sent)
    }

    @Test fun columnEndAndFnRightShareTheEndCode() {
        val rows = PcLayouts.TABLET_NAV.blocks[0].rows
        val right = rows[5].first { it.code == 106 }
        val end = rows[4].last { it.code == 107 }
        s.down(2, fn, 0)
        s.down(0, right, 10); s.down(1, end, 20)
        s.up(0, 70); sentCheck(listOf(d(107)))
        s.up(1, 80); s.up(2, 90)
        assertEquals(listOf(d(107), u(107)), sent)
    }

    private fun sentCheck(expected: List<Pair<Int, Boolean>>) = assertEquals(expected, sent)
}
