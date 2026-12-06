package com.mistral.tacho.ui

import android.content.Context

import com.mistral.tacho.R
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Кільцевий gauge (преміальний): дуга прогресу з округленими кінцями,
 * велике значення в центрі + підпис під кільцем.
 * Усі параметри задаються програмно (без attrs), щоб працювати з будь-якою версією layout.
 */
class RingGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var value: Int = 0
        set(v) { field = v; invalidate() }

    var max: Int = 1
        set(v) { field = if (v <= 0) 1 else v; invalidate() }

    /** Колір дуги прогресу. */
    var arcColor: Int = 0xFF3B82F6.toInt()
        set(v) { field = v; invalidate() }

    /** Великий текст у центрі (наприклад «2:31»). */
    var centerText: String = ""
        set(v) { field = v; invalidate() }

    /** Колір центрального тексту. */
    var centerTextColor: Int = 0xFFF2F5F7.toInt()
        set(v) { field = v; invalidate() }

    /** Підпис під кільцем («ДЕНЬ 9:00»). */
    var label: String = ""
        set(v) { field = v; invalidate() }

    /** Додатковий малий текст під підписом (залишок). */
    var subText: String = ""
        set(v) { field = v; invalidate() }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        fontFeatureSettings = "tnum"
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        val stroke = w * 0.085f
        val pad = stroke + w * 0.04f
        // Нижні ~28% висоти лишаємо під підпис.
        val ringSize = min(w - pad * 2, h * 0.72f - pad * 2).coerceAtLeast(1f)
        val ringLeft = (w - ringSize) / 2f
        val ringTop = pad
        rect.set(ringLeft, ringTop, ringLeft + ringSize, ringTop + ringSize)

        trackPaint.strokeWidth = stroke
        trackPaint.color = context.getColor(R.color.ds_track)
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)

        val fraction = (value.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        if (fraction > 0f) {
            valuePaint.strokeWidth = stroke
            valuePaint.color = arcColor
            canvas.drawArc(rect, -90f, 360f * fraction, false, valuePaint)
        }

        val cx = w / 2f
        val cy = ringTop + ringSize / 2f
        textPaint.color = centerTextColor
        textPaint.textSize = ringSize * 0.24f
        val ty = cy - (textPaint.descent() + textPaint.ascent()) / 2f
        canvas.drawText(centerText, cx, ty, textPaint)

        val labelBase = ringTop + ringSize + stroke * 1.1f
        if (label.isNotEmpty()) {
            labelPaint.color = context.getColor(R.color.ds_text_dim)
            labelPaint.textSize = w * 0.115f
            canvas.drawText(label, cx, labelBase, labelPaint)
        }
        if (subText.isNotEmpty()) {
            labelPaint.textSize = w * 0.10f
            canvas.drawText(subText, cx, labelBase + w * 0.16f, labelPaint)
        }
    }
}

/** Лінійний gauge: скруглена доріжка + заповнення (для тижня/двох тижнів). */
class BarGaugeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var value: Int = 0
        set(v) { field = v; invalidate() }

    var max: Int = 1
        set(v) { field = if (v <= 0) 1 else v; invalidate() }

    var fillColor: Int = 0xFF34D399.toInt()
        set(v) { field = v; invalidate() }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.ds_track) }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f
        canvas.drawRoundRect(0f, 0f, w, h, r, r, trackPaint)
        val fraction = (value.toFloat() / max.toFloat()).coerceIn(0f, 1f)
        if (fraction > 0f) {
            fillPaint.color = fillColor
            canvas.drawRoundRect(0f, 0f, (w * fraction).coerceAtLeast(h), h, r, r, fillPaint)
        }
    }
}
