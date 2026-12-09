package app.kestrel.linux

import app.kestrel.linux.create.ImageIndex
import app.kestrel.linux.session.CatalogCheck
import app.kestrel.linux.session.CatalogStore
import app.kestrel.linux.session.MemoryCatalogState
import java.io.File
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The Google Play variant has no server of its own: no address, no catalog check, only the built-in catalog, no saved image source. */
class PlaySourcesTest {
    private lateinit var tmp: File
    private lateinit var tools: File
    private lateinit var root: File

    @Before fun setUp() {
        tmp = Files.createTempDirectory("kestrel-play").toFile()
        tools = File(tmp, "tools").apply { mkdirs() }
        File(tools, "share/apps-builtin").apply { mkdirs(); File(this, "SERIAL").writeText("1\nabc\n") }
        root = File(tmp, "catalog")
        CatalogStore.logger = {}
    }

    @After fun tearDown() { tmp.deleteRecursively() }

    @Test fun noAddresses() {
        assertEquals("", Sources.IMAGES)
        assertEquals("", Sources.CATALOG)
        assertEquals("", Sources.APT_SOURCE)
        assertTrue(BuildConfig.PLAY)
    }

    @Test fun noCatalogCheckStarts() {
        assertFalse(CatalogCheck.enabled())
        assertEquals("", CatalogCheck.address(false, null))
    }

    @Test fun catalogIsAlwaysTheBuiltInOne() {
        assertTrue(CatalogStore.BUILTIN_ONLY)
        val store = CatalogStore(root, MemoryCatalogState(), { emptyList() }, CatalogStore.BUILTIN_ONLY)
        // a link to a downloaded catalog (from a bug or a restored folder) is not honoured
        File(root, "store/5").mkdirs()
        Files.createSymbolicLink(File(root, "current").toPath(), java.nio.file.Paths.get("store/5"))
        val builtin = File(tools, "share/apps-builtin")
        assertEquals(builtin, store.chosenDir(tools))
        assertNull(store.chosenName())
        assertEquals(builtin, store.prepare(tools))
        assertEquals(CatalogStore.BUILTIN_TARGET, Files.readSymbolicLink(File(root, "current").toPath()).toString())
        assertTrue(store.chosen() is CatalogStore.Chosen.Builtin)
    }

    @Test fun savedImageSourceIsIgnoredAndNoIndexIsRead() {
        assertEquals("", ImageIndex.source("http://127.0.0.1:8090/images/"))
        assertEquals("", ImageIndex.source(null as String?))
        assertTrue(ImageIndex.load("").isEmpty())
    }
}
