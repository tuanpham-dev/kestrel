package app.kestrel.linux.window

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface

/** The icon of an app with none: its first letter in white on a rounded tile (the colour comes from the app's id, so it stays the same). */
object LetterIcon {
    private val TINTS = intArrayOf(0xFF5B7DB1.toInt(), 0xFF4F9A8A.toInt(), 0xFF8A6FB5.toInt(), 0xFFC0714E.toInt(),
        0xFF6E8F4E.toInt(), 0xFFB5586E.toInt(), 0xFF5A8FA8.toInt(), 0xFF9A8450.toInt())

    /** The letter shown for [name]: its first letter or digit, upper case, "?" when it has none. */
    fun letter(name: String?): String = name.orEmpty().firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"

    fun tint(key: String): Int = TINTS[(key.hashCode() and 0x7FFFFFFF) % TINTS.size]

    fun draw(name: String?, key: String, size: Int): Bitmap {
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = tint(key)
        c.drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), size * 0.22f, size * 0.22f, p)
        p.color = 0xFFFFFFFF.toInt()
        p.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        p.textSize = size * 0.5f
        p.textAlign = Paint.Align.CENTER
        c.drawText(letter(name), size / 2f, size / 2f - (p.ascent() + p.descent()) / 2f, p)
        return b
    }
}
