package app.kestrel.linux.install

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/**
 * The runtime keeps a hard link as symlinks whose targets are absolute host paths (`.l2s.*`).
 * A system is unpacked into `<id>-new` and renamed to `<id>`, so every record of a restored
 * (or newly installed) system names the folder that no longer exists. These are retargeted to
 * the final folder; no symlink is followed, and only records under the old folder are touched.
 */
object LinkRecords {
    private const val PREFIX = ".l2s."
    private const val STORE = ".l2s"

    /** Whether [target] is a link record's target: an absolute path whose last part starts with `.l2s.`. */
    private fun isRecord(target: String) = target.startsWith("/") && target.substringAfterLast('/').startsWith(PREFIX)

    /**
     * The records under [root] whose target is inside a folder named [oldName] (wherever it was:
     * the app's data folder is reachable by more than one path, and the runtime writes one of them)
     * are pointed into [to] instead; the number changed.
     */
    fun retarget(root: File, oldName: String, to: File): Int {
        val marker = "/$oldName/"; val new = to.path.trimEnd('/') + "/"
        var n = 0
        Files.walkFileTree(root.toPath(), object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isSymbolicLink) {
                    try {
                        val t = Files.readSymbolicLink(file).toString()
                        val at = t.indexOf(marker)
                        if (isRecord(t) && at >= 0) {
                            Files.delete(file)
                            Files.createSymbolicLink(file, File(new + t.substring(at + marker.length)).toPath())
                            n++
                        }
                    } catch (e: IOException) { /* a file we cannot change keeps its old target */ }
                }
                return FileVisitResult.CONTINUE
            }
            override fun visitFileFailed(file: Path, exc: IOException) = FileVisitResult.CONTINUE
        })
        return n
    }

    /**
     * Repairs a system whose records still name its unpack folder `<folder>-new` (restored before
     * this was fixed). Cheap when nothing is wrong: one record of the store (`/.l2s`, which holds
     * the chain of every hard link) is read, and the tree is walked only when it is stale.
     * Returns the number of records changed.
     */
    fun repair(root: File): Int {
        val store = File(root, STORE)
        val names = store.list() ?: return 0
        val marker = "/" + root.name + "-new/"
        val stale = names.any { name ->
            try {
                val t = Files.readSymbolicLink(File(store, name).toPath()).toString()
                isRecord(t) && t.contains(marker)
            } catch (e: Exception) { false }
        }
        return if (stale) retarget(root, root.name + "-new", root) else 0
    }
}
