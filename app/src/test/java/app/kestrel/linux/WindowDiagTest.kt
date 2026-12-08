package app.kestrel.linux

import app.kestrel.linux.desktop.WindowDiag
import app.kestrel.linux.desktop.WindowDiag.Size
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The desktop window's size check after a configuration change. */
class WindowDiagTest {
    @Test fun agreeingSizesAreNoMismatch() {
        assertNull(WindowDiag.mismatch(Size(2960, 1848), Size(2960, 1848), Size(2960, 1848), true))
        assertNull(WindowDiag.mismatch(Size(1848, 2960), Size(1848, 2960), Size(1848, 2960), true))
        // the picture shortened by a keyboard keeps the window's orientation
        assertNull(WindowDiag.mismatch(Size(1848, 2960), Size(1848, 2960), Size(1848, 1900), true))
    }

    @Test fun portraitWindowWithLandscapeSurfaceIsAMismatch() {
        val why = WindowDiag.mismatch(Size(1848, 2960), Size(1848, 2960), Size(2960, 1848), true)
        assertEquals("surface 2960x1848 does not match window 1848x2960", why)
        assertNotNull(WindowDiag.mismatch(Size(2960, 1848), Size(1848, 2960), Size(2960, 1848), true))
    }

    @Test fun nearSquareAndKeyboardUpAgree() {
        assertNull(WindowDiag.mismatch(Size(1000, 1000), Size(1000, 1000), Size(1000, 990), true))
        assertNull(WindowDiag.mismatch(Size(1000, 1010), Size(1000, 1010), Size(1000, 400), true))
        assertNull(WindowDiag.mismatch(Size(2960, 1848), Size(2960, 1848), Size(2952, 900), true))
    }

    @Test fun wrongSizeInTheSameOrientationIsAMismatch() {
        // the window turned to landscape, the picture kept a smaller landscape size
        assertEquals("surface 2340x1080 does not match window 2960x1848", WindowDiag.mismatch(Size(2960, 1848), Size(2960, 1848), Size(2340, 1080), true))
        assertNotNull(WindowDiag.mismatch(Size(2960, 1848), Size(2960, 1848), Size(2960, 2000), true))
    }

    @Test fun rootNotLaidOutSinceTheChangeIsAMismatch() {
        assertEquals("root not laid out since the change", WindowDiag.mismatch(Size(2960, 1848), Size(2960, 1848), Size(2960, 1848), false))
    }

    @Test fun zeroSizeOrMissingSurfaceIsAMismatch() {
        assertEquals("zero-size surface 0x0", WindowDiag.mismatch(Size(2960, 1848), Size(2960, 1848), Size(0, 0), true))
        assertEquals("no surface", WindowDiag.mismatch(Size(2960, 1848), Size(2960, 1848), null, true))
    }
}
