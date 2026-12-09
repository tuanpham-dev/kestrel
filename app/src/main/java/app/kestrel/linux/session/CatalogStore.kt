package app.kestrel.linux.session

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import app.kestrel.linux.BuildConfig
import app.kestrel.linux.crypto.Ed25519
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * The Install apps catalog the app keeps: verifies a signed description and its
 * bundle, keeps downloads under `files/catalog/store/<serial>/` and says which one Linux sees.
 *
 * Layout of [root] (`files/catalog/`, bound read-only at `/opt/kestrel/catalog` in Linux):
 * - `current`: a symlink, the chosen catalog: `store/<serial>` (a download) or [BUILTIN_TARGET] (a guest path: the tools'
 *   `share/apps-builtin`). It is replaced only by one rename of a new link ([switchTo]); the text of the link is the truth about
 *   what is chosen, never "the highest serial in store".
 * - `store/<serial>/` the unpacked bundle, `store/<serial>.txt` the description it was accepted with (re-verified by [verifyKept]).
 *
 * Two facts are kept apart from the files, in [CatalogState] (the `catalog` preferences): the floor (the highest serial ever
 * chosen, never lowered) and the pending serial (accepted, not chosen yet). Pure functions come first, taking keys and bytes as
 * parameters, so the JVM unit tests run the whole verifier. Every refusal ends in one [log] call.
 */
class CatalogStore(
    private val root: File,
    private val state: CatalogState,
    private val keys: () -> List<ByteArray>,
    /** True in the Google Play variant: it has no catalog server, so a link to a downloaded catalog is never honoured (the built-in one is always chosen). */
    private val builtinOnly: Boolean = false,
) {
    private val lock = Any()
    private val store get() = File(root, "store")
    private val current get() = File(root, "current")

    /** Raised by every switch of `current` (the page reloads when it changed). */
    @Volatile var generation = 0
        private set

    /** The built-in serial as the last [prepare] saw it, for the log line of a switch to built-in. */
    @Volatile private var builtinHint = 0L

    /**
     * What a running Linux or a creation holds (folder names under `store/`), a set per holder; see [use]. A holder is one attempt
     * (a start or a creation), never the long-lived object that makes the attempts. A switch adds its new target to every holder.
     */
    private val inUse = HashMap<Any, MutableSet<String>>()

    /** What `current` says: a downloaded serial, built-in, or null when it is missing or not one of the two. */
    sealed class Chosen {
        object Builtin : Chosen()
        data class Download(val serial: Long) : Chosen()
    }

    fun chosen(): Chosen? = synchronized(lock) { chosenLocked() }

    private fun chosenLocked(): Chosen? {
        val text = try { Files.readSymbolicLink(current.toPath()).toString() } catch (_: Exception) { return null }
        if (text == BUILTIN_TARGET) return Chosen.Builtin
        if (builtinOnly) return null
        val m = STORE_LINK.matchEntire(text) ?: return null
        return Chosen.Download(m.groupValues[1].toLongOrNull() ?: return null)
    }

    /** The folder Android reads: `store/<serial>` or the tools' `share/apps-builtin` (never through `current`, whose built-in target is a guest path). */
    fun chosenDir(toolsDir: File): File = synchronized(lock) {
        val c = chosenLocked()
        if (c is Chosen.Download && File(store, c.serial.toString()).isDirectory) File(store, c.serial.toString()) else builtinDir(toolsDir)
    }

    /** The folder name under `store/` of what `current` names, or null for built-in (what a session started on, for [use]). */
    fun chosenName(): String? = (chosen() as? Chosen.Download)?.serial?.toString()

    /** Reads a fetched description with this store's keys (the asset keys). */
    fun parse(bytes: ByteArray): Description = parseDescription(bytes, keys())

    val floor: Long get() = state.floor
    val pending: Long get() = state.pending

    /** The floor a description must clear: the highest serial ever chosen, never below the built-in catalog or the chosen download. */
    fun effectiveFloor(toolsDir: File): Long = synchronized(lock) { effectiveFloorLocked(toolsDir) }

    private fun effectiveFloorLocked(toolsDir: File): Long =
        maxOf(state.floor, builtinSerial(toolsDir), (chosenLocked() as? Chosen.Download)?.serial ?: 0L)

    /** The serial of what is chosen (the built-in one when `current` names it or nothing). */
    private fun chosenSerialLocked(toolsDir: File): Long = (chosenLocked() as? Chosen.Download)?.serial ?: builtinSerial(toolsDir)

    /** Whether [desc] may be fetched now: above the floor, or equal to it while that serial is not the chosen one; and above the pending one. */
    fun acceptable(desc: Description, toolsDir: File): Boolean = synchronized(lock) {
        acceptable(desc, effectiveFloorLocked(toolsDir), state.pending, chosenSerialLocked(toolsDir))
    }

    /** Marks [name] (a folder under `store/`) as held by [holder] until [release]; [prune] callers pass [inUseNow]. A null [name] adds nothing. */
    fun use(holder: Any, name: String?) = synchronized(lock) {
        val set = inUse.getOrPut(holder) { HashSet() }
        if (name != null) set.add(name)
        Unit
    }
    fun release(holder: Any) = synchronized(lock) {
        inUse.remove(holder)
        // a doomed folder that only this holder kept goes now (a damaged folder is gone as soon as nothing holds it)
        if (state.doomed.isNotEmpty()) try { prune(inUseNow()) } catch (e: Exception) { log("cannot delete doomed folders ($e)") }
        Unit
    }
    fun inUseNow(): Set<String> = synchronized(lock) { inUse.values.flatten().toSet() }

    /** How [prepareAndUse] ended. */
    enum class Prepared {
        /** [valid] said no before anything was done: nothing was changed or registered. */
        Abandoned,
        /** `current` is the chosen catalog, built-in, or gone (Linux then falls back to `apps-builtin` itself). */
        Ready,
        /** `current` could be neither verified nor made safe: the catalog folder must not be bound. */
        Unsafe,
    }

    /**
     * [prepareOrBuiltin] and registering what `current` then names for [holder], in one step under the store's lock, so no prune or
     * switch can fall between them. [valid] is asked first, inside the lock: a start that was stopped meanwhile does nothing.
     */
    fun prepareAndUse(holder: Any, toolsDir: File, valid: () -> Boolean = { true }): Prepared = synchronized(lock) {
        if (!valid()) return Prepared.Abandoned
        val ok = prepareOrBuiltin(toolsDir)
        use(holder, chosenName())
        if (ok) Prepared.Ready else Prepared.Unsafe
    }

    /**
     * Makes the store ready for a Linux start or a page visit (off the main thread): re-verifies what is kept, makes `current`
     * when missing (built-in), and goes back to built-in when the chosen download is not above the built-in serial. It never
     * chooses the pending catalog. Returns the folder Android reads.
     */
    fun prepare(toolsDir: File): File = synchronized(lock) {
        builtinHint = builtinSerial(toolsDir)
        mkdirs(store)
        verifyKeptLocked()
        val c = chosenLocked()
        val b = builtinSerial(toolsDir)
        when {
            c == null -> switchLocked(BUILTIN_TARGET)
            c is Chosen.Download && (c.serial <= b || !File(store, c.serial.toString()).isDirectory) -> {
                log("chosen download ${c.serial} is not above built-in $b or is gone: back to built-in")
                switchLocked(BUILTIN_TARGET)
                doom(c.serial)
            }
        }
        chosenDir(toolsDir)
    }

    /**
     * [prepare] for a start of Linux or a creation: a failure is logged and the system starts on the built-in catalog (`current`
     * pointing at `apps-builtin`), or with no `current` when even that fails (never an unverified one); it never fails the start.
     * `files/catalog/` always exists afterwards (it is bound into Linux). False when `current` could not be made safe.
     */
    fun prepareOrBuiltin(toolsDir: File): Boolean = synchronized(lock) {
        var ok = true
        try { prepare(toolsDir) } catch (e: Exception) {
            log("prepare failed ($e): starting on the built-in catalog")
            try { switchLocked(BUILTIN_TARGET) } catch (e2: Exception) {
                // never leave a link that was not verified: without `current`, kestrel-app reads its own apps-builtin
                log("cannot point current at built-in either ($e2): removing current")
                try { Files.deleteIfExists(current.toPath()); generation++ } catch (e3: Exception) { log("cannot remove current either: $e3"); ok = false }
            }
        }
        mkdirs(root)
        ok
    }

    /** Re-runs signature, MANIFEST and file hashes on the chosen download and the pending one; a damaged one is dropped. */
    fun verifyKept() = synchronized(lock) { verifyKeptLocked() }

    private fun verifyKeptLocked() {
        val c = chosenLocked()
        if (c is Chosen.Download && !verifyFolder(c.serial)) {
            // first Linux goes back to built-in, then the damaged folder may be deleted
            switchLocked(BUILTIN_TARGET)
            doom(c.serial)
        }
        val p = state.pending
        if (p != 0L && !verifyFolder(p)) {
            state.pending = 0
            doom(p)
        }
        // delete now what nothing holds; a folder a running Linux holds goes at its release or the next start
        if (state.doomed.isNotEmpty()) try { prune(inUseNow()) } catch (e: Exception) { log("cannot delete doomed folders ($e)") }
    }

    private fun verifyFolder(serial: Long): Boolean = try {
        val dir = File(store, serial.toString())
        val txt = File(store, "$serial.txt")
        if (!dir.isDirectory || !txt.isFile) throw Refused("store/$serial or its description is missing")
        val desc = parseDescription(txt.readBytes(), keys())
        if (desc.serial != serial) throw Refused("store/$serial.txt is for serial ${desc.serial}")
        checkFiles(readTree(dir), desc)
        true
    } catch (e: Refused) {
        log("kept catalog $serial refused: ${e.message}")
        false
    } catch (e: Exception) {
        log("kept catalog $serial unreadable: $e")
        false
    }

    /** Switches to the pending catalog (call only when idle); raises the floor and clears pending. False when there is none or it is damaged. */
    fun choosePending(toolsDir: File? = null): Boolean = synchronized(lock) {
        val p = state.pending
        if (p == 0L) return false
        // after an APK update the built-in catalog may be newer than the one that was waiting; it is dropped, never chosen
        val builtin = toolsDir?.let { builtinSerial(it) } ?: builtinHint
        if (p <= builtin) {
            log("pending catalog $p is not above built-in $builtin: dropped")
            try { state.pending = 0 } catch (e: Exception) { log("cannot clear pending $p ($e)") }
            doom(p)
            return false
        }
        if (!verifyFolder(p)) { try { state.pending = 0 } catch (e: Exception) { log("cannot clear pending $p ($e)") }; doom(p); return false }
        val before = chosenLocked()
        // the floor is saved first: when it cannot be, nothing is switched (a lost floor would let an older catalog back in)
        try { state.floor = maxOf(state.floor, p) } catch (e: Exception) { log("cannot save the floor ($e): catalog $p stays pending"); return false }
        try { switchLocked("store/$p") } catch (e: Exception) { log("cannot switch to catalog $p ($e): it stays pending"); return false }
        try { state.pending = 0 } catch (e: Exception) { log("cannot clear pending $p ($e)") }
        if (before is Chosen.Download && before.serial != p) doom(before.serial)
        true
    }

    /**
     * Keeps an accepted download: unpacks [zip] to `store/.tmp-…`, renames it to `store/<serial>` and records it as pending (a previous
     * pending folder is doomed). [descBytes] is the description exactly as fetched. Throws [Refused] when the bundle does not match, or
     * when the serial is not one to keep: at or below the effective floor (the same serial as the floor only while it is not the chosen
     * one), the chosen one, one a running Linux or a creation holds, or not above the pending one. Files and folders are synced to disk
     * before the renames.
     */
    fun keep(descBytes: ByteArray, zip: ByteArray, desc: Description, toolsDir: File) = synchronized(lock) {
        mkdirs(store)
        val serial = desc.serial
        if (!acceptable(desc, effectiveFloorLocked(toolsDir), state.pending, chosenSerialLocked(toolsDir))) {
            throw Refused("serial $serial is not above the floor ${effectiveFloorLocked(toolsDir)}, the chosen ${chosenSerialLocked(toolsDir)} or the pending ${state.pending}")
        }
        if (serial.toString() in inUseNow()) throw Refused("catalog $serial is in use by a running Linux")
        val tmp = File(store, ".tmp-$serial-${System.nanoTime()}")
        try {
            unpack(zip, desc, tmp)
            val dest = File(store, serial.toString())
            if (dest.exists()) dest.deleteRecursively() // a dropped earlier copy of this serial: never the chosen one or one in use (checked above)
            val txt = File(store, "$serial.txt")
            val txtTmp = File(store, ".tmp-$serial.txt")
            writeSynced(txtTmp, descBytes)
            Files.move(txtTmp.toPath(), txt.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(tmp.toPath(), dest.toPath())
            syncDir(store)
            val old = state.pending
            state.pending = serial
            if (old != 0L && old != serial) doom(old)
            try { state.doomed = state.doomed - serial.toString() } catch (e: Exception) { log("cannot update the doomed list: $e") }
            log("kept catalog $serial as pending")
        } finally {
            if (tmp.exists()) tmp.deleteRecursively()
        }
    }

    /**
     * Deletes doomed folders and store folders that are neither chosen nor pending, except the names in [inUse] (what a running Linux
     * or a creation started on). Call with an empty [inUse] only when nothing runs.
     */
    fun prune(inUse: Set<String>) = synchronized(lock) {
        val keep = HashSet<String>(inUse)
        (chosenLocked() as? Chosen.Download)?.let { keep.add(it.serial.toString()) }
        if (state.pending != 0L) keep.add(state.pending.toString())
        val names = store.list() ?: emptyArray()
        for (n in names) {
            val serial = n.removeSuffix(".txt")
            if (n.startsWith(".tmp-")) { File(store, n).deleteRecursively(); continue }
            if (serial in keep) continue
            File(store, n).deleteRecursively()
        }
        state.doomed = state.doomed.filter { it in inUse && File(store, it).exists() }.toSet() // still held: delete at a later prune
    }

    private fun doom(serial: Long) {
        try { state.doomed = state.doomed + serial.toString() } catch (e: Exception) { log("cannot record $serial as doomed: $e") }
    }

    /** Makes `current.new` and renames it over `current` (one rename: a reader sees the old link or the new one, never none). */
    fun switchTo(target: String) = synchronized(lock) { switchLocked(target) }

    private fun switchLocked(target: String) {
        mkdirs(root)
        val old = try { Files.readSymbolicLink(current.toPath()).toString() } catch (_: Exception) { null }
        val tmp = File(root, "current.new").toPath()
        Files.deleteIfExists(tmp)
        Files.createSymbolicLink(tmp, java.nio.file.Paths.get(target))
        Files.move(tmp, current.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        // a running Linux or a creation sees `current` change under it: it now holds the new target too
        STORE_LINK.matchEntire(target)?.let { m -> for (set in inUse.values) set.add(m.groupValues[1]) }
        if (old != target) {
            generation++
            log(if (target == BUILTIN_TARGET) "chosen built-in${if (builtinHint > 0) " $builtinHint" else ""}" else "chosen downloaded ${target.substringAfterLast('/')}")
        }
    }

    // ---- values the callers use ----

    companion object {
        const val TAG = "kestrel-catalog"
        /** The guest path of the built-in catalog, as `current` names it. */
        const val BUILTIN_TARGET = "/opt/kestrel/tools/share/apps-builtin"
        /** The folder of the built-in catalog inside the APK's tools bundle (the Android view of [BUILTIN_TARGET]). */
        fun builtinDir(toolsDir: File) = File(toolsDir, "share/apps-builtin")
        const val MAX_DESCRIPTION = 64 * 1024
        const val MAX_BUNDLE = 5 * 1024 * 1024
        /** Uncompressed total of a bundle (a zip bomb stays small). */
        const val MAX_UNPACKED = 16 * 1024 * 1024
        const val KIND = "kestrel-app-catalog"

        private val STORE_LINK = Regex("store/([0-9]+)")
        private val NAME = Regex("[A-Za-z0-9._-]+(/[A-Za-z0-9._-]+)*")
        private val HEX = Regex("[0-9a-f]{64}")
        private val BUNDLE = Regex("catalog-1-([0-9]+)\\.zip")

        /** Every check result, refusal and switch goes through here: logcat, and (after [of]) `files/logs/catalog.log`. */
        @Volatile var logger: (String) -> Unit = { m -> try { Log.i(TAG, m) } catch (_: Throwable) { println("$TAG: $m") } }
        fun log(reason: String) = try { logger(reason) } catch (_: Throwable) {}

        const val LOG_LINES = 200

        /** Appends a dated line to [f] and keeps its last [LOG_LINES] lines (`tools/catalog.sh log` prints it). */
        fun appendLog(f: File, line: String, now: Long = System.currentTimeMillis()) {
            synchronized(logLock) {
                f.parentFile?.mkdirs()
                val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date(now))
                val one = line.replace('\n', ' ').replace('\r', ' ')
                var lines = if (f.isFile) f.readLines() else emptyList()
                lines = lines + "$stamp $one"
                if (lines.size > LOG_LINES) lines = lines.takeLast(LOG_LINES)
                f.writeText(lines.joinToString("\n", postfix = "\n"))
            }
        }
        private val logLock = Any()

        /** The logger that also writes the file. */
        fun fileLogger(f: File): (String) -> Unit = { m ->
            try { Log.i(TAG, m) } catch (_: Throwable) { println("$TAG: $m") }
            try { appendLog(f, m) } catch (_: Exception) {}
        }

        /** The serial of the built-in catalog (line 1 of its `SERIAL`), 0 when there is none. */
        fun builtinSerial(toolsDir: File): Long = try {
            File(builtinDir(toolsDir), "SERIAL").readLines().first().trim().toLong()
        } catch (_: Exception) { 0L }

        @Volatile private var instance: CatalogStore? = null

        /** Whether this variant has only the built-in catalog (the Google Play one). */
        const val BUILTIN_ONLY = BuildConfig.PLAY

        /** The store of this app (one lock for all of it). */
        fun of(ctx: Context, paths: Paths): CatalogStore = instance ?: synchronized(this) {
            instance ?: CatalogStore(File(paths.files, "catalog"), PrefsState(ctx.applicationContext.getSharedPreferences("catalog", Context.MODE_PRIVATE)), { assetKeys(ctx.applicationContext) }, BUILTIN_ONLY).also {
                instance = it
                logger = fileLogger(File(paths.logs, "catalog.log"))
            }
        }

        /** Every public key of `assets/catalog-keys/` (the release key; debug builds add the test key). */
        fun assetKeys(ctx: Context): List<ByteArray> = try {
            (ctx.assets.list("catalog-keys") ?: emptyArray()).mapNotNull { n ->
                try { Ed25519.publicKeyFromPem(ctx.assets.open("catalog-keys/$n").use { it.readBytes().toString(Charsets.UTF_8) }) } catch (_: Exception) { null }
            }
        } catch (_: Exception) { emptyList() }

        // ---- pure functions ----

        /** The signed description (`catalog-1.txt`): serial, bundle and hashes. */
        class Description(val serial: Long, val date: String, val bundle: String, val size: Long, val sha256: String, val manifest: String)

        /** A catalog was refused; the message is the reason that goes to the log. */
        class Refused(msg: String) : Exception(msg)

        /**
         * Line 1 the base64 Ed25519 signature, the rest the JSON it signs. The signature must verify with one of [keys]; the JSON must
         * be an app catalog (`kind`) of `format` 1 with the fields the bundle check needs.
         */
        fun parseDescription(bytes: ByteArray, keys: List<ByteArray>): Description {
            if (bytes.size > MAX_DESCRIPTION) throw Refused("description over ${MAX_DESCRIPTION / 1024} KB")
            val nl = bytes.indexOf('\n'.code.toByte())
            if (nl <= 0) throw Refused("description has no signature line")
            val sig = try { java.util.Base64.getDecoder().decode(String(bytes, 0, nl, Charsets.ISO_8859_1).trim()) } catch (_: IllegalArgumentException) { throw Refused("signature is not base64") }
            val body = bytes.copyOfRange(nl + 1, bytes.size)
            if (keys.none { Ed25519.verify(it, body, sig) }) throw Refused("signature does not verify with any key")
            val j = try { Json(String(body, Charsets.UTF_8)).obj() } catch (e: RuntimeException) { throw Refused("description is not flat JSON: ${e.message}") }
            if (j["kind"] != KIND) throw Refused("kind is not $KIND")
            if (j["format"] != 1L) throw Refused("format ${j["format"]} is not 1")
            val serial = j["serial"] as? Long ?: throw Refused("no serial")
            if (serial <= 0) throw Refused("serial $serial is not positive")
            val bundle = j["bundle"] as? String ?: throw Refused("no bundle")
            if (BUNDLE.matchEntire(bundle)?.groupValues?.get(1)?.toLongOrNull() != serial) throw Refused("bundle name $bundle does not match serial $serial")
            val size = j["size"] as? Long ?: throw Refused("no size")
            if (size <= 0) throw Refused("size $size is not positive")
            val sha = j["sha256"] as? String ?: throw Refused("no sha256")
            val man = j["manifest"] as? String ?: throw Refused("no manifest")
            if (!HEX.matches(sha) || !HEX.matches(man)) throw Refused("sha256 or manifest is not 64 hex digits")
            return Description(serial, j["date"] as? String ?: "", bundle, size, sha, man)
        }

        /**
         * A description is acceptable when its serial is above [floor], or equal to it while it is not the [chosen] serial (a dropped
         * damaged catalog may be fetched again: the signature and hashes pin its content), and above the [pending] one (nothing to fetch twice).
         */
        fun acceptable(desc: Description, floor: Long, pending: Long, chosen: Long): Boolean =
            (desc.serial > floor || (desc.serial == floor && desc.serial != chosen)) && desc.serial > pending

        private val DIR_PERMS = java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")
        private val FILE_PERMS = java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--")

        private fun chmod(f: File, perms: Set<java.nio.file.attribute.PosixFilePermission>) {
            try { Files.setPosixFilePermissions(f.toPath(), perms) } catch (e: Exception) { log("cannot set permissions of ${f.path}: $e") }
        }

        /** `mkdirs` that leaves every folder it made at 0755 (the app's umask may be tighter, and the guest reads these as another user). */
        fun mkdirs(d: File) {
            val made = ArrayList<File>()
            var x: File? = d
            while (x != null && !x.exists()) { made.add(x); x = x.parentFile }
            d.mkdirs()
            for (f in made) if (f.isDirectory) chmod(f, DIR_PERMS)
        }

        /** Writes [data] to [f] and syncs it to disk, mode 0644. */
        private fun writeSynced(f: File, data: ByteArray) {
            java.io.FileOutputStream(f).use { o -> o.write(data); o.flush(); o.fd.sync() }
            chmod(f, FILE_PERMS)
        }

        /** Syncs a folder's entries to disk. */
        private fun syncDir(d: File) {
            java.nio.channels.FileChannel.open(d.toPath(), java.nio.file.StandardOpenOption.READ).use { it.force(true) }
        }

        /**
         * Checks [zip] against [desc] and writes its files to [dir]: size (at most 5 MB) and sha256 as the description says; entry names
         * `[A-Za-z0-9._-]+(/…)*` with no `.` or `..` part; plain file entries only, none twice; the `MANIFEST` hashes to `desc.manifest`,
         * every file is listed and hashed, and nothing else is there. Nothing is written unless every check passed.
         */
        fun unpack(zip: ByteArray, desc: Description, dir: File) {
            if (zip.size > MAX_BUNDLE) throw Refused("bundle is ${zip.size} bytes, over 5 MB")
            if (zip.size.toLong() != desc.size) throw Refused("bundle is ${zip.size} bytes, the description says ${desc.size}")
            if (hex(sha256(zip)) != desc.sha256) throw Refused("bundle sha256 differs from the description")
            val files = LinkedHashMap<String, ByteArray>()
            var total = 0L
            try {
                ZipInputStream(zip.inputStream()).use { zin ->
                    while (true) {
                        val e = zin.nextEntry ?: break
                        val name = e.name
                        if (e.isDirectory) throw Refused("directory entry $name")
                        if (!NAME.matches(name) || name.split('/').any { it == "." || it == ".." }) throw Refused("bad entry name '$name'")
                        if (name in files) throw Refused("entry $name twice")
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = zin.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > MAX_UNPACKED) throw Refused("bundle unpacks to more than ${MAX_UNPACKED / (1024 * 1024)} MB")
                            out.write(buf, 0, n)
                        }
                        // an entry larger than its stated size is refused
                        if (e.size >= 0 && e.size != out.size().toLong()) throw Refused("entry $name is ${out.size()} bytes, its header says ${e.size}")
                        files[name] = out.toByteArray()
                    }
                }
            } catch (e: Refused) { throw e } catch (e: java.io.IOException) { throw Refused("bundle is not a readable zip: ${e.message}") }
            checkFiles(files, desc)
            mkdirs(dir)
            val dirs = LinkedHashSet<File>().apply { add(dir) }
            for ((name, data) in files) {
                val f = File(dir, name)
                mkdirs(f.parentFile!!)
                var d: File? = f.parentFile
                while (d != null && d != dir) { dirs.add(d); d = d.parentFile }
                writeSynced(f, data)
            }
            // every folder's entries on disk, deepest first, before the caller renames the whole folder into place
            for (d in dirs.sortedByDescending { it.path.length }) syncDir(d)
        }

        /** MANIFEST against [desc] and the files (the unpacked bundle, or a kept folder read back). */
        fun checkFiles(files: Map<String, ByteArray>, desc: Description) {
            val man = files["MANIFEST"] ?: throw Refused("no MANIFEST")
            if (hex(sha256(man)) != desc.manifest) throw Refused("MANIFEST hash differs from the description")
            val listed = HashMap<String, String>()
            for (line in String(man, Charsets.UTF_8).split('\n')) {
                if (line.isEmpty()) continue
                val m = MANIFEST_LINE.matchEntire(line) ?: throw Refused("bad MANIFEST line")
                if (listed.put(m.groupValues[2], m.groupValues[1]) != null) throw Refused("MANIFEST lists ${m.groupValues[2]} twice")
            }
            for ((name, data) in files) {
                if (name == "MANIFEST") continue
                val want = listed[name] ?: throw Refused("file $name is not in MANIFEST")
                if (hex(sha256(data)) != want) throw Refused("file $name differs from MANIFEST")
            }
            for (name in listed.keys) if (name !in files) throw Refused("MANIFEST lists $name, which is not there")
            val order = files["ORDER"] ?: throw Refused("no ORDER")
            if (order.isEmpty()) throw Refused("ORDER is empty")
            val serial = try { String(files["SERIAL"] ?: throw Refused("no SERIAL"), Charsets.UTF_8).lines().first().trim().toLong() } catch (_: NumberFormatException) { throw Refused("SERIAL line 1 is not a number") }
            if (serial != desc.serial) throw Refused("SERIAL says $serial, the description ${desc.serial}")
        }

        private val MANIFEST_LINE = Regex("([0-9a-f]{64}) [ *]([A-Za-z0-9._/-]+)")

        /** A kept folder as name → bytes; a link or any other non-file is refused. */
        internal fun readTree(dir: File): Map<String, ByteArray> {
            val out = LinkedHashMap<String, ByteArray>()
            var total = 0L
            fun walk(d: File, prefix: String) {
                for (f in (d.listFiles() ?: throw Refused("cannot list ${d.name}")).sortedBy { it.name }) {
                    val p = f.toPath()
                    if (Files.isSymbolicLink(p)) throw Refused("${prefix}${f.name} is a link")
                    val name = prefix + f.name
                    when {
                        Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) -> walk(f, "$name/")
                        Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) -> {
                            total += f.length()
                            if (total > MAX_UNPACKED) throw Refused("kept catalog is too large")
                            out[name] = f.readBytes()
                        }
                        else -> throw Refused("$name is not a plain file")
                    }
                }
            }
            walk(dir, "")
            return out
        }

        internal fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)
        internal fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

        /**
         * A flat JSON object (strings and integers only; no nesting, no repeated key): all the description holds. Not org.json,
         * which plain JVM tests do not have.
         */
        private class Json(private val s: String) {
            private var i = 0
            fun obj(): Map<String, Any> {
                ws(); expect('{')
                val m = LinkedHashMap<String, Any>()
                ws()
                if (peek() == '}') { i++; return end(m) }
                while (true) {
                    ws(); val k = str(); ws(); expect(':'); ws()
                    val v: Any = if (peek() == '"') str() else num()
                    if (m.put(k, v) != null) error("key $k twice")
                    ws()
                    when (next()) { ',' -> continue; '}' -> return end(m); else -> error("expected , or }") }
                }
            }
            private fun end(m: Map<String, Any>): Map<String, Any> { ws(); check(i == s.length) { "text after the object" }; return m }
            private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
            private fun peek(): Char = if (i < s.length) s[i] else error("unexpected end")
            private fun next(): Char = peek().also { i++ }
            private fun expect(c: Char) { check(next() == c) { "expected $c" } }
            private fun num(): Long {
                val st = i
                if (peek() == '-') i++
                while (i < s.length && s[i].isDigit()) i++
                check(i > st && i - st < 19) { "not an integer" }
                check(i >= s.length || s[i] in " \t\r\n,}") { "not an integer" }
                return s.substring(st, i).toLong()
            }
            private fun str(): String {
                expect('"')
                val sb = StringBuilder()
                while (true) {
                    when (val c = next()) {
                        '"' -> return sb.toString()
                        '\\' -> when (val e = next()) {
                            '"', '\\', '/' -> sb.append(e)
                            'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); 'b' -> sb.append('\b'); 'f' -> sb.append('\u000c')
                            'u' -> { check(i + 4 <= s.length) { "bad escape" }; sb.append(s.substring(i, i + 4).toInt(16).toChar()); i += 4 }
                            else -> error("bad escape")
                        }
                        else -> { check(c >= ' ') { "control character in a string" }; sb.append(c) }
                    }
                }
            }
        }
    }
}

/** The facts kept outside the files: the floor, the pending serial (0 = none) and the folders to delete later. */
interface CatalogState {
    var floor: Long
    var pending: Long
    var doomed: Set<String>
}

/** [CatalogState] in the `catalog` preferences. */
class PrefsState(private val p: SharedPreferences) : CatalogState {
    override var floor: Long
        get() = p.getLong("floor", 0)
        set(v) { save(p.edit().putLong("floor", v).commit()) }
    override var pending: Long
        get() = p.getLong("pending", 0)
        set(v) { save(p.edit().putLong("pending", v).commit()) }
    override var doomed: Set<String>
        get() = p.getStringSet("doomed", emptySet())?.toSet() ?: emptySet()
        set(v) { save(p.edit().putStringSet("doomed", v).commit()) }

    /** A write that did not reach the disk is an error: the caller decides what that means (the floor aborts a switch). */
    private fun save(ok: Boolean) { if (!ok) throw java.io.IOException("the catalog preferences could not be saved") }
}

/** [CatalogState] in memory (the unit tests). */
class MemoryCatalogState : CatalogState {
    override var floor = 0L
    override var pending = 0L
    override var doomed: Set<String> = emptySet()
}
