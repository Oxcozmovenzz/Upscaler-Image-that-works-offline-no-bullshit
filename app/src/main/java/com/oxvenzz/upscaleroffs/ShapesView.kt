package com.oxvenzz.upscaleroffs

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.*
import kotlin.random.Random

class ShapesView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private class Spark(val x: Float, val y: Float, val angle: Float, val color: Int, val born: Long)

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val sparks = mutableListOf<Spark>()
    private val colors = listOf("#7C4DFF", "#00E5FF", "#FF4081", "#69F0AE", "#FFD740")
        .map { Color.parseColor(it) }
    private val spots = listOf(0.2f to 0.15f, 0.8f to 0.25f, 0.45f to 0.45f, 0.15f to 0.7f, 0.8f to 0.65f)
    private val cx = FloatArray(5)
    private val cy = FloatArray(5)
    private val hit = LongArray(5) { -10000L }
    private var paused = false

    /** Stops the animation (saves battery and speed while upscaling). */
    fun setPaused(value: Boolean) {
        if (paused == value) return
        paused = value
        if (value) sparks.clear()
        invalidate()
    }

    private fun burst(x: Float, y: Float, color: Int, now: Long) {
        repeat(14) { sparks.add(Spark(x, y, Random.nextFloat() * 6.283f, color, now)) }
    }

    /** Called when a button is pressed: every shape reacts. */
    fun celebrate() {
        val now = SystemClock.uptimeMillis()
        for (i in 0 until 5) { hit[i] = now; burst(cx[i], cy[i], colors[i], now) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN || paused) return true
        val now = SystemClock.uptimeMillis()
        val size = min(width, height) * 0.16f
        val i = (0 until 5).lastOrNull { hypot(event.x - cx[it], event.y - cy[it]) < size * 1.3f }
        if (i != null) hit[i] = now
        burst(event.x, event.y, if (i != null) colors[i] else Color.WHITE, now)
        return true
    }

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
        val now = SystemClock.uptimeMillis()
        val t = now / 1000.0
        val base = min(width, height) * 0.16
        spots.forEachIndexed { i, (sx, sy) ->
            val age = (now - hit[i]) / 900f
            val active = age < 1f
            val pop = if (active) 1f + 0.5f * sin(age * 3.1416f) else 1f
            val size = base * pop
            val phase = t / 3.0 + i // 3 seconds per shape
            val from = (floor(phase).toLong() % 5).toInt()
            val f = phase - floor(phase)
            val mix = f * f * (3 - 2 * f)
            val spin = t * 0.2 * (if (i % 2 == 0) 1 else -1) + (if (active) 6.283 * age * age * (3 - 2 * age) else 0.0)
            cx[i] = (width * sx + sin(t * 0.3 + i) * base * 0.3).toFloat()
            cy[i] = (height * sy + cos(t * 0.25 + i) * base * 0.3).toFloat()
            path.reset()
            for (k in 0 until 180) {
                val a = 2 * PI * k / 180
                val r = size * (radius(from, a) * (1 - mix) + radius((from + 1) % 5, a) * mix)
                val x = (cx[i] + r * cos(a + spin)).toFloat()
                val y = (cy[i] + r * sin(a + spin)).toFloat()
                if (k == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            path.close()
            paint.color = colors[i]
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 3f * density
            paint.alpha = if (active) 255 else 120
            canvas.drawPath(path, paint)
        }

        sparks.removeAll { now - it.born > 700 }
        paint.style = Paint.Style.FILL
        for (s in sparks) {
            val age = (now - s.born) / 700f
            val dist = age * 70f * density
            paint.color = s.color
            paint.alpha = ((1 - age) * 255).toInt()
            canvas.drawCircle(s.x + cos(s.angle) * dist, s.y + sin(s.angle) * dist,
                3f * density * (1 - age), paint)
        }
        if (!paused) postInvalidateOnAnimation()
    }
}
