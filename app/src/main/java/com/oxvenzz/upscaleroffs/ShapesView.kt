package com.oxvenzz.upscaleroffs

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.util.AttributeSet
import android.view.View
import kotlin.math.*

class ShapesView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * resources.displayMetrics.density
    }
    private val path = Path()
    private val colors = listOf("#7C4DFF", "#00E5FF", "#FF4081", "#69F0AE", "#FFD740")
        .map { Color.parseColor(it) }
    private val spots = listOf(0.2f to 0.15f, 0.8f to 0.25f, 0.45f to 0.45f, 0.15f to 0.7f, 0.8f to 0.65f)

    private fun polygon(a: Double, sides: Int): Double {
        val slice = 2 * PI / sides
        return cos(PI / sides) / cos((a % slice) - PI / sides)
    }

    private fun radius(shape: Int, a: Double): Double = when (shape) {
        0 -> 1.0                // circle
        1 -> polygon(a, 3)      // triangle
        2 -> polygon(a, 4)      // square
        3 -> polygon(a, 6)      // hexagon
        else -> 0.5 + 0.5 * abs(((a / (2 * PI / 5)) % 1.0) * 2 - 1) // star
    }

    override fun onDraw(canvas: Canvas) {
        val t = SystemClock.uptimeMillis() / 1000.0
        val size = min(width, height) * 0.16
        spots.forEachIndexed { i, (sx, sy) ->
            val phase = t / 3.0 + i // 3 seconds per shape
            val from = (floor(phase).toLong() % 5).toInt()
            val f = phase - floor(phase)
            val mix = f * f * (3 - 2 * f)
            val spin = t * 0.2 * (if (i % 2 == 0) 1 else -1)
            val cx = width * sx + sin(t * 0.3 + i) * size * 0.3
            val cy = height * sy + cos(t * 0.25 + i) * size * 0.3
            path.reset()
            for (k in 0 until 180) {
                val a = 2 * PI * k / 180
                val r = size * (radius(from, a) * (1 - mix) + radius((from + 1) % 5, a) * mix)
                val x = (cx + r * cos(a + spin)).toFloat()
                val y = (cy + r * sin(a + spin)).toFloat()
                if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            paint.color = colors[i]
            paint.alpha = 120
            canvas.drawPath(path, paint)
        }
        postInvalidateOnAnimation()
    }
}
