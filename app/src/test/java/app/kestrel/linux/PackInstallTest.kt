package app.kestrel.linux

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import app.kestrel.linux.create.ImageIndex
import app.kestrel.linux.install.Installer
import app.kestrel.linux.session.Paths
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64

/**
 * An image in a Google Play pack is read from the pack's folder: the same signature, size and checksum checks as a
 * download, with a signed fixture on the JVM (the unpack, which needs the runtime's launcher, is replaced by a capture).
 */
class PackInstallTest {
    private lateinit var root: File
    private lateinit var packDir: File
    private lateinit var paths: Paths
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val chunk1 = ByteArray(5000) { (it * 7).toByte() }
    private val chunk2 = ByteArray(1234) { (it * 13 + 1).toByte() }
    private val id = "s-0123456789ab"

    @Before fun setUp() {
        root = Files.createTempDirectory("packinstall").toFile()
        packDir = File(root, "pack").apply { mkdirs() }
        val files = File(root, "files").apply { mkdirs() }
        val ctx = object : ContextWrapper(null) {
            override fun getFilesDir() = files
            override fun getApplicationInfo() = ApplicationInfo().apply { nativeLibraryDir = File(root, "lib").path }
        }
        paths = Paths(ctx)
        writeFixture()
    }

    @After fun tearDown() { root.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun writeFixture(arch: String = "arm64", extra: Map<String, String> = emptyMap()) {
        File(packDir, "chunk-000.bin").writeBytes(chunk1)
        File(packDir, "chunk-001.bin").writeBytes(chunk2)
        val m = JSONObject().put("name", "debian13-test").put("arch", arch).put("distro", "debian-13").put("unpacked_size", 40000).also { j -> extra.forEach { (k, v) -> j.put(k, v) } }
            .put("chunks", JSONArray()
                .put(JSONObject().put("file", "chunk-000.bin").put("size", chunk1.size).put("sha256", sha(chunk1)))
                .put(JSONObject().put("file", "chunk-001.bin").put("size", chunk2.size).put("sha256", sha(chunk2))))
        val bytes = m.toString().toByteArray()
        File(packDir, "manifest.json").writeBytes(bytes)
        File(packDir, "manifest.sig").writeBytes(Signature.getInstance("Ed25519").run { initSign(keys.private); update(bytes); sign() })
    }

    private val pem: String get() = "-----BEGIN PUBLIC KEY-----\n" + Base64.getEncoder().encodeToString(keys.public.encoded) + "\n-----END PUBLIC KEY-----\n"

    private class Outcome(val last: Installer.Progress, val unpacked: ByteArray?)

    /** Installs the image `pack:debian_xfce` (the fixture folder); [free] bytes are free. */
    private fun install(free: Long = 1_000_000_000, folder: File? = packDir, ref: String = "pack:debian_xfce", finish: Boolean = true): Outcome {
        var last = Installer.Progress(Installer.Stage.MANIFEST, 0, 0)
        var got: ByteArray? = null
        val inst = Installer(
            object : ContextWrapper(null) {}, paths, freeBytes = { free }, progress = { last = it },
            packFolder = { name -> if (name == "debian_xfce") folder else null }, signingKeyPem = { pem },
            unpack = { _, _, feed -> got = ByteArrayOutputStream().also { feed(it) }.toByteArray() },
        )
        inst.install("", ImageIndex.Image("", "debian-13", "Debian", 6234, 40000, ref), id, finish)
        return Outcome(last, got)
    }

    @Test fun installsFromTheFolderInPlaceOfADownload() {
        val o = install()
        assertEquals(o.last.message, Installer.Stage.DONE, o.last.stage)
        assertEquals(id, o.last.system)
        // the chunks reach the unpack in order, byte for byte
        assertArrayEquals(chunk1 + chunk2, o.unpacked)
        // the pack's own files are untouched (the caller removes the pack)
        assertTrue(File(packDir, "chunk-000.bin").isFile)
    }

    @Test fun oneChangedByteInAChunkFailsTheCheck() {
        val f = File(packDir, "chunk-001.bin")
        f.writeBytes(f.readBytes().also { it[100] = (it[100] + 1).toByte() })
        val o = install()
        assertEquals(Installer.Stage.FAILED, o.last.stage)
        assertTrue(o.last.message, o.last.message.contains("chunk-001.bin is damaged"))
        assertNull(o.unpacked)
        assertTrue("the pack's file stays for its owner to remove", f.isFile)
    }

    @Test fun oneChangedByteInTheManifestFailsTheSignature() {
        val f = File(packDir, "manifest.json")
        f.writeBytes(f.readBytes().also { it[10] = (it[10] + 1).toByte() })
        val o = install()
        assertEquals(Installer.Stage.FAILED, o.last.stage)
        assertEquals("the image's signature does not match Kestrel's key", o.last.message)
        assertNull(o.unpacked)
    }

    @Test fun aTruncatedChunkFailsTheCheck() {
        File(packDir, "chunk-000.bin").writeBytes(chunk1.copyOf(4999))
        val o = install()
        assertEquals(Installer.Stage.FAILED, o.last.stage)
        assertTrue(o.last.message, o.last.message.contains("is damaged"))
    }

    @Test fun anotherKeyIsRefused() {
        File(packDir, "manifest.sig").writeBytes(ByteArray(64))
        assertEquals("the image's signature does not match Kestrel's key", install().last.message)
    }

    @Test fun aPackThatIsNotOnTheDeviceFails() {
        val o = install(folder = null)
        assertEquals(Installer.Stage.FAILED, o.last.stage)
        assertTrue(o.last.message, o.last.message.contains("not on this device"))
    }

    @Test fun theSpaceCheckCountsTheUnpackedSizeOnly() {
        // the chunks are on the device already (in the pack): 40000 bytes are wanted
        assertEquals(Installer.Stage.FAILED, install(free = 39_999).last.stage)
        assertEquals(Installer.Stage.DONE, install(free = 40_000).last.stage)
    }

    @Test fun aBadPackAddressReadsNothing() {
        val o = install(ref = "pack:../x")
        assertEquals(Installer.Stage.FAILED, o.last.stage)
        assertNull(o.unpacked)
    }

    @Test fun aManifestForAnotherArchitectureIsRefused() {
        writeFixture(arch = "amd64")
        assertTrue(install().last.message.contains("not arm64"))
    }

    // ---- the pack address ----

    @Test fun packAddressesParse() {
        assertEquals("debian_xfce", ImageIndex.packName("pack:debian_xfce"))
        assertEquals("windows", ImageIndex.packName("pack:windows"))
        assertNull(ImageIndex.packName("pack:"))
        assertNull(ImageIndex.packName("pack:a/b"))
        assertNull(ImageIndex.packName("pack:../x"))
        assertNull(ImageIndex.packName("pack:a b"))
        assertNull(ImageIndex.packName("pack:a-b"))
        assertNull(ImageIndex.packName("https://example.com/x/"))
        assertNull(ImageIndex.packName("debian"))
    }

    @Test fun aPackAddressIsKeptAsItIs() {
        assertEquals("pack:debian_base", ImageIndex.imageUrl("https://x.example/", "pack:debian_base"))
        assertEquals("https://h.example/a/", ImageIndex.imageUrl("https://x.example/", "https://h.example/a"))
        assertEquals("https://x.example/dir/", ImageIndex.imageUrl("https://x.example/", "dir"))
    }

    @Test fun theIndexAcceptsPackAddressesAndSkipsBadOnes() {
        val json = """[
            {"url":"pack:debian_xfce","distro":"debian-13","label":"Debian XFCE","size":1,"unpacked_size":2},
            {"url":"pack:a/b","distro":"debian-13","size":1,"unpacked_size":2},
            {"url":"pack:..","distro":"debian-13","size":1,"unpacked_size":2},
            {"url":"pack:debian_base/","distro":"debian-13","size":1,"unpacked_size":2},
            {"url":"https://h.example/a","distro":"debian-13","size":1,"unpacked_size":2}
        ]"""
        val images = ImageIndex.parse(json.toByteArray(), allowPacks = true)
        assertEquals(listOf("pack:debian_xfce", "https://h.example/a/"), images.map { it.url })
        assertEquals("pack:debian_xfce", images[0].ref)
    }

    @Test fun anIndexServedToAnotherBuildNeverNamesAPack() {
        val json = """[
            {"url":"pack:debian_xfce","distro":"debian-13","label":"Debian XFCE","size":1,"unpacked_size":2},
            {"url":"https://h.example/a","distro":"debian-13","size":1,"unpacked_size":2}
        ]"""
        assertEquals(listOf("https://h.example/a/"), ImageIndex.parse(json.toByteArray(), allowPacks = false).map { it.url })
    }

    // ---- what the creation decides from them ----

    @Test fun aSignedManifestThatSaysDesktopAndAppsIsComplete() {
        writeFixture(extra = mapOf("desktop" to "xfce", "apps" to "full"))
        assertEquals(Installer.Stage.DONE, install(finish = false).last.stage)
        val c = app.kestrel.linux.session.Systems(paths.files).load(id)!!.create!!
        assertTrue(c.complete)
        assertEquals("xfce", c.desktop)
        assertEquals("full", c.apps)
    }

    @Test fun aDesktopWithoutAnAppsSetIsNotComplete() {
        writeFixture(extra = mapOf("desktop" to "xfce"))
        assertEquals(Installer.Stage.DONE, install(finish = false).last.stage)
        assertEquals(false, app.kestrel.linux.session.Systems(paths.files).load(id)!!.create!!.complete)
    }

    @Test fun anImageWithoutADesktopIsNotComplete() {
        writeFixture(extra = mapOf("desktop" to "none", "apps" to "full"))
        assertEquals(Installer.Stage.DONE, install(finish = false).last.stage)
        assertEquals(false, app.kestrel.linux.session.Systems(paths.files).load(id)!!.create!!.complete)
        writeFixture()
    }

    @Test fun aMissingOrShortManifestOrSignatureIsABadPack() {
        for (name in listOf("manifest.json", "manifest.sig")) {
            writeFixture()
            File(packDir, name).delete()
            var o = install(); assertEquals(name, Installer.Stage.FAILED, o.last.stage); assertTrue(name, o.last.badFiles)
            writeFixture()
            File(packDir, name).writeBytes(ByteArray(0))
            o = install(); assertEquals(name, Installer.Stage.FAILED, o.last.stage); assertTrue(name, o.last.badFiles)
        }
        // a signature of the wrong length
        writeFixture()
        File(packDir, "manifest.sig").writeBytes(ByteArray(10))
        assertTrue(install().last.badFiles)
        // a damaged chunk and another key are bad files too; a missing pack is not
        writeFixture()
        File(packDir, "chunk-000.bin").writeBytes(chunk1.copyOf(10))
        assertTrue(install().last.badFiles)
        writeFixture()
        assertEquals(false, install(folder = null).last.badFiles)
    }

    @Test fun anImageThatCannotBeCheckedIsNotABadPack() {
        val inst = Installer(
            object : ContextWrapper(null) {}, paths, freeBytes = { 1_000_000_000 }, progress = { last = it },
            packFolder = { packDir }, signingKeyPem = { "not a key" }, unpack = { _, _, _ -> },
        )
        inst.install("", ImageIndex.Image("", "debian-13", "Debian", 6234, 40000, "pack:debian_xfce"), id)
        assertEquals(Installer.Stage.FAILED, last.stage)
        assertEquals(false, last.badFiles)
    }

    private var last = Installer.Progress(Installer.Stage.MANIFEST, 0, 0)

    // ---- the creation's space and pack rules ----

    @Test fun theSpaceCheckCountsThePackOnlyWhenItIsNotOnTheDevice() {
        assertEquals(1000L + 5000, app.kestrel.linux.create.CreateService.spaceNeeded(1000, 5000, false))
        assertEquals(5000L, app.kestrel.linux.create.CreateService.spaceNeeded(1000, 5000, true))
    }

    @Test fun aPackAnotherCreationUsesIsNotCancelled() {
        fun sys(i: String, entry: String?) = app.kestrel.linux.session.SystemInfo(i, i, "debian-13", create = entry?.let { app.kestrel.linux.session.Creating(entry = it) })
        val list = listOf(sys("a", "pack:debian_xfce"), sys("b", "pack:debian_xfce"), sys("c", "pack:debian_base"), sys("d", null))
        val C = app.kestrel.linux.create.CreateService
        assertTrue(C.packUsedByOther(list, "a", "debian_xfce"))
        assertEquals(false, C.packUsedByOther(list, "c", "debian_base"))
        assertEquals(false, C.packUsedByOther(list, "d", "windows"))
    }
}
