package com.mistral.tacho.ui

import android.content.Context

import com.mistral.tacho.R
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.util.Calendar
import kotlin.math.ceil

/**
 * Графічний місячний календар: 7 колонок (пн..нд), кожен день — заокруглена плитка,
 * колір = стан дня (зелений/жовтий/червоний/сірий), крапки-маркери подій,
 * обведення — вибраний день. Тап по дню -> onDayClick(dayOfMonth).
 */
class CalendarGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var onDayClick: ((Int) -> Unit)? = null

    private var daysInMonth = 30
    private var firstOffset = 0
    private var selectedDay = 0
    private var dayColors: Map<Int, Int> = emptyMap()
    private var dayMarkers: Map<Int, List<Int>> = emptyMap()
    private var dimDays: Set<Int> = emptySet()
    /** Дні з напівзаповненням по діагоналі: біт 1 = дев'ятка (нижньо-правий кут), біт 2 = зміна 13+ (верхньо-лівий). */
    private var halfDays: Map<Int, Int> = emptyMap()
    private val halfPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val triPath = Path()
    private val clipPath = Path()

    private val d = resources.displayMetrics.density
    private val cellH = 40f * d
    private val headerH = 20f * d
    private val gap = 3f * d

    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * d
    }
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = context.getColor(R.color.ds_text_dim)
        textSize = 11f * d
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    fun setData(
        year: Int,
        month0: Int,
        colors: Map<Int, Int>,
        markers: Map<Int, List<Int>>,
        selected: Int,
        dim: Set<Int>,
        half: Map<Int, Int> = emptyMap()
    ) {
        val c = Calendar.getInstance()
        c.clear()
        c.set(year, month0, 1)
        daysInMonth = c.getActualMaximum(Calendar.DAY_OF_MONTH)
        val dow = c.get(Calendar.DAY_OF_WEEK)
        firstOffset = (dow + 5) % 7
        dayColors = colors
        dayMarkers = markers
        selectedDay = selected
        dimDays = dim
        halfDays = half
        requestLayout()
        invalidate()
    }

    private fun rows(): Int =
        ceil((firstOffset + daysInMonth) / 7.0).toInt().coerceAtLeast(1)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (headerH + rows() * cellH + gap).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val cellW = w / 7f
        val names = arrayOf("пн", "вт", "ср", "чт", "пт", "сб", "нд")
        for (i in 0 until 7) {
            canvas.drawText(names[i], i * cellW + cellW / 2f, headerH - 6f * d, headPaint)
        }

        for (day in 1..daysInMonth) {
            val idx = firstOffset + day - 1
            val row = idx / 7
            val col = idx % 7
            val left = col * cellW + gap
            val top = headerH + row * cellH + gap
            val right = left + cellW - gap * 2
            val bottom = top + cellH - gap * 2
            rect.set(left, top, right, bottom)

            cellPaint.color = dayColors[day] ?: context.getColor(R.color.ds_track)
            if (day in dimDays) cellPaint.alpha = 60
            else cellPaint.alpha = 255
            if ((halfDays[day] ?: 0) != 0) {
                // Діагональне напівзаповнення: темна основа + трикутники від кутів.
                cellPaint.color = context.getColor(R.color.ds_track)
                cellPaint.alpha = 255
                canvas.drawRoundRect(rect, 8f * d, 8f * d, cellPaint)
                val mask = halfDays[day] ?: 0
                clipPath.reset()
                clipPath.addRoundRect(rect, 8f * d, 8f * d, Path.Direction.CW)
                canvas.save()
                canvas.clipPath(clipPath)
                if (mask and 1 != 0) {
                    halfPaint.color = dayColors[day] ?: context.getColor(R.color.ds_amber)
                    halfPaint.alpha = if (day in dimDays) 60 else 255
                    triPath.reset()
                    triPath.moveTo(right, top)
                    triPath.lineTo(right, bottom)
                    triPath.lineTo(left, bottom)
                    triPath.close()
                    canvas.drawPath(triPath, halfPaint)
                }
                if (mask and 2 != 0) {
                    halfPaint.color = context.getColor(R.color.ds_orange)
                    halfPaint.alpha = if (day in dimDays) 60 else 255
                    triPath.reset()
                    triPath.moveTo(left, top)
                    triPath.lineTo(right, top)
                    triPath.lineTo(left, bottom)
                    triPath.close()
                    canvas.drawPath(triPath, halfPaint)
                }
                canvas.restore()
                halfPaint.color = dayColors[day] ?: context.getColor(R.color.ds_amber)
                halfPaint.alpha = 255
                halfPaint.style = Paint.Style.STROKE
                halfPaint.strokeWidth = 1.5f * d
                canvas.drawRoundRect(rect, 8f * d, 8f * d, halfPaint)
                halfPaint.style = Paint.Style.FILL
            } else {
                canvas.drawRoundRect(rect, 8f * d, 8f * d, cellPaint)
            }

            if (day == selectedDay) {
                selPaint.color = context.getColor(R.color.ds_accent)
                canvas.drawRoundRect(rect, 8f * d, 8f * d, selPaint)
            }

            val dimmed = day in dimDays
            numPaint.color = if (dimmed) context.getColor(R.color.ds_text_dim)
            else if (dayColors.containsKey(day)) 0xFF0B0F14.toInt()
            else context.getColor(R.color.ds_text_dim)
            numPaint.textSize = 14f * d
            numPaint.isFakeBoldText = true
            val cy = top + (cellH - gap * 2) / 2f
            val ty = cy - (numPaint.descent() + numPaint.ascent()) / 2f
            canvas.drawText(day.toString(), left + (right - left) / 2f, ty, numPaint)

            val marks = dayMarkers[day].orEmpty().take(3)
            if (marks.isNotEmpty()) {
                val dotR = 2.2f * d
                val total = marks.size * dotR * 2 + (marks.size - 1) * dotR
                var dx = left + (right - left) / 2f - total / 2f + dotR
                val dy = bottom - 5f * d
                for (col0 in marks) {
                    dotPaint.color = col0
                    if (dimmed) dotPaint.alpha = 80
                    canvas.drawCircle(dx, dy, dotR, dotPaint)
                    dx += dotR * 3
                }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.action) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                val cellW = width / 7f
                val col = (event.x / cellW).toInt().coerceIn(0, 6)
                val row = ((event.y - headerH) / cellH).toInt()
                if (row >= 0) {
                    val day = row * 7 + col - firstOffset + 1
                    if (day in 1..daysInMonth) {
                        onDayClick?.invoke(day)
                        performClick()
                        return true
                    }
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
