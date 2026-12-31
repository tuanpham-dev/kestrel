package app.kestrel.linux.input

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import kotlin.concurrent.thread

/**
 * Saves a game layout as a file, or makes a new layout from one, through Android's file picker. An activity of its own without a
 * picture, because the layouts' cards are in windows of two kinds. The files are small, but the place picked can be a slow one
 * (a cloud folder), so they are read and written off the main thread.
 */
@Suppress("DEPRECATION")
class PadFileActivity : Activity() {
    companion object {
        private const val TAG = "PadFile"
        private const val EXTRA_ID = "layout"
        private const val PICK = 1

        /** Layout [id] as a file. */
        fun save(from: Activity, id: String) = from.startActivity(Intent(from, PadFileActivity::class.java).putExtra(EXTRA_ID, id))

        /** A new layout from a file; it becomes the current one. */
        fun open(from: Activity) = from.startActivity(Intent(from, PadFileActivity::class.java))
    }

    /** The layout to save; null: a file is opened. */
    private val id: String? get() = intent.getStringExtra(EXTRA_ID)
    private fun layout() = PadRepo.layouts.firstOrNull { it.id == id }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        PadRepo.init(getSharedPreferences("desktop", Context.MODE_PRIVATE))
        if (state != null) return // the picker is already up
        val pick = if (id != null) {
            val d = layout() ?: return finish()
            Intent(Intent.ACTION_CREATE_DOCUMENT).putExtra(Intent.EXTRA_TITLE, PadStore.fileName(d.name)).setType("application/octet-stream")
        } else Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
        try {
            startActivityForResult(pick.addCategory(Intent.CATEGORY_OPENABLE), PICK)
        } catch (_: ActivityNotFoundException) {
            done("This device has no file picker.")
        }
    }

    @Deprecated("Activity result API not used in this plain Activity")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri = data?.data?.takeIf { resultCode == RESULT_OK } ?: return finish()
        if (id != null) write(uri) else read(uri)
    }

    private fun write(uri: Uri) {
        val d = layout() ?: return finish()
        thread {
            val ok = try {
                contentResolver.openOutputStream(uri, "wt")?.use { it.write(PadStore.toFile(d).toByteArray()); true } ?: false
            } catch (e: Exception) { Log.w(TAG, "not saved: $e"); false }
            runOnUiThread { done(if (ok) "Layout saved: ${d.name}" else "The layout could not be saved there.") }
        }
    }

    private fun read(uri: Uri) {
        thread {
            val bytes = try {
                contentResolver.openInputStream(uri)?.use { s ->
                    // one byte more than allowed, so a larger file is known without reading it
                    val b = ByteArray(PadStore.FILE_MAX + 1)
                    var n = 0
                    while (n < b.size) { val k = s.read(b, n, b.size - n); if (k < 0) break; n += k }
                    b.copyOf(n)
                }
            } catch (e: Exception) { Log.w(TAG, "not read: $e"); null }
            val doc = bytes?.takeIf { it.size <= PadStore.FILE_MAX }?.let { PadStore.fromFile(it.decodeToString()) }
            runOnUiThread {
                if (bytes == null) return@runOnUiThread done("The file could not be read.")
                if (doc == null) return@runOnUiThread done("This file is not a Kestrel game layout.")
                val made = PadRepo.addCopy(doc) ?: return@runOnUiThread done(PadCards.FULL_REASON)
                PadRepo.use(made.id)
                done("New layout: ${made.name}")
            }
        }
    }

    private fun done(text: String) {
        Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()
        finish()
    }
}
