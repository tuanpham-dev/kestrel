package app.kestrel.linux

import app.kestrel.linux.packs.PackState
import app.kestrel.linux.play.PlayPacks
import com.google.android.play.core.assetpacks.model.AssetPackErrorCode as E
import com.google.android.play.core.assetpacks.model.AssetPackStatus as S
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Every status and error code the Play Asset Delivery library defines, mapped to the state the creating screen shows. */
class PackStateTest {
    private val folder = File("/tmp/pack")
    private fun of(status: Int, code: Int = E.NO_ERROR, done: Long = 0, total: Long = 0, f: File? = null, free: Long = 0) =
        PlayPacks.stateOf(status, code, done, total, f, free)

    @Test fun statusesWithoutAnError() {
        assertEquals(PackState.Progress(0, 100), of(S.PENDING, total = 100))
        assertEquals(PackState.Progress(30, 100), of(S.DOWNLOADING, done = 30, total = 100))
        assertEquals(PackState.Progress(100, 100), of(S.TRANSFERRING, done = 100, total = 100))
        assertEquals(PackState.Ready(folder), of(S.COMPLETED, f = folder))
        assertTrue(of(S.COMPLETED, f = null) is PackState.NoConnection)
        assertTrue(of(S.FAILED) is PackState.NoConnection)
        assertEquals(PackState.Cancelled, of(S.CANCELED))
        assertEquals(PackState.WaitingForWifi, of(S.WAITING_FOR_WIFI))
        assertEquals(PackState.Progress(0, 5), of(S.NOT_INSTALLED, total = 5))
        // the app was not installed by Play: never confirmed (that would update it), shown as not available
        assertEquals(PackState.PlayUnavailable, of(S.REQUIRES_USER_CONFIRMATION))
        assertNull(of(S.UNKNOWN))
    }

    @Test fun everyErrorCodeThatMeansPlayIsNotThere() {
        for (c in listOf(E.APP_UNAVAILABLE, E.API_NOT_AVAILABLE, PlayPacks.PLAY_STORE_NOT_FOUND, E.APP_NOT_OWNED, E.UNRECOGNIZED_INSTALLATION, E.INTERNAL_ERROR))
            assertEquals("code $c", PackState.PlayUnavailable, of(S.FAILED, c))
    }

    @Test fun theOtherErrorCodes() {
        assertEquals(PackState.PackUnavailable, of(S.FAILED, E.PACK_UNAVAILABLE))
        assertTrue(of(S.FAILED, E.NETWORK_ERROR) is PackState.NoConnection)
        assertEquals(PackState.NeedsForeground, of(S.FAILED, E.ACCESS_DENIED))
        assertEquals(PackState.NotEnoughSpace(1_500_000_000, 200_000_000), of(S.FAILED, E.INSUFFICIENT_STORAGE, total = 1_500_000_000, free = 200_000_000))
        for (c in listOf(E.INVALID_REQUEST, E.DOWNLOAD_NOT_FOUND, -999)) assertTrue("code $c", of(S.FAILED, c) is PackState.NoConnection)
        assertNull(of(S.FAILED, PlayPacks.NETWORK_UNRESTRICTED))
        assertNull(of(S.FAILED, E.CONFIRMATION_NOT_REQUIRED))
        // an error code decides whatever the status says
        assertEquals(PackState.PlayUnavailable, of(S.UNKNOWN, E.APP_NOT_OWNED))
    }

    @Test fun theEightRowsOfTheStatesTable() {
        assertEquals("Waiting for Wi-Fi", of(S.WAITING_FOR_WIFI)!!.text())
        assertEquals("Open Kestrel to continue", of(S.FAILED, E.ACCESS_DENIED)!!.text())
        assertEquals("Not enough free space: 1500 MB are needed, 200 MB are free.", of(S.FAILED, E.INSUFFICIENT_STORAGE, total = 1_500_000_000, free = 200_000_000)!!.text())
        assertEquals("This build gets its Linux systems from Google Play, which is not available on this device", of(S.FAILED, E.APP_NOT_OWNED)!!.text())
        assertEquals("Update Kestrel in Google Play, then try again.", of(S.FAILED, E.PACK_UNAVAILABLE)!!.text())
        assertEquals("Cancelled", of(S.CANCELED)!!.text())
        assertTrue(of(S.FAILED, E.NETWORK_ERROR)!!.text().startsWith("No connection"))
        assertTrue(of(S.FAILED, E.NETWORK_ERROR)!!.retry)
    }
}

/** What an activity coming to the front sets going again. */
class PackResumeTest {
    @Test fun refusedAndWaitingRequestsAreAskedAgain() {
        val states = mapOf<String, PackState>(
            "a" to PackState.NeedsForeground,
            "b" to PackState.WaitingForWifi,
            "c" to PackState.Progress(1, 2),
            "d" to PackState.NeedsForeground,
        )
        val (again, confirm) = PlayPacks.onResume(states)
        assertEquals(listOf("a", "d"), again)
        assertEquals(listOf("b"), confirm)
        val none = PlayPacks.onResume(emptyMap())
        assertTrue(none.first.isEmpty() && none.second.isEmpty())
    }
}
