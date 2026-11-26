package app.kestrel.linux.dev

import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import app.kestrel.linux.window.SvgRender
import java.io.File
import kotlin.concurrent.thread

/**
 * Debug-only: renders every SVG in the app's external `files/icons-in` with the small renderer, with the
 * library and with the final choice, writes PNGs to `files/icons-out` and a report to `files/icons-out/report.txt`,
 * then finishes. Start it with `am start -n app.kestrel.linux/.dev.IconDumpActivity --ei size 192`.
 */
class IconDumpActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val size = intent.getIntExtra("size", 192)
        val base = getExternalFilesDir(null)!!
        thread(name = "icon-dump") {
            val out = File(base, "icons-out").also { it.deleteRecursively(); it.mkdirs() }
            val report = StringBuilder()
            for (f in File(base, "icons-in").listFiles().orEmpty().sortedBy { it.name }) {
                try {
                    val raw = f.readBytes().let { b -> if (b.size > 2 && b[0] == 0x1f.toByte()) java.util.zip.GZIPInputStream(b.inputStream()).readBytes() else b }
                    for ((tag, b) in listOf("lite" to SvgRender.renderLite(raw, size), "lib" to SvgRender.renderLibrary(raw, size), "final" to SvgRender.render(raw, size))) {
                        if (b == null) { report.append("${f.name} $tag NULL ${SvgRender.lastError}\n"); SvgRender.lastError = null; continue }
                        val px = IntArray(size * size)
                        b.getPixels(px, 0, size, 0, 0, size, size)
                        report.append("${f.name} $tag opaque=${px.count { (it ushr 24) > 16 }}\n")
                        File(out, "${f.name}.$tag.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    }
                } catch (e: Throwable) { report.append("${f.name} EXC $e\n") }
            }
            File(out, "report.txt").writeText(report.toString())
            sheet(out, size)
            runOnUiThread { finish() }
        }
    }

    /** One picture of all of them: per file a label, the small renderer's drawing, the library's, on mid grey. */
    private fun sheet(out: File, size: Int) {
        val names = out.list().orEmpty().filter { it.endsWith(".lite.png") }.map { it.removeSuffix(".lite.png") }.sorted()
        val cols = 3
        val cw = size * 2 + 30; val ch = size + 40
        val rows = (names.size + cols - 1) / cols
        val b = Bitmap.createBitmap(cw * cols, ch * rows, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b)
        c.drawColor(0xFF8A8A8A.toInt())
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); textSize = 18f }
        for ((i, n) in names.withIndex()) {
            val x = (i % cols) * cw; val y = (i / cols) * ch
            c.drawText(n.removePrefix("usr_share_icons_"), x + 6f, y + 22f, p)
            for ((k, tag) in listOf("lite", "lib").withIndex()) {
                android.graphics.BitmapFactory.decodeFile(File(out, "$n.$tag.png").path)?.let { c.drawBitmap(it, x + 6f + k * (size + 12f), y + 32f, null) }
            }
        }
        File(out, "sheet.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
