package com.mistral.tacho.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Вертикальний граф дня в стилі роздруківки тахографа: час іде зверху вниз,
 * кольорова смуга режимів зліва, праворуч — підписи інтервалів (час, режим, тривалість).
 * Позначки порушень — короткі поперечні риски на смузі. Тап — збільшити/зменшити масштаб.
 */
class DayTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Seg(val start: Int, val end: Int, val label: String, val color: Int)

    private var segs: List<Seg> = emptyList()
    private var marks: List<Pair<Int, Int>> = emptyList()

    private val d = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val hourW = 34f * d
    private val barW = 18f * d
    private val padTop = 8f * d
    private var zoomed = false
    private val pxPerHour: Float get() = (if (zoomed) 16f else 10f) * d

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF232E3A.toInt()
    }
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x668FA1B0
        strokeWidth = 1f * d
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.5f * d
    }
    private val hourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF8FA1B0.toInt()
        textSize = 10f * sp
        fontFeatureSettings = "tnum"
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * sp
        fontFeatureSettings = "tnum"
    }

    init {
        setOnClickListener {
            zoomed = !zoomed
            requestLayout()
            invalidate()
        }
    }

    fun setSegments(list: List<Seg>) {
        segs = list
        requestLayout()
        invalidate()
    }

    fun setMarks(list: List<Pair<Int, Int>>) {
        marks = list
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = (padTop * 2 + 24f * pxPerHour).toInt()
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val h0 = padTop
        val barX = hourW
        val pph = pxPerHour
        val dayH = 24f * pph

        for (hour in 0..24 step 2) {
            val y = h0 + hour * pph
            canvas.drawLine(hourW - 6f * d, y, barX, y, tickPaint)
            if (hour < 24) {
                canvas.drawText(String.format("%02d", hour), 0f, y - 2f * d, hourPaint)
            }
        }

        canvas.drawRoundRect(
            RectF(barX, h0, barX + barW, h0 + dayH), 3f * d, 3f * d, trackPaint
        )

        var lastLabelBottom = 0f
        for (s in segs) {
            val y1 = h0 + s.start / 60f * pph
            val y2 = h0 + s.end / 60f * pph
            segPaint.color = s.color
            canvas.drawRect(
                RectF(barX, y1, barX + barW, y2.coerceAtMost(h0 + dayH)), segPaint
            )

            val dur = s.end - s.start
            if (dur < 20) continue
            val text = String.format(
                "%02d:%02d\u2013%02d:%02d  %s",
                s.start / 60, s.start % 60, s.end / 60, s.end % 60, s.label
            )
            val ty = y1 + 12f * d
            if (ty - labelPaint.textSize < lastLabelBottom) continue
            labelPaint.color = s.color
            canvas.drawText(text, barX + barW + 8f * d, ty, labelPaint)
            lastLabelBottom = ty + 3f * d
        }

        for ((minute, color) in marks) {
            if (minute < 0 || minute > 1440) continue
            val y = h0 + minute / 60f * pph
            markPaint.color = color
            canvas.drawLine(barX - 3f * d, y, barX + barW + 3f * d, y, markPaint)
        }
    }
}
