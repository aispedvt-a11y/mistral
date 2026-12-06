package com.mistral.tacho

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * Смуга активності 24 год (хронологія доби) з даних картки:
 * зелений — водіння, помаранчевий — робота, сірий — доступний, синій — відпочинок.
 * Знизу — шкала годин 00 06 12 18 24.
 *
 * Конструктор (Context, AttributeSet) обов'язковий: View інфлюється з XML,
 * без нього LayoutInflater падає при відкритті екрана.
 */
class ActivityStripView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var timeline: IntArray? = null
        set(v) {
            field = v
            invalidate()
        }

    private val paint = Paint()
    private val clipPath = Path()
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.ds_text_dim)
        textAlign = Paint.Align.CENTER
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 8f * resources.displayMetrics.density
        val scaleH = if (h > 30f * resources.displayMetrics.density) 11f * resources.displayMetrics.density else 0f
        val barH = h - scaleH
        textPaint.textSize = 9f * resources.displayMetrics.density

        clipPath.reset()
        clipPath.addRoundRect(RectF(0f, 0f, w, barH), r, r, Path.Direction.CW)
        canvas.save()
        canvas.clipPath(clipPath)
        paint.color = context.getColor(R.color.ds_track)
        canvas.drawRect(0f, 0f, w, barH, paint)
        val tl = timeline
        if (tl != null) {
            var m = 0
            while (m < 1440) {
                val t = tl[m]
                var end = m
                while (end < 1440 && tl[end] == t) end++
                if (t >= 0) {
                    paint.color = when (t) {
                        3 -> context.getColor(R.color.ds_legend_drive) // водіння
                        2 -> context.getColor(R.color.ds_legend_work) // робота
                        1 -> context.getColor(R.color.ds_legend_avail) // доступний
                        else -> context.getColor(R.color.ds_legend_rest) // відпочинок
                    }
                    val x0 = m * w / 1440f
                    val x1 = end * w / 1440f
                    canvas.drawRect(x0, 0f, x1, barH, paint)
                }
                m = end
            }
        }
        canvas.restore()

        for (hour in intArrayOf(0, 6, 12, 18)) {
            val x = hour * w / 1440f
            val label = String.format("%02d", hour)
            val tx = if (hour == 0) textPaint.textSize * 0.6f else x
            canvas.drawText(label, tx, barH + scaleH - 1f, textPaint)
        }
        if (scaleH > 0f) {
            canvas.drawText("24", w - textPaint.textSize * 0.6f, barH + scaleH - 1f, textPaint)
        }
    }
}
