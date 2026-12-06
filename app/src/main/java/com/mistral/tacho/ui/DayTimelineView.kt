package com.mistral.tacho.ui

import android.content.Context

import com.mistral.tacho.R
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Вертикальний граф дня в стилі роздруківки тахографа. Кожна зміна режиму = свій рядок:
 * смуга розтягується так, щоб навіть короткий інтервал мав місце для підписа (іконка + час),
 * тому граф дорівнює довжині повного списку дій. Підпис стоїть рівно навпроти свого
 * інтервалу, нічого не налізає один на одного. Лінії годин інтерполюються у розтягнутій
 * шкалі. Позначки порушень — поперечні риски. Тап — збільшити/зменшити масштаб.
 */
class DayTimelineView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class Seg(val start: Int, val end: Int, val label: String, val color: Int)

    private class Row(val seg: Seg, val yTop: Float, val yBottom: Float)

    private var segs: List<Seg> = emptyList()
    private var marks: List<Pair<Int, Int>> = emptyList()
    private var rows: List<Row> = emptyList()
    private var contentBottom = 0f

    private val d = resources.displayMetrics.density
    private val sp = resources.displayMetrics.scaledDensity
    private val hourW = 34f * d
    private val barW = 18f * d
    private val padTop = 8f * d
    private val rowH = 22f * d
    private var zoomLevel = 1
    private val pxPerHour: Float get() = (when (zoomLevel) { 2 -> 16f; 3 -> 24f; else -> 10f }) * d

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_track)
    }
    private val segPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_text_dim)
        alpha = 0x66
        strokeWidth = 1f * d
    }
    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2.5f * d
    }
    private val hourPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_text_dim)
        textSize = 10f * sp
        fontFeatureSettings = "tnum"
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * sp
        fontFeatureSettings = "tnum"
    }

    init {
        setOnClickListener {
            zoomLevel = zoomLevel % 3 + 1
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

    private fun computeLayout(pph: Float): Float {
        val out = ArrayList<Row>(segs.size)
        var y = padTop
        for (s in segs) {
            val h = maxOf((s.end - s.start) / 60f * pph, rowH)
            out.add(Row(s, y, y + h))
            y += h
        }
        rows = out
        return y
    }

    /** Y хвилини доби у розтягнутій шкалі рядків (з інтерполяцією всередині рядка). */
    private fun yOfMinute(minute: Int): Float {
        if (rows.isEmpty()) return padTop
        if (minute <= rows.first().seg.start) return rows.first().yTop
        for (r in rows) {
            if (minute < r.seg.end) {
                val len = (r.seg.end - r.seg.start).coerceAtLeast(1)
                val frac = (minute - r.seg.start).toFloat() / len
                return r.yTop + frac * (r.yBottom - r.yTop)
            }
        }
        return rows.last().yBottom
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        contentBottom = computeLayout(pxPerHour)
        val h = maxOf((contentBottom + padTop).toInt(), (padTop * 2 + 24f * pxPerHour).toInt())
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val barX = hourW
        val bottom = contentBottom
        val zoomPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = context.getColor(R.color.ds_text_dim)
            textSize = 11f * sp
            textAlign = Paint.Align.RIGHT
        }
        canvas.drawText("$zoomLevel\u00D7", width - 4f * d, padTop + 11f * sp, zoomPaint)

        if (rows.isEmpty()) {
            canvas.drawRoundRect(
                RectF(barX, padTop, barX + barW, padTop + 24f * pxPerHour),
                3f * d, 3f * d, trackPaint
            )
            return
        }

        canvas.drawRoundRect(
            RectF(barX, padTop, barX + barW, bottom), 3f * d, 3f * d, trackPaint
        )

        for (hour in 0..24 step 2) {
            val y = yOfMinute(hour * 60).coerceIn(padTop, bottom)
            canvas.drawLine(hourW - 6f * d, y, barX, y, tickPaint)
            if (hour < 24) {
                canvas.drawText(String.format("%02d", hour), 0f, y - 2f * d, hourPaint)
            }
        }

        for (r in rows) {
            segPaint.color = r.seg.color
            canvas.drawRect(RectF(barX, r.yTop, barX + barW, r.yBottom), segPaint)
            labelPaint.color = r.seg.color
            val ty = r.yTop + 15f * d
            if (ty <= r.yBottom + 1f) {
                canvas.drawText(r.seg.label, barX + barW + 8f * d, ty, labelPaint)
            }
        }

        for ((minute, color) in marks) {
            if (minute < 0 || minute > 1440) continue
            val y = yOfMinute(minute).coerceIn(padTop, bottom)
            markPaint.color = color
            canvas.drawLine(barX - 3f * d, y, barX + barW + 3f * d, y, markPaint)
        }
    }
}
