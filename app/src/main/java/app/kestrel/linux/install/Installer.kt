package app.kestrel.linux.install

import android.content.Context
import android.util.Log
import app.kestrel.linux.create.ImageIndex
import app.kestrel.linux.session.Creating
import app.kestrel.linux.session.Paths
import app.kestrel.linux.session.SystemInfo
import app.kestrel.linux.session.Systems
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * Installs a Linux image: signed manifest → space check → chunk downloads (resumable,
 * hash-checked) → unpack into a fresh directory → move it into place. Every install goes to the
 * system ID it is given ([Systems.newId]) and never replaces a system, so installing Ubuntu next
 * to Debian, or Debian twice, touches nothing that exists. Its downloads are kept per ID in
 * `files/download/<id>/`, so a stopped install resumes where it was, and its progress is written
 * into the system's metadata (`create`), where an interrupted creation is found again.
 *
 * An image whose address is a pack address (`pack:NAME`, the Google Play variant) is read from the pack's folder in place of
 * being downloaded; its signature, sizes and checksums are checked by the same code.
 *
 * The unpack runs `kestrel-untar` (static) as guest root under Burrow inside the new root
 * filesystem, so owners and hard links in the archive land in Burrow's owner store and link
 * chains exactly as they would at run time. Nothing is moved into place until every chunk
 * verified and the unpack succeeded.
 */
class Installer(
    private val ctx: Context,
    private val paths: Paths,
    /** Free bytes where the system is unpacked (tests give their own). */
    private val freeBytes: () -> Long = { android.os.StatFs(paths.files.path).availableBytes },
    /** Asked while downloading: true ends the install early ([Cancelled]; the caller removes what is left). */
    private val cancelled: () -> Boolean = { false },
    /** The folder of the pack named (the Google Play variant: the image's files are there, not on a server); null: not on the device. */
    private val packFolder: (String) -> File? = { name -> app.kestrel.linux.packs.Packs.get(ctx)?.folder(name) },
    /** The PEM text of the image-signing key (the APK's asset; tests give their own). */
    private val signingKeyPem: () -> String = { ctx.assets.open("image-signing.pub").bufferedReader().use { it.readText() } },
    /** Unpacks what [feed] writes (tests replace the unpack, which needs the runtime's launcher). */
    private val unpack: ((system: String, expected: Long, feed: (java.io.OutputStream) -> Unit) -> Unit)? = null,
    private val progress: (Progress) -> Unit,
) {
    /** [system]: the directory the image went into (with [Stage.DONE]). */
    data class Progress(val stage: Stage, val done: Long, val total: Long, val message: String = "", val system: String = "",
        /** With [Stage.FAILED]: the image's files themselves did not pass (a pack's files are then removed for a fresh one). */
        val badFiles: Boolean = false)
    enum class Stage { MANIFEST, DOWNLOAD, VERIFY, UNPACK, DONE, FAILED }

    /** The image did not pass its checks; [badFiles] false: the checks could not be made at all (nothing is wrong with the files). */
    class VerificationFailed(msg: String, val badFiles: Boolean = true) : Exception(msg)

    /** A build without a usable signing-key asset cannot check any image: said as that, not as a signature that does not match. */
    private val KEY_UNAVAILABLE = "this build of Kestrel has no usable image-signing key, so images cannot be checked"

    /** The caller's [cancelled] said stop. */
    class Cancelled : Exception("cancelled")

    /** The signed manifest's sizes do not fit in the free space: [needed] bytes are wanted, [free] are there. */
    class NotEnoughSpace(val needed: Long, val free: Long) :
        Exception("not enough free space: ${(needed + 999_999) / 1_000_000} MB are needed, ${free / 1_000_000} MB are free")

    private val downloads = File(paths.files, "download")
    private val systems = Systems(paths.files)

    /**
     * Installs the image [entry] of the source [base] as system [id]. Blocks; run it off the main thread.
     * Refuses an ID that already has a system. The system's metadata is made when it has none (the
     * wizard makes it first, with the person's choices) and its `create` progress follows the
     * stages; with [finish] the metadata ends as a finished system's (`create` empty), else the
     * caller (the creation's Set up step) finishes it.
     */
    fun install(base: String, entry: ImageIndex.Image, id: String, finish: Boolean = true) =
        working(id) { runInstall(base, entry, id, finish) }

    private fun runInstall(base: String, entry: ImageIndex.Image, id: String, finish: Boolean) {
        try {
            require(Paths.validName(id)) { "bad system id" }
            if (paths.rootfsOf(id).exists()) throw IllegalStateException("system $id exists: an install never replaces a system")
            begin(id, base, entry)
            progress(Progress(Stage.MANIFEST, 0, 0))
            val imageUrl = ImageIndex.imageUrl(base, entry)
            // a pack address reads the image from the pack's folder; one that is not a valid pack address reads nothing
            val local: File? = if (entry.ref.startsWith(ImageIndex.PACK_PREFIX)) {
                val pack = ImageIndex.packName(entry.ref) ?: throw VerificationFailed("not a valid image address: ${entry.ref}")
                packFolder(pack) ?: throw java.io.IOException("the pack $pack is not on this device")
            } else null
            fun read(name: String): ByteArray {
                if (local == null) return fetch(imageUrl + name)
                // a pack that lacks the manifest or its signature (or holds an empty one) is a bad pack, not an I/O failure
                val f = File(local, safeName(name))
                if (!f.isFile || f.length() == 0L) throw VerificationFailed("the pack's $name is missing or empty (damaged)")
                return f.readBytes()
            }
            val manifestBytes = read("manifest.json")
            val sig = read("manifest.sig")
            if (!verifySignature(manifestBytes, sig)) throw VerificationFailed("the image's signature does not match Kestrel's key")
            val m = JSONObject(String(manifestBytes))
            val name = m.getString("name")
            if (m.optString("arch") != "arm64") throw VerificationFailed("image is for ${m.optString("arch")}, not arm64")
            val dir = File(downloads, id).apply { if (local == null) mkdirs() }
            // downloads of the previous release were kept under the image's name, not an ID: not resumable here
            downloads.listFiles()?.filter { !Paths.validName(it.name) }?.forEach { it.deleteRecursively() }
            val chunks = m.getJSONArray("chunks")
            val total = (0 until chunks.length()).sumOf { chunks.getJSONObject(it).getLong("size") }
            // the signed manifest's sizes decide, not the index's: before anything is downloaded
            val have = (0 until chunks.length()).sumOf { i ->
                chunks.getJSONObject(i).let { c -> File(local ?: dir, safeName(c.getString("file"))).length().coerceAtMost(c.getLong("size")) }
            }
            val needed = spaceNeeded(total, have, m.optLong("unpacked_size", 0))
            val free = freeBytes()
            if (free < needed) throw NotEnoughSpace(needed, free)
            val files = ArrayList<File>()
            var done = 0L
            for (i in 0 until chunks.length()) {
                val c = chunks.getJSONObject(i)
                if (cancelled()) throw Cancelled()
                val f = File(local ?: dir, safeName(c.getString("file")))
                if (local == null) download(imageUrl + f.name, f, c.getLong("size")) { n -> report(id, Progress(Stage.DOWNLOAD, done + n, total, f.name)) }
                report(id, Progress(Stage.VERIFY, done + c.getLong("size"), total, f.name))
                if (f.length() != c.getLong("size") || sha256(f) != c.getString("sha256")) {
                    // a downloaded chunk goes; a pack's file is the pack's, which the caller removes
                    if (local == null) { f.delete(); throw VerificationFailed("${f.name} is damaged (checksum mismatch); it was deleted, try again") }
                    throw VerificationFailed("${f.name} is damaged (checksum mismatch)")
                }
                done += c.getLong("size")
                files.add(f)
            }
            val expected = m.optLong("unpacked_size", 0)
            report(id, Progress(Stage.UNPACK, 0, expected), force = true)
            val feed = { o: java.io.OutputStream -> for (c in files) c.inputStream().use { it.copyTo(o, 1 shl 20) } }
            if (unpack != null) unpack.invoke(id, expected, feed) else unpackFrom(id, expected, { p -> report(id, p) }, feed)
            dir.deleteRecursively()
            // an image that already holds its desktop (manifest "desktop" is not "none": the complete images of the Google Play
            // build) fixes the desktop and the app set; the wizard's choice of them does not apply to it
            val holds = m.optString("desktop", "none").let { it.isNotEmpty() && it != "none" }
            val appsHeld = m.optString("apps").takeIf { it == "minimal" || it == "full" }
            // complete: the signed manifest says both the desktop and the app set are in the image, so no install step is left
            val complete = holds && appsHeld != null
            systems.update(id) {
                it.copy(distro = m.optString("distro", it.distro), create = if (finish) null else it.create?.copy(stage = "setup", done = 0, total = 0, error = null)
                    .let { c -> if (holds && c != null) c.copy(desktop = m.optString("desktop"), apps = appsHeld ?: c.apps, complete = complete) else c })
            }
            progress(Progress(Stage.DONE, 1, 1, name, id))
        } catch (e: Cancelled) {
            progress(Progress(Stage.FAILED, 0, 0, "cancelled"))
        } catch (e: Exception) {
            Log.e(TAG, "install failed", e)
            val why = e.message ?: e.toString()
            try { systems.update(id) { it.copy(create = it.create?.copy(error = why)) } } catch (_: Exception) {}
            progress(Progress(Stage.FAILED, 0, 0, why, badFiles = e is VerificationFailed && e.badFiles))
        }
    }

    /** [name] as a file name in an image's folder: no '/' and not `..`. */
    private fun safeName(name: String): String = name.also { require(!it.contains('/') && it != ".." && it != ".") { "bad file name in the manifest: $it" } }

    /** The system's metadata for this install: kept when the wizard made it, else made from the entry. */
    private fun begin(id: String, base: String, entry: ImageIndex.Image) {
        val cur = systems.load(id)
        val c = (cur?.create ?: Creating()).copy(stage = "manifest", done = 0, total = 0, base = base, entry = entry.ref, error = null)
        systems.save((cur ?: SystemInfo(id, entry.label, entry.distro, created = System.currentTimeMillis())).copy(create = c))
    }

    private var lastSaved = 0L

    /** Shows [p] and writes it into the metadata (at most once a second, but every change of stage). */
    private fun report(id: String, p: Progress, force: Boolean = false) {
        progress(p)
        val now = System.currentTimeMillis()
        val stage = p.stage.name.lowercase()
        val changed = systems.load(id)?.create?.stage != stage
        if (!force && !changed && now - lastSaved < 1000) return
        lastSaved = now
        try { systems.update(id) { it.copy(create = it.create?.copy(stage = stage, done = p.done, total = p.total)) } } catch (e: Exception) { Log.w(TAG, "progress not saved: $e") }
    }

    private fun fetch(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        try {
            if (c.responseCode != 200) throw java.io.IOException("$url: HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally { c.disconnect() }
    }

    /** Resumes a partial file with a Range request; a complete file is not fetched again. */
    private fun download(url: String, f: File, size: Long, onBytes: (Long) -> Unit) {
        if (f.length() == size) { onBytes(size); return }
        if (f.length() > size) f.delete()
        val have = f.length()
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000; c.readTimeout = 30000
        if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
        try {
            val start = when (c.responseCode) {
                206 -> have
                200 -> 0L // the server ignored the range: start over
                else -> throw java.io.IOException("${f.name}: HTTP ${c.responseCode}")
            }
            RandomAccessFile(f, "rw").use { out ->
                out.setLength(start); out.seek(start)
                var n = start
                val buf = ByteArray(1 shl 16)
                c.inputStream.use { inp ->
                    while (true) {
                        val r = inp.read(buf); if (r < 0) break
                        out.write(buf, 0, r); n += r
                        if (cancelled()) throw Cancelled()
                        if (n and 0xFFFFF < r) onBytes(n) // about every MiB
                    }
                }
                if (n != size) throw java.io.IOException("${f.name}: got $n of $size bytes")
            }
            onBytes(size)
        } finally { c.disconnect() }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { inp -> val b = ByteArray(1 shl 16); while (true) { val r = inp.read(b); if (r < 0) break; md.update(b, 0, r) } }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** Ed25519 over the manifest bytes; the public key ships in the APK (assets/image-signing.pub). */
    private fun verifySignature(data: ByteArray, sig: ByteArray): Boolean {
        val t0 = android.os.SystemClock.elapsedRealtime()
        val pem = try { signingKeyPem() }
            catch (e: java.io.IOException) { Log.w(TAG, "signature: the image-signing key asset can't be read: ${e.message}"); throw VerificationFailed(KEY_UNAVAILABLE, false) }
        val key = app.kestrel.linux.crypto.Ed25519.publicKeyFromPem(pem)
        if (key == null) { Log.w(TAG, "signature: the image-signing key asset is not a valid Ed25519 PEM"); throw VerificationFailed(KEY_UNAVAILABLE, false) }
        val ok = app.kestrel.linux.crypto.Ed25519.verify(key, data, sig)
        Log.i(TAG, "signature: checked with Kestrel's verifier in ${android.os.SystemClock.elapsedRealtime() - t0} ms")
        return ok
    }

    /**
     * Restores the Linux system from a backup: a zstd-compressed tar made by
     * [app.kestrel.linux.backup.Backup], unpacked like an image (owners and hard links through
     * the runtime) and moved into place only when it unpacked completely. It becomes [system], a
     * new ID the caller made: a restore never replaces a system either.
     */
    fun restore(input: java.io.InputStream, expected: Long, system: String) = working(system) {
        require(Paths.validName(system))
        if (paths.rootfsOf(system).exists()) throw IllegalStateException("system $system exists: a restore never replaces a system")
        progress(Progress(Stage.UNPACK, 0, expected))
        unpackFrom(system, expected) { o -> input.use { it.copyTo(o, 1 shl 20) } }
        adoptBackupMeta(system)
        progress(Progress(Stage.DONE, expected, expected, system = system))
    }

    /**
     * The metadata a backup carries ([app.kestrel.linux.backup.Backup.META_DIR]) becomes the
     * restored system's own, under its new ID; the name says it is a restore, as it may sit next
     * to the system it came from. A backup without one (made by the previous release) gets the
     * metadata of a legacy system, from its os-release.
     */
    private fun adoptBackupMeta(system: String) {
        val dir = File(paths.rootfsOf(system), app.kestrel.linux.backup.Backup.META_DIR)
        try {
            val old = Systems.read(File(dir, "meta.json"), system)
            if (old != null) systems.save(old.copy(name = "${old.name} (restored)", create = null, pendingDesktop = null, pendingShell = false, created = System.currentTimeMillis()))
            else systems.get(system)
        } catch (e: Exception) { Log.w(TAG, "restored metadata: $e") }
        removeTree(dir)
    }

    private fun unpackFrom(system: String, expected: Long, onUnpack: (Progress) -> Unit = progress, feedInto: (java.io.OutputStream) -> Unit) {
        require(Paths.validName(system))
        val root = paths.rootfsOf(system); val rootState = paths.stateOf(system)
        // an earlier swap that was cut short: put the system back before anything is removed
        recover(paths, system)
        val target = File(paths.files, "$system-new"); val state = File(paths.files, "state-$system-new")
        removeTree(target); removeTree(state)
        target.mkdirs(); state.mkdirs()
        // mount points the launcher binds into every guest
        for (d in listOf("proc", "dev", "sys", "run", "tmp")) File(target, d).mkdirs()
        val zstd = ProcessBuilder(File(paths.lib, "libzstd_cli.so").path, "-dc", "-q")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val feed = thread(name = "kestrel-unpack-feed") {
            try {
                zstd.outputStream.use { o -> feedInto(o) }
            } catch (e: java.io.IOException) { Log.w(TAG, "feeding zstd: $e") }
        }
        val untar = ProcessBuilder(
            paths.launcher.path, "--backend", "trap", "--rootfs", target.path, "--state", state.path,
            "--bind", "${File(paths.lib, "libkestrel_untar.so").path}:/.kestrel-untar",
            "--", "/.kestrel-untar", "--progress",
        ).redirectErrorStream(true).start()
        val pump = thread(name = "kestrel-unpack-pump") {
            // kestrel-untar can exit early (disk full, bad archive): its exit code reports it
            try {
                zstd.inputStream.use { i -> untar.outputStream.use { o -> i.copyTo(o, 1 shl 20) } }
            } catch (e: java.io.IOException) { Log.w(TAG, "unpack pipe: $e") }
        }
        var summary = ""
        val errors = StringBuilder()
        untar.inputStream.bufferedReader().forEachLine { line ->
            when {
                line.startsWith("progress ") -> onUnpack(Progress(Stage.UNPACK, line.removePrefix("progress ").toLongOrNull() ?: 0, expected))
                line.startsWith("done ") -> summary = line
                errors.length < 4000 -> errors.append(line).append('\n')
            }
        }
        pump.join(); feed.join()
        val zc = zstd.waitFor(); val uc = untar.waitFor()
        Log.i(TAG, "unpack: zstd $zc, untar $uc: $summary")
        if (zc != 0 || uc != 0) {
            removeTree(target); removeTree(state)
            throw java.io.IOException("unpacking failed (zstd $zc, untar $uc): ${errors.lines().take(3).joinToString("; ")}")
        }
        File(target, ".kestrel-untar").delete()
        // the runtime's hard-link records name the unpack folder, which is renamed below: point them at the final one
        try { Log.i(TAG, "unpack: ${LinkRecords.retarget(target, target.name, root)} hard-link records retargeted") }
        catch (e: Exception) { Log.w(TAG, "hard-link records not retargeted: $e") }
        // only a Kestrel Linux system replaces the current one (not an unrelated archive, not an
        // empty one), by Paths.isSystem like everywhere else. The refused archive's folders go; the
        // current system and its metadata are untouched (a folder that fails this test is not
        // deleted by anything but Remove, and keeps its card)
        if (!Paths.isSystem(target)) {
            removeTree(target); removeTree(state)
            throw java.io.IOException("this archive is not a Kestrel Linux system")
        }
        // swap, undone step by step if a step fails; the old system goes away only at the end
        val oldRoot = File(paths.files, "$system-old"); val oldState = File(paths.files, "state-$system-old")
        removeTree(oldRoot); removeTree(oldState)
        val hadRoot = root.exists(); val hadState = rootState.exists()
        fun fail(m: String): Nothing = throw java.io.IOException("could not move the new system into place ($m); the current system is kept")
        if (hadRoot && !root.renameTo(oldRoot)) fail("old system")
        if (hadState && !rootState.renameTo(oldState)) { if (hadRoot) oldRoot.renameTo(root); fail("old state") }
        if (!target.renameTo(root)) {
            if (hadState) oldState.renameTo(rootState); if (hadRoot) oldRoot.renameTo(root); fail("new system")
        }
        if (!state.renameTo(rootState)) {
            root.renameTo(target); if (hadState) oldState.renameTo(rootState); if (hadRoot) oldRoot.renameTo(root); fail("new state")
        }
        discard(paths, oldRoot, oldState)
    }

    companion object {
        const val TAG = "kestrel-install"

        /** The system IDs an install or restore of this process is working on (counted: they nest). */
        private val active = HashMap<String, Int>()

        /** Whether an install or restore of system [id] is running in this process; [recoverAll] leaves it alone. */
        fun isWorking(id: String): Boolean = synchronized(active) { id in active }

        private fun <T> working(id: String, body: () -> T): T {
            synchronized(active) { active.merge(id, 1, Int::plus) }
            try { return body() } finally {
                synchronized(active) { val n = (active[id] ?: 1) - 1; if (n <= 0) active.remove(id) else active[id] = n }
            }
        }

        /**
         * The free space an install needs: what is still to download ([chunkTotal] minus what
         * is [have] kept) plus the unpacked system, while the download is still on disk.
         */
        fun spaceNeeded(chunkTotal: Long, have: Long, unpacked: Long) = (chunkTotal - have).coerceAtLeast(0) + unpacked


        /**
         * Finishes or undoes a system swap the app was killed in the middle of: the system and
         * its state are put back from where the swap had moved them. Run before starting Linux
         * and before unpacking (by default for the active system).
         */
        fun recover(paths: app.kestrel.linux.session.Paths, system: String = paths.system) {
            val root = paths.rootfsOf(system); val rootState = paths.stateOf(system)
            val oldRoot = File(paths.files, "$system-old"); val oldState = File(paths.files, "state-$system-old")
            val newState = File(paths.files, "state-$system-new")
            if (!root.exists() && oldRoot.exists()) {
                // cut before the new system arrived: the old one comes back, with its state
                Log.w(TAG, "recovering $system from an interrupted swap")
                oldRoot.renameTo(root)
                if (!rootState.exists() && oldState.exists()) oldState.renameTo(rootState)
            } else if (root.exists() && !rootState.exists() && newState.exists() && !File(paths.files, "$system-new").exists()) {
                // cut after the new system arrived, before its state: the new state follows it
                Log.w(TAG, "finishing an interrupted swap of $system")
                newState.renameTo(rootState)
            }
            // a finished swap's old system, or a deletion that was cut short
            if (root.exists() && rootState.exists()) discard(paths, oldRoot, oldState)
            else paths.files.listFiles()?.filter { it.name.endsWith(DEAD) }?.forEach { discard(paths, it) }
        }

        /** Removes an installed system that is neither active nor running (in the background). */
        fun remove(paths: app.kestrel.linux.session.Paths, system: String): Boolean {
            if (!app.kestrel.linux.session.Paths.validName(system) || app.kestrel.linux.session.Paths.inUse(paths, system)) return false
            val root = paths.rootfsOf(system)
            discard(paths, root, paths.stateOf(system), File(File(paths.files, "download"), system))
            if (!root.exists()) Systems(paths.files).deleteMeta(system)
            return !root.exists()
        }

        /**
         * [recover] for every system, at start-up (no install or backup running): interrupted
         * swaps of systems that are not active come back too, and unpacks cut short are removed.
         */
        fun recoverAll(paths: app.kestrel.linux.session.Paths) {
            val names = paths.files.listFiles()?.map { it.name } ?: return
            val bases = names.mapNotNull { n ->
                when {
                    n.startsWith("state-") -> null
                    n.endsWith("-new") -> n.removeSuffix("-new")
                    n.endsWith("-old") -> n.removeSuffix("-old")
                    else -> n
                }
            }.filter { app.kestrel.linux.session.Paths.validName(it) }.toSet()
            for (b in bases) {
                // the busy check and the recovery are one step under the lock [working] takes, so an
                // install or restore cannot start between them
                synchronized(active) {
                    if (b !in active) {
                        recover(paths, b)
                        // an unpack cut short: its half-made tree goes
                        val target = File(paths.files, "$b-new")
                        if (target.exists()) discard(paths, target, File(paths.files, "state-$b-new"))
                    }
                }
            }
            // after recovery, so a swap's folders are back before their metadata is judged
            Systems(paths.files).pruneOrphans { isWorking(it) }
        }

        /**
         * The start-up recovery of Home and the desktop: [recoverAll], unless a backup, restore,
         * install or creation is running. Returns whether it ran (the caller may then rely on a
         * settled folder layout).
         */
        fun recoverAtStart(paths: app.kestrel.linux.session.Paths): Boolean {
            if (app.kestrel.linux.session.Maintenance.active || app.kestrel.linux.create.CreateService.anyRunning()) return false
            recoverAll(paths)
            return true
        }

        private const val DEAD = ".dead"

        /**
         * Removes trees in the background, first renamed to `*.dead` (at once): a deletion cut
         * short never leaves a half-deleted tree under a name [recover] would bring back.
         */
        private fun discard(paths: app.kestrel.linux.session.Paths, vararg trees: File) {
            val dead = trees.filter { it.exists() }.map { t ->
                if (t.name.endsWith(DEAD)) t else File(paths.files, "${t.name}.${System.nanoTime()}$DEAD").also { d -> t.renameTo(d) }
            }
            val leftovers = paths.files.listFiles()?.filter { it.name.endsWith(DEAD) } ?: emptyList()
            val all = (dead + leftovers).distinct()
            if (all.isNotEmpty()) thread(name = "kestrel-cleanup") { for (d in all) removeTree(d) }
        }

        /** A Linux tree has read-only directories: make them writable, then remove everything. */
        fun removeTree(f: File) {
            if (!f.exists()) return
            // output discarded: an unread pipe can fill and block the tool (a big tree's error lines)
            val null_ = java.io.File("/dev/null")
            for (cmd in listOf(listOf("/system/bin/chmod", "-R", "u+rwx", f.path), listOf("/system/bin/rm", "-rf", f.path)))
                ProcessBuilder(cmd).redirectOutput(ProcessBuilder.Redirect.appendTo(null_)).redirectError(ProcessBuilder.Redirect.appendTo(null_)).start().waitFor()
            // a root mode tree has files only root may remove
            if (f.exists() && app.kestrel.linux.session.RootMode.suPresent())
                app.kestrel.linux.session.RootMode.su("rm -rf -- " + "'" + f.path.replace("'", "'\\''") + "'", 600)
        }
    }
}
