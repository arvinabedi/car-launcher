package app.dash.home

import android.content.Context
import android.graphics.Canvas
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.View
import kotlin.math.max

/**
 * The home screen's big text: as large as it fits, from [maxPx] down to [minPx], on one or two lines, never broken
 * inside a word. Below [minPx] the second line ends in an ellipsis. Drawn from one StaticLayout, rebuilt only when the
 * text or the space changes.
 */
class BigTitle(context: Context, private val maxPx: Float, private val minPx: Float, face: Typeface, spacingEm: Float) : View(context) {
    private val paint = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply {
        typeface = face
        letterSpacing = spacingEm
    }
    private var layout: StaticLayout? = null

    var text: String = ""
        set(value) {
            if (value != field) {
                field = value
                contentDescription = value
                // Laid out now in the space it has: a new text the same size as the old one gets no new measure pass
                // (seen on the emulator: the clock, then "Khaak", drew nothing). A different height asks for one.
                val l = if (width > 0) fit(width, lastMaxH) else null
                layout = l
                if (l == null || l.height != height) requestLayout()
                invalidate()
            }
        }

    var color: Int = 0xFFFFFFFF.toInt()
        set(value) {
            if (value != field) {
                field = value
                paint.color = value
                invalidate()
            }
        }

    /** Height kept free under the text for the line below it, so the two fit the space together. */
    var reserveBelow = 0
    private var lastMaxH = Int.MAX_VALUE

    init {
        paint.color = color
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = MeasureSpec.getSize(widthSpec)
        val maxH = if (MeasureSpec.getMode(heightSpec) == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE
        else MeasureSpec.getSize(heightSpec) - reserveBelow
        lastMaxH = maxH
        val l = fit(w, maxH)
        layout = l
        setMeasuredDimension(w, l?.height ?: 0)
    }

    private fun build(size: Float, width: Int, maxLines: Int): StaticLayout {
        paint.textSize = size
        return StaticLayout.Builder.obtain(text, 0, text.length, paint, max(1, width))
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setLineSpacing(0f, 0.92f)
            .setIncludePad(false)
            .setMaxLines(maxLines)
            .setEllipsize(TextUtils.TruncateAt.END)
            .build()
    }

    private fun fits(size: Float, width: Int, maxH: Int): Boolean {
        paint.textSize = size
        if (text.split(' ').any { it.isNotEmpty() && paint.measureText(it) > width }) return false
        val l = build(size, width, 3)
        return l.lineCount <= 2 && l.height <= maxH
    }

    private fun fit(width: Int, maxH: Int): StaticLayout? {
        if (text.isEmpty() || width <= 0) return null
        if (fits(maxPx, width, maxH)) return build(maxPx, width, 2)
        if (!fits(minPx, width, maxH)) return build(minPx, width, 2)
        var lo = minPx
        var hi = maxPx
        repeat(8) {
            val mid = (lo + hi) / 2f
            if (fits(mid, width, maxH)) lo = mid else hi = mid
        }
        return build(lo, width, 2)
    }

    override fun onDraw(canvas: Canvas) {
        if (layout == null && text.isNotEmpty() && width > 0) layout = fit(width, lastMaxH)
        layout?.draw(canvas)
    }
}
