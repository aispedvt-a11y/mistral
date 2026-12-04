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

    private val paint = Paint()
    private val clipPath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val r = 8f * resources.displayMetrics.density
        clipPath.reset()
        clipPath.addRoundRect(RectF(0f, 0f, w, h), r, r, Path.Direction.CW)
        canvas.clipPath(clipPath)
        val tl = timeline ?: run {
            paint.color = 0xFF232E3A.toInt()
            canvas.drawRect(0f, 0f, w, h, paint)
            return
        }
        paint.color = 0xFF232E3A.toInt()
        canvas.drawRect(0f, 0f, w, h, paint)

        var m = 0
        while (m < 1440) {
            val t = tl[m]
            var end = m
            while (end < 1440 && tl[end] == t) end++
            if (t >= 0) {
                paint.color = when (t) {
                    3 -> 0xFF34D399.toInt() // водіння
                    2 -> 0xFFFB923C.toInt() // робота
                    1 -> 0xFF8FA1B0.toInt() // доступний
                    else -> 0xFF60A5FA.toInt() // відпочинок
                }
                val x0 = m * w / 1440f
                val x1 = end * w / 1440f
                canvas.drawRect(x0, 0f, x1, h, paint)
            }
            m = end
        }
    }
}
