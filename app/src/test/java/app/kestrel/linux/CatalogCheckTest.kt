package app.kestrel.linux

import app.kestrel.linux.session.CatalogCheck
import app.kestrel.linux.session.CatalogStore
import app.kestrel.linux.session.MemoryCatalogState
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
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
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The check schedule and the fetch: what is requested and what is kept, with a fake server. */
class CatalogCheckTest {
    private lateinit var tmp: File
    private lateinit var tools: File
    private val state = MemoryCatalogState()
    private val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    private val logs = ArrayList<String>()
    private lateinit var store: CatalogStore

    @Before fun setUp() {
        tmp = Files.createTempDirectory("kestrel-check").toFile()
        tools = File(tmp, "tools").apply { mkdirs() }
        val d = File(tools, "share/apps-builtin").apply { mkdirs() }
        File(d, "SERIAL").writeText("3\nabc\n")
        File(d, "ORDER").writeText("firefox\n")
        CatalogStore.logger = { logs.add(it) }
        store = CatalogStore(File(tmp, "catalog"), state, { listOf(pair.public.encoded.takeLast(32).toByteArray()) })
    }

    @After fun tearDown() { tmp.deleteRecursively() }

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    /** A catalog of [serial] as a fake server holds it: description bytes and bundle bytes. */
    private class Served(val desc: ByteArray, val bundle: String, val zip: ByteArray)

    private fun serve(serial: Long): Served {
        val files = linkedMapOf("ORDER" to "firefox\n".toByteArray(), "SERIAL" to "$serial\nh\n".toByteArray(), "firefox.app" to "name\tFirefox\n".toByteArray())
        val man = files.toSortedMap().entries.joinToString("") { "${sha(it.value)}  ${it.key}\n" }.toByteArray()
        files["MANIFEST"] = man
        val o = ByteArrayOutputStream()
        ZipOutputStream(o).use { z -> for ((n, b) in files.toSortedMap()) { z.putNextEntry(ZipEntry(n)); z.write(b); z.closeEntry() } }
        val zip = o.toByteArray()
        val body = """{"kind": "kestrel-app-catalog", "format": 1, "serial": $serial, "date": "d", "bundle": "catalog-1-$serial.zip", "size": ${zip.size}, "sha256": "${sha(zip)}", "manifest": "${sha(man)}"}
""".toByteArray()
        val sig = Signature.getInstance("Ed25519").apply { initSign(pair.private); update(body) }.sign()
        return Served(Base64.getEncoder().encodeToString(sig).toByteArray() + '\n'.code.toByte() + body, "catalog-1-$serial.zip", zip)
    }

    private class Server(val s: Served?, val failing: Boolean = false) {
        val asked = ArrayList<String>()
        val fetch = CatalogCheck.Fetcher { url, _ ->
            asked.add(url.substringAfterLast('/'))
            if (failing || s == null) throw IOException("down")
            when (url.substringAfterLast('/')) { "catalog-1.txt" -> s.desc; s.bundle -> s.zip; else -> throw IOException("404") }
        }
    }

    // ---- the schedule ----

    @Test fun dueAfterSuccessAndFailure() {
        val h = 60 * 60 * 1000L
        assertTrue("never checked", CatalogCheck.due(1000 * h, 0, 0))
        assertFalse("a second check within 24 h of a success", CatalogCheck.due(1000 * h + 23 * h, 1000 * h, 0))
        assertTrue("24 h after a success", CatalogCheck.due(1000 * h + 24 * h, 1000 * h, 0))
        assertFalse("within an hour of a failure", CatalogCheck.due(1000 * h + h - 1, 0, 1000 * h))
        assertTrue("an hour after a failure", CatalogCheck.due(1000 * h + h, 0, 1000 * h))
        assertFalse("a failure after an old success: the hour counts", CatalogCheck.due(1000 * h + 30 * 60_000, 900 * h, 1000 * h))
        assertTrue("a clock that went back", CatalogCheck.due(500 * h, 1000 * h, 0))
    }

    @Test fun lowerThanBuiltinIsASuccessWithNothingDownloaded() {
        val srv = Server(serve(2))
        val r = CatalogCheck.runCheck(store, tools, "http://x/", srv.fetch)
        assertTrue(r.text, r.ok)
        assertEquals(listOf("catalog-1.txt"), srv.asked)
        assertEquals(0L, store.pending)
    }

    @Test fun equalToBuiltinIsASuccessWithNothingDownloaded() {
        val srv = Server(serve(3))
        assertTrue(CatalogCheck.runCheck(store, tools, "http://x/", srv.fetch).ok)
        assertEquals(listOf("catalog-1.txt"), srv.asked)
    }

    @Test fun newerIsDownloadedKeptAndPendingTheSameSerialAgainIsNotDownloaded() {
        val s = serve(5)
        val srv = Server(s)
        val r = CatalogCheck.runCheck(store, tools, "http://x/", srv.fetch)
        assertTrue(r.text, r.ok)
        assertEquals(listOf("catalog-1.txt", "catalog-1-5.zip"), srv.asked)
        assertEquals(5L, store.pending)
        assertTrue(File(tmp, "catalog/store/5/ORDER").isFile)
        // the same serial again: pending already, so no bundle request
        val again = Server(s)
        assertTrue(CatalogCheck.runCheck(store, tools, "http://x/", again.fetch).ok)
        assertEquals(listOf("catalog-1.txt"), again.asked)
        // a newer one replaces the pending one
        val newer = Server(serve(6))
        assertTrue(CatalogCheck.runCheck(store, tools, "http://x/", newer.fetch).ok)
        assertEquals(6L, store.pending)
    }

    @Test fun failuresAreFailuresAndKeepNothing() {
        val r = CatalogCheck.runCheck(store, tools, "http://x/", Server(null, failing = true).fetch)
        assertFalse(r.ok)
        assertTrue(r.text, r.text.contains("down"))
        // a damaged description
        val s = serve(5)
        val bad = s.desc.copyOf(); bad[0] = if (bad[0] == 'A'.code.toByte()) 'B'.code.toByte() else 'A'.code.toByte()
        val r2 = CatalogCheck.runCheck(store, tools, "http://x/", Server(Served(bad, s.bundle, s.zip)).fetch)
        assertFalse(r2.ok)
        assertTrue(r2.text, r2.text.contains("signature"))
        // a bundle with one byte changed
        val z = s.zip.copyOf(); z[z.size / 2] = (z[z.size / 2].toInt() xor 1).toByte()
        val r3 = CatalogCheck.runCheck(store, tools, "http://x/", Server(Served(s.desc, s.bundle, z)).fetch)
        assertFalse(r3.ok)
        assertEquals(0L, store.pending)
        assertFalse(File(tmp, "catalog/store/5").exists())
    }

    // ---- the fetch limits ----

    @Test fun readLimitedStopsPastTheLimit() {
        assertEquals(10, CatalogCheck.readLimited(ByteArrayInputStream(ByteArray(10)), 10).size)
        assertThrows(IOException::class.java) { CatalogCheck.readLimited(ByteArrayInputStream(ByteArray(11)), 10) }
    }

    @Test fun descriptionBiggerThan64KbIsRefused() {
        // the fake server hands over what it has; the real fetcher's limit is the second argument, and the parser refuses it as well
        val big = ByteArray(CatalogStore.MAX_DESCRIPTION + 1) { 'a'.code.toByte() }
        val r = CatalogCheck.runCheck(store, tools, "http://x/", { _, _ -> big })
        assertFalse(r.ok)
        assertTrue(r.text, r.text.contains("64"))
        // and the limit asked for is 64 KB for the description, 5 MB for the bundle
        val asked = ArrayList<Int>()
        val s = serve(5)
        CatalogCheck.runCheck(store, tools, "http://x/", { url, max -> asked.add(max); if (url.endsWith("catalog-1.txt")) s.desc else s.zip })
        assertEquals(listOf(CatalogStore.MAX_DESCRIPTION, CatalogStore.MAX_BUNDLE), asked)
    }

    @Test fun addressOverrideOnlyInDebugBuilds() {
        assertEquals(CatalogCheck.DEFAULT_URL, CatalogCheck.address(false, "http://x/"))
        assertEquals("http://x/", CatalogCheck.address(true, "http://x/"))
        assertEquals("http://x/", CatalogCheck.address(true, "http://x"))
        assertEquals(CatalogCheck.DEFAULT_URL, CatalogCheck.address(true, ""))
        assertEquals(CatalogCheck.DEFAULT_URL, CatalogCheck.address(true, null))
        assertTrue(CatalogCheck.DEFAULT_URL.startsWith("https://github.com/tuanpham-dev/kestrel-images/releases/download/catalog/"))
    }

    // ---- idle ----

    private val none = CatalogCheck.Snapshot()

    @Test fun idleWhenNothingBlocks() {
        assertTrue(CatalogCheck.idle(none))
    }

    @Test fun eachBlockerAloneBlocks() {
        assertFalse("a DesktopInstall operation", CatalogCheck.idle(none.copy(installRunning = true)))
        assertFalse("a size request", CatalogCheck.idle(none.copy(sizeRequests = 1)))
        assertFalse("a fresh running line with DesktopInstall idle (an operation from a terminal)", CatalogCheck.idle(none.copy(statusRunning = true)))
        assertFalse("a creation or Finish install", CatalogCheck.idle(none.copy(creating = true)))
        assertFalse("a Linux in its start window", CatalogCheck.idle(none.copy(starting = true)))
        assertFalse("the page's hold flag", CatalogCheck.idle(none.copy(hold = true)))
    }

    @Test fun guestReadyNeedsBothSignals() {
        val caps = "v2 multi\nv2 catalog\n"
        assertTrue(CatalogCheck.guestReady(true, caps))
        assertFalse("Running but no catalog-setup-done", CatalogCheck.guestReady(false, caps))
        assertFalse("setup done but the installer has not read the catalog", CatalogCheck.guestReady(true, "v2 multi\n"))
        assertFalse("no caps file", CatalogCheck.guestReady(true, null))
        assertFalse("a line that only contains it", CatalogCheck.guestReady(true, "x v2 catalog y\n"))
    }

    @Test fun guestReadyFromTheRunFolder() {
        val run = File(tmp, "run").apply { mkdirs() }
        assertFalse(CatalogCheck.guestReady(run))
        File(run, "catalog-setup-done").writeText("")
        assertFalse(CatalogCheck.guestReady(run))
        File(run, "desktop-caps").writeText("v2 multi\nv2 catalog\n")
        assertTrue(CatalogCheck.guestReady(run))
    }

    // ---- retries and the check window

    @Test fun retryOnlyWhenHoldOrStatusBlocks() {
        val none = CatalogCheck.Snapshot()
        assertTrue(CatalogCheck.retryWanted(true, none.copy(hold = true)))
        assertTrue(CatalogCheck.retryWanted(true, none.copy(statusRunning = true)))
        assertFalse("nothing pending", CatalogCheck.retryWanted(false, none.copy(hold = true)))
        assertFalse("an install ends with its own call", CatalogCheck.retryWanted(true, none.copy(hold = true, installRunning = true)))
        assertFalse(CatalogCheck.retryWanted(true, none.copy(statusRunning = true, starting = true)))
        assertFalse(CatalogCheck.retryWanted(true, none.copy(creating = true)))
    }

    @Test fun staleTokensDoNotTouchTheNewWindow() {
        val run = File(tmp, "run").apply { mkdirs() }
        val old = CatalogCheck.startBegan(run)
        val new = CatalogCheck.startBegan(run)
        assertTrue(new != old)
        CatalogCheck.startEnded(old)
        CatalogCheck.startRunning(old, builtin = false)
        CatalogCheck.startWithoutCatalog(old)
        assertTrue("the next attempt's window is still open", CatalogCheck.idle(CatalogCheck.Snapshot(starting = true)).not())
        CatalogCheck.startEnded(new)
    }

    @Test fun windowEndsAtRunningWithoutBuiltinCatalog() {
        val run = File(tmp, "run2").apply { mkdirs() }
        val w = CatalogCheck.Window(run, 1)
        assertTrue(w.active())
        w.runningAt = 1; w.end("Running, tools without apps-builtin")
        assertFalse(w.active())
        assertEquals("Running, tools without apps-builtin", w.reason)
    }

    @Test fun windowIsCappedAfterRunning() {
        val run = File(tmp, "run3").apply { mkdirs() }
        var now = 1_000L
        val w = CatalogCheck.Window(run, 1) { now }
        assertTrue(w.active())
        w.runningAt = now
        now += CatalogCheck.WINDOW_CAP_MS - 1
        assertTrue(w.active())
        now += 1
        assertFalse(w.active())
        assertTrue(w.reason.contains("no guest-ready signal"))
    }

    @Test fun windowEndsWhenTheGuestIsReady() {
        val run = File(tmp, "run4").apply { mkdirs() }
        val w = CatalogCheck.Window(run, 1)
        assertTrue(w.active())
        File(run, "catalog-setup-done").writeText("")
        File(run, "desktop-caps").writeText("v2 catalog\n")
        assertFalse(w.active())
    }

    @Test fun readLimitedHasAWallClockLimit() {
        var now = 0L
        val slow = object : java.io.InputStream() {
            override fun read() = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int { now += 40_000; b[off] = 1; return 1 }
        }
        assertThrows(IOException::class.java) { CatalogCheck.readLimited(slow, 1000, 100_000L) { now } }
        now = 0
        val ok = ByteArrayInputStream(ByteArray(5))
        assertEquals(5, CatalogCheck.readLimited(ok, 10, 100_000L) { now }.size)
    }
}
