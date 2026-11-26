package app.kestrel.linux

import app.kestrel.linux.input.CursorSlide
import org.junit.Assert.assertEquals
import org.junit.Test

class CursorSlideTest {
    private val m = 72f // 24 dp at 3x

    @Test fun cursorWellAboveTheKeyboardStays() = assertEquals(0f, CursorSlide.shift(500f, 540f, 1000f, m), 0f)

    @Test fun cursorExactlyAtTheMarginStays() = assertEquals(0f, CursorSlide.shift(900f, 928f, 1000f, m), 0f)

    @Test fun cursorInsideTheMarginSlidesByTheShortfall() = assertEquals(20f, CursorSlide.shift(900f, 948f, 1000f, m), 0.001f)

    @Test fun cursorUnderTheKeyboardSlidesToShowItWithTheMargin() = assertEquals(372f, CursorSlide.shift(1200f, 1300f, 1000f, m), 0.001f)

    @Test fun neverSlidesTheCursorTopOffScreen() = assertEquals(150f, CursorSlide.shift(150f, 1300f, 1000f, m), 0.001f)

    @Test fun cursorAtTheTopOfTheScreenNeverNegative() = assertEquals(0f, CursorSlide.shift(-20f, 1300f, 1000f, m), 0f)

    @Test fun smallerVisibleAreaSlidesMore() {
        val a = CursorSlide.shift(800f, 840f, 900f, m)
        val b = CursorSlide.shift(800f, 840f, 800f, m)
        assertEquals(12f, a, 0.001f); assertEquals(112f, b, 0.001f)
    }

    @Test fun cursorBelowThePictureSlidesOnlyByTheMargin() = assertEquals(72f, CursorSlide.shift(2000f, 2100f, 1000f, m, limit = 1000f), 0.001f)

    @Test fun liftStopsWhereTheCursorWouldGoOffTheTop() = assertEquals(228f, CursorSlide.liftShift(900f, 300f, 72f), 0.001f)

    @Test fun liftKeepsItsFullHeightWhenTheCursorIsLowEnough() = assertEquals(900f, CursorSlide.liftShift(900f, 1200f, 72f), 0.001f)

    // liftFor: a 2000 tall picture, the keyboard covers 900 (visible bottom at 1100), 72 top margin, 40 below the cursor
    @Test fun aCursorAboveTheKeyboardLiftsNothing() = assertEquals(0f, CursorSlide.liftFor(900f, 400f, 440f, 2000f, 72f, 40f), 0f)
    @Test fun aCursorJustUnderTheKeyboardEdgeLiftsOnlyWhatItNeeds() = assertEquals(180f, CursorSlide.liftFor(900f, 1200f, 1240f, 2000f, 72f, 40f), 0.001f)
    @Test fun aCursorAtTheBottomLiftsTheFullHeightAtMost() = assertEquals(900f, CursorSlide.liftFor(900f, 1950f, 1990f, 2000f, 72f, 40f), 0.001f)
    @Test fun theTopRuleStillWins() = assertEquals(28f, CursorSlide.liftFor(900f, 100f, 1300f, 2000f, 72f, 40f), 0.001f)
    @Test fun noKeyboardNoLift() = assertEquals(0f, CursorSlide.liftFor(0f, 1950f, 1990f, 2000f, 72f, 40f), 0f)
    @Test fun liftNeverGoesNegative() = assertEquals(0f, CursorSlide.liftShift(900f, 20f, 72f), 0f)

    // the Copy / Paste bubble: 200 x 48 px, 8 dp = 24 px margin, a 1000 px wide view
    private fun bubble(x: Float, y: Float, top: Float = 0f, bottom: Float = 2000f, viewW: Float = 1000f) =
        CursorSlide.bubble(x, y, 200f, 48f, viewW, top, bottom, 24f)

    @Test fun bubbleSitsAboveThePointCentredOnIt() = assertEquals(400f to 428f, bubble(500f, 500f))

    @Test fun bubbleStaysInsideTheLeftEdge() = assertEquals(0f to 428f, bubble(40f, 500f))

    @Test fun bubbleStaysInsideTheRightEdge() = assertEquals(800f to 428f, bubble(980f, 500f))

    @Test fun bubbleWiderThanTheViewStartsAtZero() = assertEquals(0f to 428f, bubble(100f, 500f, viewW = 150f))

    @Test fun bubbleGoesBelowWhenTheRoomAboveCrossesTheTop() = assertEquals(400f to 84f, bubble(500f, 60f))

    @Test fun bubbleBelowIsTakenFromTheVisibleTopNotZero() {
        // the picture is lifted: its top part is off the screen, the visible top is 300
        assertEquals(400f to 344f, bubble(500f, 320f, top = 300f))
    }

    @Test fun bubbleNeverEndsUnderTheKeyboard() = assertEquals(400f to 852f, bubble(500f, 1500f, bottom = 900f))

    @Test fun bubbleBelowThatWouldHitTheKeyboardIsPulledUp() = assertEquals(400f to 152f, bubble(500f, 150f, top = 140f, bottom = 200f))

    @Test fun bubbleWithNoRoomAnywhereKeepsTheTop() = assertEquals(400f to 90f, bubble(500f, 100f, top = 90f, bottom = 120f))

    // the bubble's lifetime and the disabled Paste
    private val Ev = app.kestrel.linux.desktop.SelectionBubble.Companion.Event.values()

    @Test fun bubbleClosesOnATouchOutsideAKeyFocusLossBackAndTheTimeout() {
        val close = app.kestrel.linux.desktop.SelectionBubble.Companion
        for (e in listOf(Ev[0], Ev[4], Ev[5], Ev[6], Ev[7])) assertEquals(e.name, true, close.closesOn(e, true))
        assertEquals(5000L, close.TIMEOUT_MS)
    }

    @Test fun aTapOnADisabledPasteOrTheDividerLeavesTheBubbleOpenAndStaysOutOfLinux() {
        val c = app.kestrel.linux.desktop.SelectionBubble.Companion
        val e = app.kestrel.linux.desktop.SelectionBubble.Companion.Event.values().associateBy { it.name }
        assertEquals(false, c.closesOn(e["TOUCH_ON_PASTE"]!!, false))
        assertEquals(true, c.closesOn(e["TOUCH_ON_PASTE"]!!, true))
        assertEquals(false, c.closesOn(e["TOUCH_ON_DIVIDER"]!!, true))
        assertEquals(true, c.closesOn(e["TOUCH_ON_COPY"]!!, true))
        for (n in listOf("TOUCH_ON_PASTE", "TOUCH_ON_DIVIDER", "TOUCH_ON_COPY")) assertEquals(n, false, c.touchGoesToLinux(e[n]!!))
        assertEquals(true, c.touchGoesToLinux(e["TOUCH_OUTSIDE"]!!))
    }

    // the quick panel: 500 x 550 panel (3 x 3 cells at 2x) in a 2000 wide view, between y 0 and 1500, margin 24
    private fun panel(cx: Float, cy: Float, w: Float = 500f, h: Float = 550f, viewW: Float = 2000f, top: Float = 0f, bottom: Float = 1500f) =
        CursorSlide.panel(cx, cy, w, h, viewW, top, bottom, 24f)

    @Test fun thePanelIsCentredOnTheFingers() = assertEquals(750f to 325f, panel(1000f, 600f))

    @Test fun thePanelStaysInsideAtEachCorner() {
        assertEquals(24f to 24f, panel(0f, 0f))
        assertEquals(1476f to 24f, panel(2000f, 0f))
        assertEquals(24f to 926f, panel(0f, 1500f))
        assertEquals(1476f to 926f, panel(2000f, 1500f))
    }

    @Test fun thePanelLiesAboveTheKeyboardAndKeyRow() {
        // the keyboard and row cover everything below 800
        val (_, y) = panel(1000f, 1400f, bottom = 800f)
        assertEquals(226f, y, 0f)
        assertEquals(800f - 24f, y + 550f, 0f)
    }

    @Test fun thePanelBelowAScreenTopWithACutout() = assertEquals(100f + 24f, panel(1000f, 0f, top = 100f).second, 0f)

    @Test fun aViewNarrowerThanThePanelCentresIt() {
        // 500 wide panel in a 520 wide view: the margins do not fit, so centred
        assertEquals(10f, panel(0f, 600f, viewW = 520f).first, 0f)
        assertEquals(10f, panel(520f, 600f, viewW = 520f).first, 0f)
    }

    @Test fun aViewTooShortPutsThePanelAtTheTop() = assertEquals(24f, panel(1000f, 300f, bottom = 300f).second, 0f)

    @Test fun centreWithNoKeyboardIsTheMiddleOfTheView() {
        assertEquals(500f to 400f, CursorSlide.centre(1000f, 0f, 800f))
    }

    @Test fun centreWithKeyboardAndKeyRowOpenIsTheMiddleOfWhatIsLeft() {
        assertEquals(500f to 250f, CursorSlide.centre(1000f, 0f, 500f))
    }

    @Test fun centreOfALiftedPictureFollowsItsVisiblePart() {
        // lifted 300 px: the screen's top is 300 px above the picture's top, so the visible part starts at -300
        assertEquals(500f to 100f, CursorSlide.centre(1000f, -300f, 500f))
    }

    // the quick panel's cell height in a short window
    @Test fun aWindowWithRoomKeepsTheFullCells() = assertEquals(92 to false, CursorSlide.panelCell(600f, 8, 6, 92, 64))

    @Test fun aShortWindowShrinksTheCellsDownToTheLeast() {
        // card = 16 + 3 * (cell + 6): 92 needs 310, 64 needs 226
        assertEquals(82 to false, CursorSlide.panelCell(280f, 8, 6, 92, 64))
        assertEquals(64 to false, CursorSlide.panelCell(226f, 8, 6, 92, 64))
    }

    @Test fun belowTheLeastTheGridScrolls() = assertEquals(64 to true, CursorSlide.panelCell(180f, 8, 6, 92, 64))
}
