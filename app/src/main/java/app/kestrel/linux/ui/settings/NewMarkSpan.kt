package app.kestrel.linux.ui.settings

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.text.style.ReplacementSpan

/**
 * The New mark as the last characters of the app's name: it wraps with the last word instead of competing with the name for the
 * row's width. [gap] before it, [padH]/[padV] inside it (all px); it is centred on the line's own height.
 */
class NewMarkSpan(
    private val label: String, private val bg: Int, private val ink: Int, private val sizePx: Float,
    private val gap: Float, private val padH: Float, private val padV: Float, private val radius: Float,
) : ReplacementSpan() {

    private fun markPaint(base: Paint) = Paint(base).apply { textSize = sizePx; isFakeBoldText = true }

    override fun getSize(paint: Paint, text: CharSequence?, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int =
        Math.ceil(width(markPaint(paint).measureText(label).toDouble(), gap.toDouble(), padH.toDouble()).toDouble()).toInt()

    override fun draw(canvas: Canvas, text: CharSequence?, start: Int, end: Int, x: Float, top: Int, bottom: Int, y: Int, paint: Paint) {
        val p = markPaint(paint)
        val fm = p.fontMetrics
        val r = bounds(x, top.toFloat(), bottom.toFloat(), p.measureText(label), gap, padH, padV, fm.descent - fm.ascent)
        p.color = bg
        canvas.drawRoundRect(RectF(r[0], r[1], r[2], r[3]), radius, radius, p)
        // a 1 px outline in the label's colour at about a third of its opacity: the pill's shape reads on the card in both schemes
        p.style = Paint.Style.STROKE; p.strokeWidth = 1f; p.color = ink; p.alpha = OUTLINE_ALPHA
        canvas.drawRoundRect(RectF(r[0] + 0.5f, r[1] + 0.5f, r[2] - 0.5f, r[3] - 0.5f), radius, radius, p)
        p.style = Paint.Style.FILL; p.strokeWidth = 0f
        p.color = ink
        // the label's own baseline, centred in the pill
        canvas.drawText(label, r[0] + padH, (r[1] + r[3]) / 2f - (fm.ascent + fm.descent) / 2f, p)
    }

    companion object {
        /** 33% of 255: the outline's alpha. */
        const val OUTLINE_ALPHA = 84

        /** The span's advance: the gap, the pill's two paddings and the label. */
        fun width(labelWidth: Double, gap: Double, padH: Double) = gap + labelWidth + 2 * padH

        /** The pill's left, top, right and bottom for a span drawn at [x] on a line from [top] to [bottom]: centred on the line, [gap] right of [x]. */
        fun bounds(x: Float, top: Float, bottom: Float, labelWidth: Float, gap: Float, padH: Float, padV: Float, fontHeight: Float): FloatArray {
            val h = fontHeight + 2 * padV
            val mid = (top + bottom) / 2f
            val l = x + gap
            return floatArrayOf(l, mid - h / 2f, l + labelWidth + 2 * padH, mid + h / 2f)
        }
    }
}
