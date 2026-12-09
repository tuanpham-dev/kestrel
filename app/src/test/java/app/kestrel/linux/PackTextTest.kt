package app.kestrel.linux

import app.kestrel.linux.packs.PackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The wording and the controls of each state of a pack request (no Play class involved). */
class PackTextTest {
    @Test fun wording() {
        assertEquals("Getting it from Google Play: 30 of 100 MB", PackState.Progress(30_000_000, 100_000_000).text())
        assertEquals("Getting it from Google Play", PackState.Progress(0, 0).text())
        assertEquals("Waiting for Wi-Fi", PackState.WaitingForWifi.text())
        assertEquals("Open Kestrel to continue", PackState.NeedsForeground.text())
        assertEquals("No connection.", PackState.NoConnection("No connection.").text())
        assertEquals("Not enough free space: 2 MB are needed, 1 MB are free.", PackState.NotEnoughSpace(1_000_001, 1).text())
        assertEquals("This build gets its Linux systems from Google Play, which is not available on this device", PackState.PlayUnavailable.text())
        assertEquals("Update Kestrel in Google Play, then try again.", PackState.PackUnavailable.text())
        assertEquals("Cancelled", PackState.Cancelled.text())
    }

    @Test fun controls() {
        for (s in listOf(PackState.Progress(1, 2), PackState.WaitingForWifi, PackState.NeedsForeground)) {
            assertTrue("$s", s.cancel); assertFalse("$s", s.retry); assertFalse("$s", s.ended)
        }
        for (s in listOf(PackState.NoConnection("x"), PackState.NotEnoughSpace(2, 1), PackState.PackUnavailable, PackState.PlayUnavailable)) {
            assertTrue("$s", s.retry); assertTrue("$s", s.ended); assertFalse("$s", s.cancel)
        }
        for (s in listOf(PackState.Cancelled, PackState.Ready(File("/x")))) {
            assertFalse("$s", s.retry); assertTrue("$s", s.ended); assertFalse("$s", s.cancel)
        }
    }

    @Test fun noPackImplementationInAPlainBuildIsNull() {
        assertEquals(null, app.kestrel.linux.packs.Packs.load("app.kestrel.linux.play.NoSuchPacks", object : android.content.ContextWrapper(null) {}))
    }
}
