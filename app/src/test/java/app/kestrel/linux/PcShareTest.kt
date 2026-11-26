package app.kestrel.linux

import app.kestrel.linux.ext.NoShare
import app.kestrel.linux.ext.PcShare
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PcShareTest {
    @Test fun absentClassGivesNoShare() {
        assertSame(NoShare, PcShare.load("app.kestrel.linux.ext.NotBuiltIn"))
    }

    @Test fun instanceIsNoShareOrAnAvailableExtension() {
        // the public edition has no extension class; the full one builds it in, and it reports itself available
        val i = PcShare.instance
        assertTrue(i === NoShare || i.available)
        assertSame(i, PcShare.instance)
    }

    @Test fun noShareIsNeutral() {
        val n: PcShare = NoShare
        assertFalse(n.available)
        assertFalse(n.sharing)
        assertNull(n.page)
        assertNull(n.startLabel)
        assertNull(n.startDetail)
        assertNull(n.runningLabel)
        assertNull(n.stopLabel)
        assertNull(n.notificationText())
        // the actions do nothing (no Activity is needed for the ones that take none)
        n.stop(true); n.stop(false); n.stopForRemovedTask()
        val events = mutableListOf<String>()
        val l: (String, String) -> Unit = { k, _ -> events += k }
        n.addListener(l); n.removeListener(l)
        assertEquals(emptyList<String>(), events)
        val dir = File(System.getProperty("java.io.tmpdir"), "pcshare-test-${System.nanoTime()}").apply { mkdirs() }
        try {
            File(dir, "keep").writeText("x")
            n.clearRun(dir)
            assertTrue(File(dir, "keep").exists())
        } finally { dir.deleteRecursively() }
    }
}
