package app.kestrel.linux.files

import android.database.Cursor
import android.database.MatrixCursor
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract.Document
import android.provider.DocumentsContract.Root
import android.provider.DocumentsProvider
import android.system.Os
import android.system.OsConstants
import android.webkit.MimeTypeMap
import app.kestrel.linux.session.Paths
import java.io.File
import java.io.FileNotFoundException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The Linux home folder in Android's Files app and file pickers.
 *
 * Documents are paths under the desktop user's home in the guest (/home/kestrel, or the name chosen at creation). The guest's view is shown: the runtime's
 * hard-link helper files (`.l2s.*`) are hidden and the links to them are shown as the files they
 * are; other symbolic links are not followed out of the home. Files and folders created from
 * Android are stamped as the guest user's (the runtime's owner record, `user.kestrel.own`), so
 * Linux apps can change them.
 */
class KestrelDocumentsProvider : DocumentsProvider() {
    /** The active system's desktop user's home (it changes when Settings switches systems, or the user is renamed). */
    private val home: File get() = Paths(context!!).let { it.desktopHome(it.system) }

    override fun onCreate(): Boolean = true

    private val rootCols = arrayOf(Root.COLUMN_ROOT_ID, Root.COLUMN_FLAGS, Root.COLUMN_TITLE, Root.COLUMN_SUMMARY, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_ICON, Root.COLUMN_AVAILABLE_BYTES)
    private val docCols = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS, Document.COLUMN_SIZE)

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(projection ?: rootCols).apply {
        if (!home.isDirectory) return@apply
        newRow().add(Root.COLUMN_ROOT_ID, "home")
            .add(Root.COLUMN_FLAGS, Root.FLAG_SUPPORTS_CREATE or Root.FLAG_SUPPORTS_IS_CHILD or Root.FLAG_LOCAL_ONLY)
            .add(Root.COLUMN_TITLE, "Linux")
            .add(Root.COLUMN_SUMMARY, "Home folder")
            .add(Root.COLUMN_DOCUMENT_ID, ROOT_DOC)
            .add(Root.COLUMN_ICON, android.R.drawable.ic_menu_manage)
            .add(Root.COLUMN_AVAILABLE_BYTES, home.usableSpace)
    }

    /** The document's name as the user sees it (not resolved), refusing `..`, `.` and absolute parts. */
    private fun shownOf(id: String): File {
        val rel = if (id == ROOT_DOC) "" else id.removePrefix("$ROOT_DOC/")
        if (id != ROOT_DOC && !id.startsWith("$ROOT_DOC/")) throw FileNotFoundException(id)
        if (rel.split('/').any { it == ".." || it == "." || it.isEmpty() && rel.isNotEmpty() } || rel.startsWith("/")) throw FileNotFoundException(id)
        return if (rel.isEmpty()) home else File(home, rel)
    }

    /**
     * Document id → the file it stands for, refusing anything that leaves the home folder (a
     * runtime hard link's backing file in the rootfs's link store is allowed).
     */
    private fun fileOf(id: String): File {
        val shown = shownOf(id)
        // every parent must be a real directory inside the home (no symlinked folders)
        val homeReal = home.canonicalPath
        val parent = shown.parentFile
        if (shown != home && parent != null && parent.canonicalPath.let { it != homeReal && !it.startsWith("$homeReal/") }) throw FileNotFoundException(id)
        val real = resolve(shown) ?: throw FileNotFoundException(id)
        val c = real.canonicalPath
        val linkStore = File(Paths(context!!).rootfs, ".l2s").canonicalPath
        if (c != homeReal && !c.startsWith("$homeReal/") && !(real != shown && c.startsWith("$linkStore/"))) throw FileNotFoundException(id)
        return real
    }

    private fun idOf(f: File): String {
        val rel = f.path.removePrefix(home.path).trimStart('/')
        return if (rel.isEmpty()) ROOT_DOC else "$ROOT_DOC/$rel"
    }

    /**
     * The file a name stands for in the guest: itself, or for a runtime hard link (a symlink to a
     * `.l2s.` file) that file. Other symlinks: null (not followed from Android).
     */
    private fun resolve(f: File): File? {
        val st = try { Os.lstat(f.path) } catch (e: Exception) { return if (f == home) f else null }
        if (!OsConstants.S_ISLNK(st.st_mode)) return f
        val target = try { Os.readlink(f.path) } catch (e: Exception) { return null }
        val t = if (target.startsWith("/")) File(target) else File(f.parentFile, target)
        return if (t.name.startsWith(".l2s.") && t.exists()) t else null
    }

    private fun addRow(c: MatrixCursor, shownAs: File, real: File) {
        val dir = real.isDirectory
        val mime = if (dir) Document.MIME_TYPE_DIR else mimeOf(shownAs.name)
        var flags = Document.FLAG_SUPPORTS_DELETE or Document.FLAG_SUPPORTS_RENAME
        if (dir) flags = flags or Document.FLAG_DIR_SUPPORTS_CREATE
        else if (real.canWrite()) flags = flags or Document.FLAG_SUPPORTS_WRITE
        c.newRow().add(Document.COLUMN_DOCUMENT_ID, idOf(shownAs))
            .add(Document.COLUMN_MIME_TYPE, mime)
            .add(Document.COLUMN_DISPLAY_NAME, if (shownAs == home) "Linux home" else shownAs.name)
            .add(Document.COLUMN_LAST_MODIFIED, real.lastModified())
            .add(Document.COLUMN_FLAGS, flags)
            .add(Document.COLUMN_SIZE, if (dir) null else real.length())
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor = MatrixCursor(projection ?: docCols).apply {
        addRow(this, shownOf(documentId), fileOf(documentId))
    }

    override fun queryChildDocuments(parentDocumentId: String, projection: Array<out String>?, sortOrder: String?): Cursor =
        MatrixCursor(projection ?: docCols).apply {
            val dir = fileOf(parentDocumentId)
            val shownDir = shownOf(parentDocumentId)
            dir.listFiles()?.sortedBy { it.name.lowercase() }?.forEach { f ->
                // the runtime's helpers are not the user's files
                if (f.name.startsWith(".l2s.") || f.name.startsWith(".kestrel-")) return@forEach
                val real = resolve(f) ?: return@forEach
                addRow(this, File(shownDir, f.name), real)
            }
        }

    override fun openDocument(documentId: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor {
        val f = fileOf(documentId)
        if (f.isDirectory) throw FileNotFoundException("a folder")
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val dir = fileOf(parentDocumentId)
        val name = displayName.replace('/', '_').ifEmpty { "file" }
        var f = File(dir, name)
        var n = 1
        while (f.exists()) f = File(dir, if ('.' in name && mimeType != Document.MIME_TYPE_DIR) "${name.substringBeforeLast('.')} ($n).${name.substringAfterLast('.')}" else "$name ($n)").also { n++ }
        val ok = if (mimeType == Document.MIME_TYPE_DIR) f.mkdir() else f.createNewFile()
        if (!ok) throw FileNotFoundException("cannot create $name")
        stampGuestOwner(f)
        return idOf(File(shownOf(parentDocumentId), f.name))
    }

    override fun deleteDocument(documentId: String) {
        if (documentId == ROOT_DOC) throw FileNotFoundException("the home folder")
        fileOf(documentId) // confined to the home
        val shown = shownOf(documentId)
        if (!deleteTree(shown)) throw FileNotFoundException("cannot delete $documentId")
    }

    /**
     * Deletes [f] and, for a real directory, what is in it — never through a symbolic link: a
     * link is removed itself, its target is left alone (a folder can hold links to shared
     * storage or to the system).
     */
    private fun deleteTree(f: File): Boolean {
        val st = try { Os.lstat(f.path) } catch (e: Exception) { return false }
        if (OsConstants.S_ISDIR(st.st_mode)) f.listFiles()?.forEach { deleteTree(it) }
        return try { Os.remove(f.path); true } catch (e: Exception) { false }
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        if (documentId == ROOT_DOC) throw FileNotFoundException("the home folder")
        val shown = shownOf(documentId)
        fileOf(documentId) // must be inside
        val to = File(shown.parentFile, displayName.replace('/', '_'))
        if (to.exists() || !shown.renameTo(to)) throw FileNotFoundException("cannot rename to $displayName")
        return idOf(to)
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean = try {
        // compared after validation: no `..` games with prefixes
        shownOf(parentDocumentId); shownOf(documentId)
        documentId != parentDocumentId && (parentDocumentId == ROOT_DOC || documentId.startsWith("$parentDocumentId/"))
    } catch (e: FileNotFoundException) { false }

    private fun mimeOf(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    companion object {
        const val ROOT_DOC = "home"
        private const val OWN_MAGIC = 0x4b4f574e
        /** The guest's desktop user (kestrel-session creates it with this uid and gid). */
        private const val GUEST_UID = 70000

        /** The 16 bytes of the `user.kestrel.own` record for the guest user. */
        fun guestOwnerRecord(): ByteArray =
            ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).putInt(OWN_MAGIC).putInt(GUEST_UID).putInt(GUEST_UID).putInt(0).array()

        /**
         * Records the guest user as owner (the runtime's `user.kestrel.own`: magic, uid, gid,
         * mode 0 = the host's permission bits), as a file the user made in Linux would be.
         */
        fun stampGuestOwner(f: File) {
            val b = guestOwnerRecord()
            try { Os.setxattr(f.path, "user.kestrel.own", b, 0) } catch (e: Exception) { android.util.Log.w("kestrel-files", "owner of ${f.name}: $e") }
        }
    }
}
