package app.kestrel.linux

import app.kestrel.linux.ui.settings.NewMarkSpan
import org.junit.Assert.assertEquals
import org.junit.Test

/** The New mark's geometry: after the gap, centred on its line, whole whatever the line holds. */
class NewMarkSpanTest {
    @Test fun advanceIsGapPlusLabelPlusPadding() {
        assertEquals(8.0 + 30.0 + 14.0, NewMarkSpan.width(30.0, 8.0, 7.0), 0.0)
    }

    @Test fun pillIsCentredOnTheLineAndStartsAfterTheGap() {
        val r = NewMarkSpan.bounds(100f, 10f, 50f, 30f, 8f, 7f, 2f, 16f)
        assertEquals(108f, r[0], 0f)
        assertEquals(108f + 30f + 14f, r[2], 0f)
        assertEquals(30f - 10f, r[1], 0f)   // mid 30, height 20
        assertEquals(30f + 10f, r[3], 0f)
    }
}
