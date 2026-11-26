package app.kestrel.linux

import app.kestrel.linux.desktop.Warnings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The child-process advice per Android version and what holds it back. */
class WarningsTest {
    private val both = listOf(Warnings.CMD_DEVICE_CONFIG, Warnings.CMD_SETTINGS)

    @Test fun android14AndLaterKeepTheDeveloperOptionsSentence() {
        for (sdk in listOf(34, 37)) {
            val a = Warnings.processLimit(sdk, null)
            assertTrue(a.body.contains("Developer options"))
            assertTrue(a.commands.isEmpty())
            assertFalse(a.holdBack)
            assertTrue(Warnings.processLimit(sdk, "false").holdBack)
        }
    }

    @Test fun android12LAnd13ShowBothCommandsAndNoSwitch() {
        for (sdk in listOf(32, 33)) {
            val a = Warnings.processLimit(sdk, null)
            assertEquals(both, a.commands)
            assertFalse(a.body.contains("Developer options"))
            assertTrue(a.body.contains("no switch"))
            assertFalse(a.holdBack)
            assertTrue(Warnings.processLimit(sdk, "false").holdBack)
        }
    }

    @Test fun android12ShowsOnlyWhatWasProvenAndHoldsBackAsRecorded() {
        val a = Warnings.processLimit(31, null)
        assertEquals(listOf(Warnings.CMD_DEVICE_CONFIG), a.commands)
        assertFalse(a.body.contains("Developer options"))
        assertTrue(a.body.endsWith("with adb and run:"))
        assertEquals(Warnings.NOTE_31, a.note)
        assertFalse(a.body.contains("forget"))
        assertFalse(a.body.contains("every restart"))
        assertFalse(a.holdBack)
        assertFalse(Warnings.processLimit(31, "false").holdBack)
    }

    @Test fun theLimitAlreadyOffOnAndroid14ExplainsTheSetting() {
        assertTrue(Warnings.EXPLAIN_14.contains("lifts that limit"))
        assertFalse(Warnings.EXPLAIN_14.contains("Turn on"))
    }

    @Test fun aSheetBlocksOnlyWhileItShowsAndItsActivityLives() {
        assertTrue(Warnings.blocks(showing = true, ownerGone = false))
        assertFalse(Warnings.blocks(showing = true, ownerGone = true))
        assertFalse(Warnings.blocks(showing = false, ownerGone = false))
    }

    @Test fun footersBelongToTheirSheets() {
        // the process-limit sheet points at About (which repeats it); the local-network one at Android's settings
        assertTrue(Warnings.FOOTER.contains("Settings → About"))
        assertFalse(Warnings.LOCAL_NETWORK_FOOTER.contains("About"))
        assertTrue(Warnings.LOCAL_NETWORK_FOOTER.contains("Android's settings"))
        assertEquals(null, Warnings.noteLine(null, null))
        assertEquals(Warnings.FOOTER, Warnings.noteLine(null, Warnings.FOOTER))
        assertEquals(Warnings.NOTE_31 + " " + Warnings.FOOTER, Warnings.noteLine(Warnings.NOTE_31, Warnings.FOOTER))
        assertEquals(Warnings.NOTE_31, Warnings.noteLine(Warnings.NOTE_31, null))
    }
}
