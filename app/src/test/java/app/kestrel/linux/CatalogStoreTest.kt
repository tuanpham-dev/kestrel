package app.kestrel.linux

import app.kestrel.linux.session.CatalogStore
import app.kestrel.linux.session.CatalogStore.Companion.Description
import app.kestrel.linux.session.CatalogStore.Companion.Refused
import app.kestrel.linux.session.MemoryCatalogState
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * The catalog verifier and the store: every fault the verifier must refuse, the three serial cases, the attack where a "file and
 * its MANIFEST line changed together", and the state rules of `prepare`, `verifyKept` and `prune`. Key pairs and signatures are made here
 * with the JDK's own Ed25519; the app code verifies with its own [app.kestrel.linux.crypto.Ed25519].
 */
class CatalogStoreTest {
    private lateinit var tmp: File
    private lateinit var tools: File
    private lateinit var root: File
    private val state = MemoryCatalogState()
    private val keyPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val otherPair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val logs = ArrayList<String>()
    private lateinit var store: CatalogStore

    private fun raw(pair: java.security.KeyPair): ByteArray = pair.public.encoded.takeLast(32).toByteArray()
    private fun store(vararg keys: ByteArray) = CatalogStore(root, state, { keys.toList() })

    @Before fun setUp() {
        tmp = Files.createTempDirectory("kestrel-catalog").toFile()
        tools = File(tmp, "tools").apply { mkdirs() }
        root = File(tmp, "catalog")
        builtin(1)
        CatalogStore.logger = { logs.add(it) }
        store = store(raw(keyPair))
    }

    @After fun tearDown() { tmp.deleteRecursively() }

    private fun builtin(serial: Long) {
        val d = File(tools, "share/apps-builtin").apply { mkdirs() }
        File(d, "SERIAL").writeText("$serial\nabc\n")
        File(d, "ORDER").writeText("firefox\n")
    }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** A made catalog: the files, the zip and the description (signed with [pair]). */
    private class Made(val desc: ByteArray, val zip: ByteArray, val files: Map<String, ByteArray>)

    private fun zipOf(files: Map<String, ByteArray>, dirs: List<String> = emptyList()): ByteArray {
        val o = ByteArrayOutputStream()
        ZipOutputStream(o).use { z ->
            for (d in dirs) { z.putNextEntry(ZipEntry("$d/")); z.closeEntry() }
            for ((n, b) in files) {
                z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry()
            }
        }
        return o.toByteArray()
    }

    private fun describe(zip: ByteArray, serial: Long, manifest: ByteArray, pair: java.security.KeyPair = keyPair,
                         format: Int = 1, kind: String = "kestrel-app-catalog", sizeOverride: Long? = null, sha: String? = null,
                         bundle: String = "catalog-1-$serial.zip"): ByteArray {
        val body = """{
  "kind": "$kind",
  "format": $format,
  "serial": $serial,
  "date": "2026-11-19T00:00:00Z",
  "bundle": "$bundle",
  "size": ${sizeOverride ?: zip.size.toLong()},
  "sha256": "${sha ?: sha(zip)}",
  "manifest": "${sha(manifest)}"
}
""".toByteArray()
        val sig = Signature.getInstance("Ed25519").apply { initSign(pair.private); update(body) }.sign()
        return Base64.getEncoder().encodeToString(sig).toByteArray() + '\n'.code.toByte() + body
    }

    private fun make(serial: Long, extra: Map<String, String> = emptyMap(), pair: java.security.KeyPair = keyPair, mutate: (MutableMap<String, ByteArray>) -> Unit = {}): Made {
        val files = LinkedHashMap<String, ByteArray>()
        files["ORDER"] = "firefox\nvlc\n".toByteArray()
        files["SERIAL"] = "$serial\nhash\n".toByteArray()
        files["firefox.app"] = "name\tFirefox\n".toByteArray()
        files["keys/a.asc"] = "key".toByteArray()
        for ((n, c) in extra) files[n] = c.toByteArray()
        fun manifest() = files.filterKeys { it != "MANIFEST" }.toSortedMap().entries.joinToString("") { "${sha(it.value)}  ${it.key}\n" }.toByteArray()
        files["MANIFEST"] = manifest()
        mutate(files)
        val zip = zipOf(files.toSortedMap())
        return Made(describe(zip, serial, files["MANIFEST"]!!, pair), zip, files)
    }

    private fun parse(m: Made, vararg keys: ByteArray = arrayOf(raw(keyPair))) = CatalogStore.parseDescription(m.desc, keys.toList())

    private fun refused(block: () -> Unit): String = assertThrows(Refused::class.java) { block() }.message!!

    private fun keepPending(m: Made): Description {
        val d = parse(m)
        store.keep(m.desc, m.zip, d, tools)
        return d
    }

    // ---- the description ----

    @Test fun goodCatalogParsesAndUnpacks() {
        val m = make(7)
        val d = parse(m)
        assertEquals(7L, d.serial)
        val out = File(tmp, "out")
        CatalogStore.unpack(m.zip, d, out)
        assertEquals("firefox\nvlc\n", File(out, "ORDER").readText())
        assertEquals("key", File(out, "keys/a.asc").readText())
    }

    @Test fun signatureFaults() {
        val m = make(7)
        // one signature byte changed
        val bad = m.desc.copyOf(); bad[0] = if (bad[0] == 'A'.code.toByte()) 'B'.code.toByte() else 'A'.code.toByte()
        assertTrue(refused { CatalogStore.parseDescription(bad, listOf(raw(keyPair))) }.contains("signature"))
        // one byte of the signed text changed
        val body = m.desc.copyOf(); body[body.size - 5] = (body[body.size - 5].toInt() xor 1).toByte()
        assertTrue(refused { CatalogStore.parseDescription(body, listOf(raw(keyPair))) }.contains("signature"))
        // signed with a key that is not in the list
        val foreign = make(7, pair = otherPair)
        assertTrue(refused { parse(foreign) }.contains("signature"))
        // no keys at all
        assertTrue(refused { CatalogStore.parseDescription(m.desc, emptyList()) }.contains("signature"))
        // no signature line, not base64
        assertTrue(refused { CatalogStore.parseDescription("{}".toByteArray(), listOf(raw(keyPair))) }.isNotEmpty())
        assertTrue(refused { CatalogStore.parseDescription("!!!\n{}".toByteArray(), listOf(raw(keyPair))) }.contains("base64"))
    }

    @Test fun twoKeyListAcceptsEitherKey() {
        val a = make(7, pair = keyPair)
        val b = make(8, pair = otherPair)
        val both = listOf(raw(keyPair), raw(otherPair))
        assertEquals(7L, CatalogStore.parseDescription(a.desc, both).serial)
        assertEquals(8L, CatalogStore.parseDescription(b.desc, both).serial)
        assertEquals(7L, CatalogStore.parseDescription(a.desc, both.reversed()).serial)
    }

    @Test fun wrongKindFormatAndFields() {
        val z = zipOf(mapOf("a" to ByteArray(1)))
        val man = ByteArray(1)
        assertTrue(refused { CatalogStore.parseDescription(describe(z, 3, man, format = 2), listOf(raw(keyPair))) }.contains("format"))
        assertTrue(refused { CatalogStore.parseDescription(describe(z, 3, man, kind = "other"), listOf(raw(keyPair))) }.contains("kind"))
        assertTrue(refused { CatalogStore.parseDescription(describe(z, 3, man, bundle = "catalog-1-4.zip"), listOf(raw(keyPair))) }.contains("bundle"))
        assertTrue(refused { CatalogStore.parseDescription(describe(z, 3, man, sha = "zz"), listOf(raw(keyPair))) }.contains("hex"))
        assertTrue(refused { CatalogStore.parseDescription(describe(z, 0, man, bundle = "catalog-1-0.zip"), listOf(raw(keyPair))) }.contains("serial"))
    }

    @Test fun descriptionOver64KbRefusedAndNestedJsonRefused() {
        val big = ByteArray(CatalogStore.MAX_DESCRIPTION + 1) { 'a'.code.toByte() }
        assertTrue(refused { CatalogStore.parseDescription(big, listOf(raw(keyPair))) }.contains("64"))
        // signed, but not a flat object
        val body = """{"kind": {"a": 1}}""".toByteArray()
        val sig = Signature.getInstance("Ed25519").apply { initSign(keyPair.private); update(body) }.sign()
        val desc = Base64.getEncoder().encodeToString(sig).toByteArray() + '\n'.code.toByte() + body
        assertTrue(refused { CatalogStore.parseDescription(desc, listOf(raw(keyPair))) }.contains("JSON"))
    }

    // ---- serials ----

    @Test fun serialBelowEqualAndAboveTheFloor() {
        val d5 = parse(make(5))
        assertFalse("below the floor", CatalogStore.acceptable(d5, 9, 0, 9))
        assertFalse("equal to the floor and chosen", CatalogStore.acceptable(d5, 5, 0, 5))
        assertTrue("equal to the floor, not chosen (a dropped catalog may come again)", CatalogStore.acceptable(d5, 5, 0, 1))
        assertTrue("above the floor", CatalogStore.acceptable(d5, 4, 0, 4))
        assertFalse("already pending", CatalogStore.acceptable(d5, 4, 5, 4))
        assertFalse("below the pending one", CatalogStore.acceptable(d5, 4, 6, 4))
    }

    @Test fun betweenBuiltinAndFloorIsRefused() {
        // built-in 3, a catalog 9 was chosen once (floor 9); a catalog 6 is above the built-in but not above the floor
        builtin(3)
        state.floor = 9
        assertEquals(9L, store.effectiveFloor(tools))
        assertFalse(CatalogStore.acceptable(parse(make(6)), store.effectiveFloor(tools), store.pending, 3))
        assertTrue(CatalogStore.acceptable(parse(make(10)), store.effectiveFloor(tools), store.pending, 3))
        // the built-in serial is a floor of its own: equal wins for built-in
        state.floor = 0
        assertEquals(3L, store.effectiveFloor(tools))
        assertFalse(CatalogStore.acceptable(parse(make(3)), store.effectiveFloor(tools), 0, 3))
    }

    // ---- the bundle ----

    @Test fun bundleFaults() {
        val m = make(7)
        val d = parse(m)
        val out = File(tmp, "o1")
        // one byte of the zip changed after signing
        val flipped = m.zip.copyOf(); flipped[flipped.size / 2] = (flipped[flipped.size / 2].toInt() xor 1).toByte()
        assertTrue(refused { CatalogStore.unpack(flipped, d, out) }.contains("sha256"))
        // wrong size in the description
        val bigger = describe(m.zip, 7, m.files["MANIFEST"]!!, sizeOverride = m.zip.size + 1L)
        assertTrue(refused { CatalogStore.unpack(m.zip, CatalogStore.parseDescription(bigger, listOf(raw(keyPair))), out) }.contains("bytes"))
        // over 5 MB (padded, correctly signed)
        val pad = make(7) { it["pad.bin"] = ByteArray(6 * 1024 * 1024).also { b -> java.util.Random(1).nextBytes(b) } }
        val pd = CatalogStore.parseDescription(pad.desc, listOf(raw(keyPair)))
        assertTrue(refused { CatalogStore.unpack(pad.zip, pd, out) }.contains("5 MB"))
        assertFalse(out.exists())
    }

    @Test fun fileNotInManifestAndManifestLineWithoutFile() {
        // extra file in the zip that MANIFEST lacks (signature and zip hash right)
        val files = make(7).files.toMutableMap().also { it["EXTRA"] = "x".toByteArray() }
        val zip = zipOf(files.toSortedMap())
        val d = CatalogStore.parseDescription(describe(zip, 7, files["MANIFEST"]!!), listOf(raw(keyPair)))
        assertTrue(refused { CatalogStore.unpack(zip, d, File(tmp, "o")) }.contains("not in MANIFEST"))
        // a MANIFEST line for a file that is not there
        val m = make(7) { it["MANIFEST"] = it["MANIFEST"]!! + "${sha(ByteArray(0))}  ghost\n".toByteArray() }
        assertTrue(refused { CatalogStore.unpack(m.zip, parse(m), File(tmp, "o")) }.contains("not there"))
    }

    @Test fun fileAndItsManifestLineChangedTogetherIsRefused() {
        // the attacker edits a file and its MANIFEST line; the zip hash is changed too, and only the signed manifest hash catches it
        val good = make(7)
        val d = parse(good)
        val files = good.files.toMutableMap()
        files["firefox.app"] = "name\tEvil\n".toByteArray()
        files["MANIFEST"] = files.filterKeys { it != "MANIFEST" }.toSortedMap().entries.joinToString("") { "${sha(it.value)}  ${it.key}\n" }.toByteArray()
        val zip = zipOf(files.toSortedMap())
        // the description is the signed one, but its size and zip hash are set to match the new zip (a mirror that rewrote them cannot sign)
        val forged = Description(d.serial, d.date, d.bundle, zip.size.toLong(), sha(zip), d.manifest)
        assertTrue(refused { CatalogStore.unpack(zip, forged, File(tmp, "o")) }.contains("MANIFEST hash"))
    }

    @Test fun fileChangedWithoutItsManifestLine() {
        val m = make(7)
        val files = m.files.toMutableMap().also { it["firefox.app"] = "name\tEvil\n".toByteArray() }
        val zip = zipOf(files.toSortedMap())
        val d = CatalogStore.parseDescription(describe(zip, 7, files["MANIFEST"]!!), listOf(raw(keyPair)))
        assertTrue(refused { CatalogStore.unpack(zip, d, File(tmp, "o")) }.contains("differs from MANIFEST"))
    }

    @Test fun badEntryNamesAndKinds() {
        for (name in listOf("../evil", "/abs", "a/../b", "a//b", "a b", "a\\b", "./x", "a/./b", "dir/", "é")) {
            val files = mapOf("ORDER" to "x\n".toByteArray(), name to "y".toByteArray())
            val zip = try { zipOf(files) } catch (_: Exception) { continue }
            val d = Description(7, "", "catalog-1-7.zip", zip.size.toLong(), sha(zip), sha(ByteArray(0)))
            refused { CatalogStore.unpack(zip, d, File(tmp, "o")) }
        }
        // a directory entry
        val dirZip = zipOf(mapOf("ORDER" to "x\n".toByteArray()), dirs = listOf("keys"))
        val dd = Description(7, "", "catalog-1-7.zip", dirZip.size.toLong(), sha(dirZip), sha(ByteArray(0)))
        assertTrue(refused { CatalogStore.unpack(dirZip, dd, File(tmp, "o")) }.contains("directory"))
        assertFalse(File(tmp, "o").exists())
    }

    @Test fun twoEntriesOfOneNameAreRefused() {
        val files = make(7).files.toMutableMap().also { it["ORDEX"] = it["ORDER"]!! }
        val zip = zipOf(files.toSortedMap())
        // the JDK's writer refuses a name twice: rename the second entry in the bytes (same length, the CRC does not cover names)
        val at = String(zip, Charsets.ISO_8859_1)
        var i = at.indexOf("ORDEX")
        while (i >= 0) { "ORDER".toByteArray().copyInto(zip, i); i = at.indexOf("ORDEX", i + 1) }
        val d = Description(7, "", "catalog-1-7.zip", zip.size.toLong(), sha(zip), sha(files["MANIFEST"]!!))
        assertTrue(refused { CatalogStore.unpack(zip, d, File(tmp, "o")) }.contains("twice"))
    }

    @Test fun serialInsideTheBundleMustMatch() {
        val m = make(7) { it["SERIAL"] = "6\nh\n".toByteArray(); it["MANIFEST"] = it.filterKeys { k -> k != "MANIFEST" }.toSortedMap().entries.joinToString("") { e -> "${sha(e.value)}  ${e.key}\n" }.toByteArray() }
        assertTrue(refused { CatalogStore.unpack(m.zip, parse(m), File(tmp, "o")) }.contains("SERIAL"))
    }

    @Test fun entryLargerThanItsStatedSizeIsRefused() {
        // stored entries whose local header states 1 byte less than the data holds (the header is what a streaming reader trusts)
        val files = make(7).files.toSortedMap()
        val o = ByteArrayOutputStream()
        ZipOutputStream(o).use { z ->
            for ((n, b) in files) {
                val e = ZipEntry(n)
                e.method = ZipEntry.STORED; e.size = b.size.toLong(); e.compressedSize = b.size.toLong()
                e.crc = java.util.zip.CRC32().also { c -> c.update(b) }.value
                z.putNextEntry(e); z.write(b); z.closeEntry()
            }
        }
        val zip = o.toByteArray()
        // first local header: compressed size at 18, size at 22 (little endian)
        for (at in intArrayOf(18, 22)) {
            val v = (zip[at].toInt() and 0xff) or ((zip[at + 1].toInt() and 0xff) shl 8)
            zip[at] = ((v - 1) and 0xff).toByte(); zip[at + 1] = (((v - 1) shr 8) and 0xff).toByte()
        }
        val d = Description(7, "", "catalog-1-7.zip", zip.size.toLong(), sha(zip), sha(files["MANIFEST"]!!))
        refused { CatalogStore.unpack(zip, d, File(tmp, "o")) }
        assertFalse("nothing is written", File(tmp, "o").exists())
    }

    @Test fun anInterruptedUnpackLeavesNoStoreFolder() {
        // the files are written to store/.tmp-… and renamed whole: a refused bundle leaves neither
        val m = make(7) { it["firefox.app"] = "tampered".toByteArray() }
        val d = parse(m)
        refused { store.keep(m.desc, m.zip, d, tools) }
        val names = File(root, "store").list()?.toList().orEmpty()
        assertTrue("store holds $names", names.isEmpty())
    }

    // ---- the log ----

    @Test fun logKeepsTheLastTwoHundredDatedLines() {
        val f = File(tmp, "logs/catalog.log")
        for (i in 1..250) CatalogStore.appendLog(f, "line $i", 1_700_000_000_000L)
        val lines = f.readLines()
        assertEquals(CatalogStore.LOG_LINES, lines.size)
        assertTrue(lines.first().endsWith("line 51"))
        assertTrue(lines.last().endsWith("line 250"))
        assertTrue(lines.first().matches(Regex("\\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d line 51")))
        CatalogStore.appendLog(f, "two\nlines", 1_700_000_000_000L)
        assertEquals(CatalogStore.LOG_LINES, f.readLines().size)
    }

    @Test fun switchesAreLogged() {
        store.prepare(tools)
        keepPending(make(5))
        store.choosePending()
        assertTrue(logs.toString(), logs.any { it == "chosen built-in 1" })
        assertTrue(logs.toString(), logs.any { it == "chosen downloaded 5" })
    }

    // ---- the store ----

    private fun link() = Files.readSymbolicLink(File(root, "current").toPath()).toString()

    @Test fun prepareMakesBuiltinCurrentAndNeverChoosesPending() {
        val dir = store.prepare(tools)
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
        assertEquals(File(tools, "share/apps-builtin"), dir)
        keepPending(make(5))
        val gen = store.generation
        val again = store.prepare(tools)
        assertEquals("current stays", CatalogStore.BUILTIN_TARGET, link())
        assertEquals(gen, store.generation)
        assertEquals(File(tools, "share/apps-builtin"), again)
        assertEquals(5L, store.pending)
        assertTrue(File(root, "store/5/ORDER").isFile)
        assertTrue(File(root, "store/5.txt").isFile)
        assertEquals(0L, state.floor)
    }

    @Test fun choosePendingSwitchesRaisesFloorAndTheNextOneDoomsTheOld() {
        store.prepare(tools)
        keepPending(make(5))
        assertTrue(store.choosePending())
        assertEquals("store/5", link())
        assertEquals(5L, state.floor)
        assertEquals(0L, store.pending)
        assertEquals(File(root, "store/5"), store.chosenDir(tools))
        assertTrue(store.generation > 0)
        keepPending(make(6))
        assertTrue(store.choosePending())
        assertEquals("store/6", link())
        // the old chosen folder is deleted by prune unless a Linux started on it
        store.prune(setOf("5"))
        assertTrue(File(root, "store/5").isDirectory)
        assertTrue(File(root, "store/6").isDirectory)
        store.prune(emptySet())
        assertFalse(File(root, "store/5").exists())
        assertFalse(File(root, "store/5.txt").exists())
        assertTrue(File(root, "store/6").isDirectory)
        assertEquals("store/6", link())
    }

    @Test fun pendingFolderIsReplacedByANewerOne() {
        store.prepare(tools)
        keepPending(make(5))
        keepPending(make(6))
        assertEquals(6L, store.pending)
        store.prune(emptySet())
        assertFalse(File(root, "store/5").exists())
        assertTrue(File(root, "store/6").isDirectory)
    }

    @Test fun damagedChosenDownloadGoesBackToBuiltinBeforeItsFolderIsDeleted() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        assertEquals("store/5", link())
        File(root, "store/5/firefox.app").writeText("name\tTampered\n")
        store.verifyKept()
        assertEquals("current points at built-in first", CatalogStore.BUILTIN_TARGET, link())
        assertFalse("nothing holds it: gone at once", File(root, "store/5").exists())
        assertEquals(File(tools, "share/apps-builtin"), store.chosenDir(tools))
        // the floor stays: the damaged serial is not accepted again
        assertEquals(5L, state.floor)
    }

    @Test fun damagedChosenFolderHeldByALinuxGoesWhenItIsReleased() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        val holder = Any()
        store.use(holder, "5")
        File(root, "store/5/firefox.app").writeText("name\tTampered\n")
        store.verifyKept()
        assertTrue("a running Linux holds it", File(root, "store/5").isDirectory)
        store.release(holder)
        assertFalse("gone as soon as nothing holds it", File(root, "store/5").exists())
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
    }

    @Test fun damagedPendingIsForgottenAndDoomed() {
        store.prepare(tools)
        keepPending(make(5))
        File(root, "store/5/ORDER").appendText("extra\n")
        store.prepare(tools)
        assertEquals(0L, store.pending)
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
        store.prune(emptySet())
        assertFalse(File(root, "store/5").exists())
        assertTrue(logs.any { it.contains("kept catalog 5") })
    }

    @Test fun extraFileOrLinkInAKeptFolderIsDamage() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        File(root, "store/5/new-file").writeText("x")
        store.verifyKept()
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
        keepPending(make(6)); store.choosePending()
        Files.createSymbolicLink(File(root, "store/6/ln").toPath(), java.nio.file.Paths.get("/etc/passwd"))
        store.verifyKept()
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
    }

    @Test fun keptDescriptionNeedsAKeyOfTheListAtEveryCheck() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        val other = store(raw(otherPair))
        other.verifyKept()
        assertEquals("a store whose key list lost the signing key drops the download", CatalogStore.BUILTIN_TARGET, link())
    }

    @Test fun pendingNotAboveTheNewBuiltinIsDroppedNotChosen() {
        store.prepare(tools)
        keepPending(make(5))
        builtin(5) // an APK update raised the built-in serial before any prepare() ran in this process
        assertFalse(store.choosePending(tools))
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
        assertEquals(0L, store.pending)
        builtin(5); keepPending(make(6))
        assertTrue(store.choosePending(tools))
        assertEquals("store/6", link())
    }

    @Test fun downloadNotAboveBuiltinGoesBack() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        builtin(5) // the app now ships serial 5 itself
        store.prepare(tools)
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
        builtin(7); keepPending(make(9)); store.choosePending()
        assertEquals("store/9", link())
        builtin(9)
        store.prepare(tools)
        assertEquals("equal serial: built-in wins", CatalogStore.BUILTIN_TARGET, link())
    }

    @Test fun chosenIsReadFromTheLinkNotFromTheHighestInStore() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        keepPending(make(8)) // pending, higher in the store
        assertEquals(CatalogStore.Chosen.Download(5), store.chosen())
        assertEquals(File(root, "store/5"), store.chosenDir(tools))
        // a link that names something else is no choice: prepare puts built-in
        File(root, "current").delete()
        Files.createSymbolicLink(File(root, "current").toPath(), java.nio.file.Paths.get("../x"))
        assertNull(store.chosen())
        store.prepare(tools)
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
    }

    @Test fun missingChosenFolderGoesBackToBuiltin() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        File(root, "store/5").deleteRecursively()
        store.prepare(tools)
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
    }

    @Test fun refusedKeepLeavesNothingBehind() {
        store.prepare(tools)
        val m = make(5)
        val bad = m.zip.copyOf(); bad[bad.size / 2] = (bad[bad.size / 2].toInt() xor 1).toByte()
        assertThrows(Refused::class.java) { store.keep(m.desc, bad, parse(m), tools) }
        assertEquals(0L, store.pending)
        val left = File(root, "store").list()!!.toList()
        assertTrue("store holds $left", left.isEmpty())
    }

    @Test fun useRegistryProtectsFoldersAndPruneRemovesLeftoverTemps() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        keepPending(make(6)); store.choosePending()
        val holder = Any()
        store.use(holder, "5")
        File(root, "store/.tmp-9-1").mkdirs()
        store.prune(store.inUseNow())
        assertTrue(File(root, "store/5").isDirectory)
        assertFalse(File(root, "store/.tmp-9-1").exists())
        store.release(holder)
        store.prune(store.inUseNow())
        assertFalse(File(root, "store/5").exists())
    }

    // ---- the floor, held folders, failed switches and the script's catalog ----

    @Test fun droppedDamagedCatalogAtTheFloorCanBeFetchedAgain() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        File(root, "store/5/firefox.app").writeText("name\tTampered\n")
        store.verifyKept() // back to built-in, folder deleted; the floor stays 5
        assertEquals(5L, state.floor)
        assertTrue("equal to the floor, nothing of 5 is chosen", store.acceptable(parse(make(5)), tools))
        assertFalse("below the floor", store.acceptable(parse(make(4)), tools))
        store.prune(emptySet())
        keepPending(make(5))
        assertEquals(5L, store.pending)
        assertTrue(store.choosePending())
        assertEquals("store/5", link())
        assertFalse("now it is the chosen one", store.acceptable(parse(make(5)), tools))
    }

    @Test fun keepRefusesWhatIsNotAboveTheFloor() {
        store.prepare(tools)
        builtin(3)
        assertTrue(refused { keepPending(make(3)) }.contains("serial 3"))
        assertTrue(refused { keepPending(make(2)) }.contains("serial 2"))
        keepPending(make(5)); store.choosePending()
        assertEquals(5L, store.effectiveFloor(tools))
        assertTrue("the chosen one", refused { keepPending(make(5)) }.contains("serial 5"))
        assertTrue("below the floor", refused { keepPending(make(4)) }.contains("serial 4"))
        assertEquals("store/5", link())
        assertEquals(0L, store.pending)
        // below the pending one
        keepPending(make(8))
        assertTrue(refused { keepPending(make(7)) }.contains("pending 8"))
        assertEquals(8L, store.pending)
        assertTrue(File(root, "store/8").isDirectory)
    }

    @Test fun effectiveFloorIncludesTheChosenDownload() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        state.floor = 0 // a floor that was lost: the chosen download still holds the line
        assertEquals(5L, store.effectiveFloor(tools))
    }

    @Test fun keepRefusesAFolderARunningLinuxHolds() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        File(root, "store/5/firefox.app").writeText("name\tTampered\n")
        store.verifyKept()
        val holder = Any()
        store.use(holder, "5") // a Linux that started on it still runs
        assertTrue(refused { keepPending(make(5)) }.contains("in use"))
        store.release(holder)
        keepPending(make(5))
        assertEquals(5L, store.pending)
    }

    @Test fun floorIsSavedBeforeTheSwitchAndAFailureAbortsIt() {
        val failing = object : app.kestrel.linux.session.CatalogState {
            var failFloor = false
            override var floor = 0L
                set(v) { if (failFloor) throw java.io.IOException("disk full"); field = v }
            override var pending = 0L
            override var doomed: Set<String> = emptySet()
        }
        val st = CatalogStore(root, failing, { listOf(raw(keyPair)) })
        st.prepare(tools)
        val m = make(5)
        st.keep(m.desc, m.zip, parse(m), tools)
        failing.failFloor = true
        assertFalse(st.choosePending())
        assertEquals("not switched", CatalogStore.BUILTIN_TARGET, link())
        assertEquals("still pending", 5L, failing.pending)
        assertTrue(logs.any { it.contains("cannot save the floor") })
        failing.failFloor = false
        assertTrue(st.choosePending())
        assertEquals("store/5", link())
        assertEquals(5L, failing.floor)
    }

    @Test fun keptFilesAndFoldersAreReadableByTheGuest() {
        store.prepare(tools)
        keepPending(make(5))
        val perms = { f: File -> java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(f.toPath())) }
        for (d in listOf("store", "store/5", "store/5/keys")) assertEquals(d, "rwxr-xr-x", perms(File(root, d)))
        for (f in listOf("store/5/ORDER", "store/5/keys/a.asc", "store/5.txt")) assertEquals(f, "rw-r--r--", perms(File(root, f)))
        assertEquals("rwxr-xr-x", perms(root))
    }

    @Test fun aFailingPrepareFallsBackToBuiltinAndAFailingFallbackIsUnsafe() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        assertEquals("store/5", link())
        val broken = object : app.kestrel.linux.session.CatalogState {
            override var floor = 0L
            override var pending: Long
                get() = throw IllegalStateException("state unreadable")
                set(_) {}
            override var doomed: Set<String> = emptySet()
        }
        // prepare fails on the state; the fallback points current at built-in
        assertEquals(CatalogStore.Prepared.Ready, CatalogStore(root, broken, { listOf(raw(keyPair)) }).prepareAndUse(Any(), tools))
        assertEquals(CatalogStore.BUILTIN_TARGET, link())
        // the catalog folder cannot even be made (a file is in the way): neither prepare, the built-in link nor removing it works
        val blocked = File(tmp, "blocked").apply { writeText("a file where the folder should be") }
        val st = CatalogStore(File(blocked, "catalog"), broken, { emptyList() })
        assertEquals(CatalogStore.Prepared.Unsafe, st.prepareAndUse(Any(), tools))
        assertTrue(logs.any { it.contains("cannot point current at built-in either") })
    }

    @Test fun anAbandonedStartRegistersNothingAndChangesNothing() {
        val holder = "session-1"
        assertEquals(CatalogStore.Prepared.Abandoned, store.prepareAndUse(holder, tools) { false })
        assertFalse("no current made", File(root, "current").exists() || Files.isSymbolicLink(File(root, "current").toPath()))
        assertTrue(store.inUseNow().isEmpty())
        // a live attempt after it holds its own, and releasing the dead one's key takes nothing from it
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        assertEquals(CatalogStore.Prepared.Ready, store.prepareAndUse("session-2", tools) { true })
        store.release(holder)
        assertEquals(setOf("5"), store.inUseNow())
    }

    @Test fun aSwitchGivesTheNewTargetToEveryHolderAndACreationSurvivesAPrune() {
        store.prepare(tools)
        keepPending(make(5)); store.choosePending()
        val creation = Any()
        val session = Any()
        assertEquals(CatalogStore.Prepared.Ready, store.prepareAndUse(creation, tools))
        assertEquals(CatalogStore.Prepared.Ready, store.prepareAndUse(session, tools))
        keepPending(make(6)); store.choosePending()
        keepPending(make(7)); store.choosePending()
        // 5 and 6 were seen by both through `current`, 7 too; none is deleted while a holder lives
        store.prune(store.inUseNow())
        for (n in listOf("5", "6", "7")) assertTrue("store/$n", File(root, "store/$n").isDirectory)
        store.release(creation)
        store.prune(store.inUseNow())
        for (n in listOf("5", "6", "7")) assertTrue("the session still holds store/$n", File(root, "store/$n").isDirectory)
        store.release(session)
        store.prune(store.inUseNow())
        assertFalse(File(root, "store/5").exists())
        assertFalse(File(root, "store/6").exists())
        assertTrue(File(root, "store/7").isDirectory)
    }

    // ---- a catalog built by tools/catalog.sh, when one has been built ----

    @Test fun catalogBuiltByTheScriptVerifies() {
        var d: File? = File("").absoluteFile
        while (d != null && !File(d, "build/catalog/catalog-1.txt").exists()) d = d.parentFile
        assumeTrue("no build/catalog (tools/catalog.sh build --test)", d != null)
        val pub = File(d, "rootfs/keys/catalog-test.pub")
        assumeTrue(pub.isFile)
        val key = app.kestrel.linux.crypto.Ed25519.publicKeyFromPem(pub.readText())!!
        val text = File(d, "build/catalog/catalog-1.txt").readBytes()
        val desc = try { CatalogStore.parseDescription(text, listOf(key)) } catch (e: Refused) { assumeTrue("build/catalog is not signed with the test key: ${e.message}", false); return }
        val zip = File(d, "build/catalog/${desc.bundle}").readBytes()
        val out = File(tmp, "built")
        CatalogStore.unpack(zip, desc, out)
        assertTrue(File(out, "ORDER").isFile)
    }
}
