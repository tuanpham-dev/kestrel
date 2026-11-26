package app.kestrel.linux.session

import android.content.Context
import android.util.Log
import app.kestrel.linux.install.Installer
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * A bundle the APK carries and the session mounts read-only: Kestrel's guest tools, Kestrel's Mesa. For the guest tools: the bundle of session scripts, helper programs and services that
 * tools/build-guest-tools.sh packs into the APK (`guest-tools.tar.zst`, named by `guest-tools.id`,
 * the first 16 hex digits of the sha256 of its MANIFEST). [ensure] unpacks it once into
 * `files/guest-tools/<id>/`, and the session mounts that folder read-only at `/opt/kestrel/tools` in the
 * running system (`--bind-ro`).
 *
 * The unpack goes to a `.tmp-<id>-<random>` folder first, is verified against the MANIFEST, made
 * read-only on the host (no write bit on any file or folder) and only then renamed, so a folder named
 * `<id>` is always whole. Before every start every file the MANIFEST lists is hashed again (about forty
 * small files); a mismatch unpacks the bundle afresh. One lock covers every [GuestBundle] of the process.
 */
open class GuestBundle(
    private val ctx: Context, private val paths: Paths,
    private val dirName: String, private val archiveAsset: String, private val idAsset: String, private val tag: String,
) {
    private val root = File(paths.files, dirName)

    /** The bundle's id: what the APK carries. */
    val id: String get() = ctx.assets.open(idAsset).bufferedReader().use { it.readText().trim() }

    /** Where the bundle [id] is (or will be) unpacked. */
    fun dirOf(id: String) = File(root, id)

    /**
     * The verified folder of this APK's bundle, unpacked first when it is missing or damaged. Other
     * bundles go, except those named in [inUse] (the one a running session has mounted).
     */
    fun ensure(inUse: Set<String> = emptySet()): File = synchronized(LOCK) {
        val id = id
        require(ID.matches(id)) { "bad $dirName id" }
        val dir = dirOf(id)
        // leftovers of an unpack that was cut short (the lock means none is running now)
        root.listFiles()?.filter { it.name.startsWith(".tmp-") || it.name.startsWith(".state-") }?.forEach { Installer.removeTree(it) }
        if (!quickCheck(dir, id)) {
            Log.i(tag, "$dirName $id: unpacking")
            Installer.removeTree(dir)
            unpack(id, dir)
        }
        prune(root, inUse + id)
        dir
    }

    /** The MANIFEST is the bundle's (its hash is the id) and every file it lists is there with its hash. */
    private fun quickCheck(dir: File, id: String): Boolean = try { verify(dir, id); true } catch (e: Exception) { false }

    private fun unpack(id: String, dir: File) {
        root.mkdirs()
        val unique = java.util.UUID.randomUUID().toString().take(8)
        val tmp = File(root, ".tmp-$id-$unique"); val state = File(root, ".state-$id-$unique")
        tmp.mkdirs(); state.mkdirs()
        try {
            // the same pipe as an image's unpack: zstd, then the static untar as guest root under the runtime
            val zstd = ProcessBuilder(File(paths.lib, "libzstd_cli.so").path, "-dc", "-q")
                .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            val progress = java.util.concurrent.atomic.AtomicLong()
            val feed = thread(name = "kestrel-tools-feed") {
                // zstd's stdin is closed whatever happens (an asset that cannot be opened included), or zstd waits for ever
                try {
                    ctx.assets.open(archiveAsset).use { i ->
                        val b = ByteArray(1 shl 16)
                        while (true) { val r = i.read(b); if (r < 0) break; zstd.outputStream.write(b, 0, r); progress.addAndGet(r.toLong()) }
                    }
                } catch (e: java.io.IOException) { Log.w(tag, "feeding zstd: $e") }
                finally { try { zstd.outputStream.close() } catch (_: java.io.IOException) {} }
            }
            val untar = ProcessBuilder(
                paths.launcher.path, "--backend", "trap", "--rootfs", tmp.path, "--state", state.path,
                "--bind", "${File(paths.lib, "libkestrel_untar.so").path}:/.kestrel-untar",
                "--", "/.kestrel-untar",
            ).redirectErrorStream(true).start()
            val pump = thread(name = "kestrel-tools-pump") {
                try {
                    zstd.inputStream.use { i ->
                        untar.outputStream.use { o ->
                            val b = ByteArray(1 shl 16)
                            while (true) { val r = i.read(b); if (r < 0) break; o.write(b, 0, r); progress.addAndGet(r.toLong()) }
                        }
                    }
                } catch (e: java.io.IOException) { Log.w(tag, "unpack pipe: $e") }
            }
            // no-progress watchdog: a pipe that stops moving for NO_PROGRESS_MS ends both processes
            val finished = java.util.concurrent.atomic.AtomicBoolean(false)
            val watchdog = thread(name = "kestrel-tools-watchdog", isDaemon = true) {
                var last = -1L; var since = System.currentTimeMillis()
                while (!finished.get()) {
                    try { Thread.sleep(1000) } catch (_: InterruptedException) { break }
                    val now = progress.get()
                    if (now != last) { last = now; since = System.currentTimeMillis() }
                    else if (System.currentTimeMillis() - since > NO_PROGRESS_MS) {
                        Log.w(tag, "unpack stalled: ending it"); untar.destroyForcibly(); zstd.destroyForcibly(); break
                    }
                }
            }
            val out = untar.inputStream.bufferedReader().readText()
            val uc = untar.waitFor()
            finished.set(true); watchdog.interrupt()
            // an untar that ended early leaves zstd blocked on a full pipe: end it, or the joins never return
            if (uc != 0) zstd.destroyForcibly()
            pump.join(); feed.join()
            val zc = zstd.waitFor()
            if (zc != 0 || uc != 0) throw java.io.IOException("unpacking $dirName failed (zstd $zc, untar $uc): ${out.lines().take(3).joinToString("; ")}")
            File(tmp, ".kestrel-untar").delete()
            verify(tmp, id)
            // read-only on the host too (the session also mounts it read-only); removal makes it writable first
            tmp.walkBottomUp().forEach { it.setWritable(false, false) }
            if (!tmp.renameTo(dir)) throw java.io.IOException("could not move $dirName into place")
            Log.i(tag, "$dirName $id unpacked")
        } finally {
            Installer.removeTree(tmp); Installer.removeTree(state)
        }
    }

    companion object {
        /** MANIFEST lines `<sha256>  ./<path>` as path → hash. */
        private fun entries(manifest: File): Map<String, String> =
            manifest.readLines().filter { it.isNotBlank() }.associate { l ->
                val h = l.substringBefore(' ')
                require(h.length == 64) { "bad MANIFEST line" }
                l.substring(h.length).trim().removePrefix("./") to h
            }

        /** Every file the MANIFEST lists is there with its hash, and nothing else is. */
        internal fun verify(dir: File, id: String) {
            val manifest = File(dir, "MANIFEST")
            if (!manifest.isFile || !sha256(manifest).startsWith(id)) throw java.io.IOException("the bundle does not match its id")
            val listed = entries(manifest)
            for ((path, hash) in listed) {
                val f = File(dir, path)
                if (hashOf(f) != hash) throw java.io.IOException("the bundle is damaged ($path)")
            }
            val extra = dir.walkTopDown().filter { Files.isSymbolicLink(it.toPath()) || it.isFile }.map { it.relativeTo(dir).path }.toSet() - listed.keys - "MANIFEST"
            if (extra.isNotEmpty()) throw java.io.IOException("unexpected files in the bundle (${extra.first()})")
        }

        /** A file's sha256; a symbolic link's is that of its target text (`null` when there is neither). */
        private fun hashOf(f: File): String? = when {
            Files.isSymbolicLink(f.toPath()) -> sha256(Files.readSymbolicLink(f.toPath()).toString().toByteArray())
            f.isFile -> sha256(f)
            else -> null
        }

        private fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        private fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { inp -> val b = ByteArray(1 shl 16); while (true) { val r = inp.read(b); if (r < 0) break; md.update(b, 0, r) } }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /** Removes everything in [root] but the folders named in [keep]: the current bundle and one a running session has mounted. */
        internal fun prune(root: File, keep: Set<String>, remove: (File) -> Unit = Installer::removeTree) {
            root.listFiles()?.filter { it.name !in keep }?.forEach(remove)
        }

        private val ID = Regex("[0-9a-f]{16}")
        private val LOCK = Any()
        private const val NO_PROGRESS_MS = 45_000L
    }
}

/** Kestrel's guest tools: `/opt/kestrel/tools` (see [GuestBundle]). */
class GuestTools(ctx: Context, paths: Paths) : GuestBundle(ctx, paths, "guest-tools", "guest-tools.tar.zst", "guest-tools.id", "kestrel-tools")

/**
 * Kestrel's Mesa: Turnip, Zink and GBM, the files of the kestrel-mesa package's /opt/kestrel/mesa
 * (tools/build-guest-mesa.sh), mounted read-only at `/opt/kestrel/mesa` in every system, shadowing the
 * package's own copy where a system has one, so every distribution runs the app's Mesa.
 */
class GuestMesa(ctx: Context, paths: Paths) : GuestBundle(ctx, paths, "guest-mesa", "guest-mesa.tar.zst", "guest-mesa.id", "kestrel-mesa") {
    companion object {
        /** The version line of a Mesa folder (its kestrel-mesa.version), or null. */
        fun versionOf(dir: File): String? = try { File(dir, "kestrel-mesa.version").readText().trim().takeIf { it.isNotEmpty() } } catch (_: Exception) { null }
    }
}
