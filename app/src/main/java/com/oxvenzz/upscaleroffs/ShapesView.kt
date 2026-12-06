package com.oxvenzz.upscaleroffs

import android.content.Context
import android.graphics.*
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.*
import kotlin.random.Random

private fun shape(vararg p: Float) = Path().apply {
    moveTo(p[0], p[1])
    for (i in 2 until p.size step 2) lineTo(p[i], p[i + 1])
    close()
}

private val JET = shape(1f,0f, .55f,-.1f, .2f,-.1f, -.35f,-.7f, -.5f,-.7f, -.3f,-.1f, -.65f,-.1f,
    -.85f,-.4f, -.97f,-.4f, -.9f,0f, -.97f,.4f, -.85f,.4f, -.65f,.1f, -.3f,.1f, -.5f,.7f,
    -.35f,.7f, .2f,.1f, .55f,.1f)

private val HELI = shape(.9f,.05f, .7f,-.22f, .35f,-.3f, .12f,-.3f, .12f,-.45f, .02f,-.45f,
    .02f,-.3f, -.1f,-.28f, -.25f,-.1f, -.8f,-.1f, -.9f,-.35f, -1f,-.35f, -.98f,.05f, -.25f,.08f,
    -.05f,.28f, .1f,.3f, .05f,.42f, -.15f,.42f, -.15f,.48f, .65f,.48f, .65f,.42f, .45f,.42f,
    .4f,.3f, .65f,.27f)

private val BOAT = shape(1f,0f, .75f,.3f, -.85f,.3f, -.95f,0f, -.6f,0f, -.6f,-.12f, -.38f,-.12f,
    -.38f,-.3f, -.1f,-.3f, -.1f,-.62f, -.04f,-.62f, -.04f,-.3f, .18f,-.3f, .18f,-.12f, .38f,-.12f,
    .4f,-.2f, .72f,-.2f, .72f,-.15f, .52f,-.13f, .52f,0f)

private val DINO = shape(.95f,-.55f, .95f,-.35f, .62f,-.32f, .85f,-.22f, .8f,-.14f, .45f,-.18f,
    .34f,0f, .55f,.08f, .55f,.2f, .47f,.2f, .45f,.14f, .26f,.14f, .16f,.34f, .22f,.7f, .38f,.74f,
    .38f,.82f, .08f,.82f, 0f,.46f, -.14f,.5f, -.16f,.72f, -.02f,.76f, -.02f,.84f, -.3f,.84f,
    -.32f,.42f, -.52f,.26f, -1f,.02f, -.55f,.06f, -.18f,-.14f, .18f,-.28f, .36f,-.66f,
    .55f,-.76f, .82f,-.72f)

class ShapesView(context: Context, attrs: AttributeSet?) : View(context, attrs) {
    private class Item(val path: Path?, val x: Double, val y: Double, val speed: Double,
                       val size: Float, val color: Int) {
        var px = 0f
        var py = 0f
        var hit = -10000L
    }
    private class Spark(val x: Float, val y: Float, val angle: Float, val color: Int, val born: Long)

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val morph = Path()
    private val sparks = mutableListOf<Spark>()

    private fun c(hex: String) = Color.parseColor(hex)

    private val items = listOf(
        Item(null, .2, .22, 0.0, .13f, c("#7C4DFF")),
        Item(null, .82, .45, 0.0, .11f, c("#FF4081")),
        Item(null, .3, .62, 0.0, .09f, c("#FFD740")),
        Item(JET, .1, .09, .09, .14f, c("#00E5FF")),
        Item(JET, .8, .33, -.06, .10f, c("#B388FF")),
        Item(HELI, .6, .19, .025, .15f, c("#69F0AE")),
        Item(DINO, .5, .5, -.018, .17f, c("#FFAB40")),
        Item(BOAT, .3, .93, .012, .19f, c("#40C4FF"))
    )

    private fun burst(x: Float, y: Float, color: Int, now: Long) {
        repeat(14) { sparks.add(Spark(x, y, Random.nextFloat() * 6.283f, color, now)) }
    }

    /** Called when a button is pressed: every object reacts. */
    fun celebrate() {
        val now = SystemClock.uptimeMillis()
        items.forEach { it.hit = now; burst(it.px, it.py, it.color, now) }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_DOWN) return true
        val now = SystemClock.uptimeMillis()
        val target = items.lastOrNull {
            hypot(event.x - it.px, event.y - it.py) < it.size * width * 1.1f
        }
        if (target != null) target.hit = now
        burst(event.x, event.y, target?.color ?: Color.WHITE, now)
        return true
    }

    private fun polygon(a: Double, sides: Int): Double {
        val slice = 2 * PI / sides
        return cos(PI / sides) / cos((a % slice) - PI / sides)
    }

    private fun radius(kind: Int, a: Double): Double = when (kind) {
        0 -> 1.0
        1 -> polygon(a, 3)
        2 -> polygon(a, 4)
        3 -> polygon(a, 6)
        else -> 0.5 + 0.5 * abs(((a / (2 * PI / 5)) % 1.0) * 2 - 1)
    }

    private fun buildMorph(t: Double, offset: Int) {
        val phase = t / 3.0 + offset
        val from = (floor(phase).toLong() % 5).toInt()
        val f = phase - floor(phase)
        val mix = f * f * (3 - 2 * f)
        morph.reset()
        for (k in 0 until 180) {
            val a = 2 * PI * k / 180
            val r = radius(from, a) * (1 - mix) + radius((from + 1) % 5, a) * mix
            val x = (r * cos(a)).toFloat()
            val y = (r * sin(a)).toFloat()
            if (k == 0) morph.moveTo(x, y) else morph.lineTo(x, y)
        }
        morph.close()
    }

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val t = now / 1000.0
        items.forEachIndexed { i, item ->
            val size = item.size * width
            item.px = ((item.x + 0.2 + t * item.speed).mod(1.4) - 0.2).toFloat() * width
            item.py = (item.y * height + sin(t * 1.3 + i) * size * 0.15).toFloat()
            val age = (now - item.hit) / 900f
            val active = age < 1f
            val pop = if (active) 1f + 0.5f * sin(age * 3.1416f) else 1f

            canvas.save()
            canvas.translate(item.px, item.py)
            if (active) canvas.rotate(360f * age * age * (3 - 2 * age))
            val flip = if (item.speed < 0) -1f else 1f
            canvas.scale(size * pop * flip, size * pop)

            val path = item.path ?: morph.also { buildMorph(t, i) }
            paint.color = item.color
            paint.style = Paint.Style.FILL
            paint.alpha = if (active) 150 else 45
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f * density / (size * pop)
            paint.alpha = if (active) 255 else 160
            canvas.drawPath(path, paint)
            if (item.path === HELI) { // spinning rotor
                val blade = abs(cos(t * 18)).toFloat() * 0.9f + 0.1f
                canvas.drawLine(0.07f - blade, -0.47f, 0.07f + blade, -0.47f, paint)
            }
            canvas.restore()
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
        postInvalidateOnAnimation()
    }
}
