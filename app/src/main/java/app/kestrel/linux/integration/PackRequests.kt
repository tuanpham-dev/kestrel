package app.kestrel.linux.integration

import app.kestrel.linux.packs.PackState
import app.kestrel.linux.packs.Packs
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * The Windows bundle's pack, handed to the Linux system. The guest (`kestrel-app`) writes `pack<TAB>windows` on the to-host
 * FIFO; the app fetches the pack from Google Play, puts the bundle file in a folder the guest sees read-only as /run/kestrel/packs
 * and tells how it goes in `windows.status` there, one line replaced as it changes:
 *
 *   progress DONE TOTAL    bytes of the pack so far
 *   waiting TEXT           the download waits (for Wi-Fi)
 *   needs-foreground       Play wants Kestrel in front to go on
 *   error TEXT             it did not arrive; TEXT is the sentence for the person
 *   ready FILE             FILE is in the folder
 *
 * The guest cannot delete from the read-only folder: when it has copied the file (or gave up) it writes
 * `packdone<TAB>windows` on the FIFO and the app empties the folder.
 *
 * The folder is the app's own and read-only to the guest, and every name here is made without following links: a link, a
 * file or a FIFO found where a folder or file of ours belongs is replaced, never opened through.
 */
object PackRequests {
    /** The only pack the guest may ask for. */
    const val WINDOWS = "windows"

    /** The pack named by a request line (`pack<TAB>NAME`) of the Play variant; null for any other line, name or variant. */
    fun parse(line: String, play: Boolean): String? = named("pack", line, play)

    /** The pack named by a `packdone<TAB>NAME` line (the guest has the file, or gave up); null for any other line. */
    fun parseDone(line: String, play: Boolean): String? = named("packdone", line, play)

    private fun named(verb: String, line: String, play: Boolean): String? {
        if (!play) return null
        val f = line.split('\t')
        return if (f.size == 2 && f[0] == verb && f[1] == WINDOWS) WINDOWS else null
    }

    private val NOFOLLOW = arrayOf(LinkOption.NOFOLLOW_LINKS)

    private fun attrs(f: File): BasicFileAttributes? =
        try { Files.readAttributes(f.toPath(), BasicFileAttributes::class.java, *NOFOLLOW) } catch (_: java.io.IOException) { null }

    /** Removes [f] (and, for a real folder, what is in it) without following any link. */
    fun removeNoFollow(f: File) {
        val a = attrs(f) ?: return
        if (a.isDirectory) f.listFiles()?.forEach { removeNoFollow(it) }
        try { Files.deleteIfExists(f.toPath()) } catch (_: java.io.IOException) {}
    }

    /**
     * The folder the bundle is handed over in: `base` is the app's own folder (outside the Linux system's files, bound
     * read-only at /run/kestrel/packs), so the guest can only read it. Every write still checks that the folder is the
     * real folder this object made, not a link in its place, so nothing is ever written through a link.
     */
    class Handover(private val base: File) {
        private var key: Any? = null
        private var made = false

        /** The folder as a path, for status lines the guest reads. */
        val dir: File get() = base

        /** [base] as a real folder of ours, empty: whatever else is there (a link, a file, a FIFO) goes. False when it cannot be made. */
        @Synchronized fun fresh(): Boolean {
            removeNoFollow(base)
            made = false
            return try {
                Files.createDirectories(base.parentFile.toPath())
                Files.createDirectory(base.toPath())
                key = attrs(base)?.fileKey()
                made = true
                true
            } catch (_: java.io.IOException) { false }
        }

        /** Nothing of a pack is left: the folder and what is in it go. */
        @Synchronized fun clear() { removeNoFollow(base); made = false }

        /** [base] is still the folder [fresh] made. */
        private fun intact(): Boolean {
            if (!made) return false
            val a = attrs(base) ?: return false
            return a.isDirectory && !a.isSymbolicLink && (key == null || a.fileKey() == null || a.fileKey() == key)
        }

        /** Writes [text] as the whole content of [name]: a new file renamed over whatever is there. */
        @Synchronized fun writeFile(name: String, text: String): Boolean = intact() && place(base, name) { o -> o.write(text.toByteArray()) }

        /** Copies [src] to [name] the same way. */
        @Synchronized fun copyFile(name: String, src: File): Boolean =
            intact() && place(base, name) { o -> src.inputStream().use { it.copyTo(o, 1 shl 20) } }
    }

    private fun place(dir: File, name: String, write: (java.io.OutputStream) -> Unit): Boolean {
        if (!name.matches(Regex("[A-Za-z0-9._-]+")) || name == "." || name == "..") return false
        val tmp = File(dir, ".$name.tmp")
        return try {
            removeNoFollow(tmp)
            // CREATE_NEW: never opens an existing name, a link included
            Files.newOutputStream(tmp.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { write(it) }
            val dest = File(dir, name)
            val a = attrs(dest)
            if (a != null && a.isDirectory) removeNoFollow(dest)
            try { Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE) }
            catch (_: AtomicMoveNotSupportedException) { Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING) }
            true
        } catch (_: java.io.IOException) { removeNoFollow(tmp); false }
    }

    /** The status line for [s] (see the list above); [file] is the bundle's name when it is [PackState.Ready]. */
    fun statusLine(s: PackState, file: String? = null): String = when (s) {
        is PackState.Progress -> "progress ${s.done} ${s.total}"
        PackState.WaitingForWifi -> "waiting ${s.text()}"
        PackState.NeedsForeground -> "needs-foreground"
        is PackState.Ready -> if (file != null) "ready $file" else "error The bundle could not be handed over."
        else -> "error ${s.text().replace('\n', ' ')}"
    }

    /** The one regular file in a pack's [folder] (the bundle), or null. */
    fun bundleIn(folder: File): File? =
        folder.listFiles()?.filter { attrs(it)?.isRegularFile == true }?.singleOrNull()

    /**
     * The Windows pack's request from the guest: Google Play delivers the pack, the bundle goes to the hand-over folder, the
     * progress and result to `NAME.status` there. The same request while one runs makes the folder again and repeats the last
     * status line, so a guest that lost the first one's folder or status can go on. [stop] ends a running request (the pack is
     * cancelled) and empties the folder. [run] starts work off the calling thread: a name and the work.
     */
    class Runner(
        private val handover: Handover,
        private val packs: () -> Packs?,
        private val usableSpace: () -> Long,
        private val run: (String, () -> Unit) -> Unit,
    ) {
        private val busy = java.util.concurrent.atomic.AtomicBoolean(false)
        /** Counts the requests and the stops: a state that arrives for an earlier one is dropped. */
        private val gen = java.util.concurrent.atomic.AtomicInteger(0)
        @Volatile private var lastStatus: String? = null

        val running: Boolean get() = busy.get()

        fun request(name: String) {
            if (!busy.compareAndSet(false, true)) {
                run("kestrel-pack") { if (handover.fresh()) lastStatus?.let { handover.writeFile("$name.status", it + "\n") } }
                return
            }
            val mine = gen.incrementAndGet()
            val current = { gen.get() == mine }
            val finish = { if (current()) busy.set(false) }
            run("kestrel-pack") {
                lastStatus = null
                if (!handover.fresh()) { finish(); return@run }
                val status = { text: String -> if (current()) { lastStatus = text; handover.writeFile("$name.status", text + "\n") } }
                val p = packs()
                if (p == null) { status(statusLine(PackState.PlayUnavailable)); finish(); return@run }
                p.fetch(name) { st ->
                    if (!current()) return@fetch
                    if (st !is PackState.Ready) {
                        status(statusLine(st))
                        if (st.ended) finish()
                        return@fetch
                    }
                    // the copy takes a while: off the thread the callback runs on (the main thread)
                    run("kestrel-pack-copy") {
                        try {
                            val src = bundleIn(st.folder)
                            var keep = false
                            val free = usableSpace()
                            when {
                                src == null -> status(statusLine(PackState.NoConnection("The pack holds no bundle file. Update Kestrel in Google Play, then try again.")))
                                free < src.length() + (64L shl 20) -> {
                                    // the pack stays on the device: the next try needs the space only, not another download
                                    keep = true
                                    status(statusLine(PackState.NotEnoughSpace(src.length(), free)))
                                }
                                !handover.copyFile(src.name, src) -> status(statusLine(PackState.NoConnection("The bundle could not be copied. Try again.")))
                                else -> status(statusLine(st, src.name))
                            }
                            if (!keep) p.remove(name)
                        } finally { finish() }
                    }
                }
            }
        }

        /** The guest has the file, or gave up: the folder is emptied. */
        fun done() { run("kestrel-pack") { lastStatus = null; handover.clear() } }

        /** The session ends: a request still running is cancelled, and a hand-over nobody collected goes. */
        fun stop() {
            gen.incrementAndGet()
            if (busy.getAndSet(false)) packs()?.cancel(WINDOWS)
            lastStatus = null
            handover.clear()
        }
    }
}
