package app.kestrel.linux

import app.kestrel.linux.create.ImageIndex
import app.kestrel.linux.session.CatalogCheck
import app.kestrel.linux.session.CatalogStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The standard variant's addresses (the images repository's releases) and the behaviour that depends on having them. */
class SourcesTest {
    private val releases = "https://github.com/tuanpham-dev/kestrel-images/releases/download/"

    @Test fun addressesNameTheImagesRepository() {
        assertEquals("${releases}index/", Sources.IMAGES)
        assertEquals("${releases}catalog/", Sources.CATALOG)
        assertTrue(Sources.APT_SOURCE.contains("URIs: ${releases}apt/\n"))
    }

    @Test fun catalogIsCheckedAndDownloadsAreHonoured() {
        assertTrue(CatalogCheck.enabled())
        assertFalse(CatalogStore.BUILTIN_ONLY)
        assertEquals(Sources.CATALOG, CatalogCheck.address(false, "http://x/"))
    }

    @Test fun savedImageSourceIsUsed() {
        assertEquals(Sources.IMAGES, ImageIndex.source(null as String?))
        assertEquals("http://127.0.0.1:8090/images/", ImageIndex.source("http://127.0.0.1:8090/images"))
    }
}
