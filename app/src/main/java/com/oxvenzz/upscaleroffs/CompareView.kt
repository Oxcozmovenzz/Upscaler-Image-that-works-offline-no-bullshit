package com.oxvenzz.upscaleroffs

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shows the photo with pinch zoom and drag. Three looks:
 *  - only [base] (the original photo),
 *  - [base] on the left and [result] on the right of a divider you can drag (before / after),
 *  - [base] with a square crop frame in the middle of the screen (move the photo under the frame).
 *
 * Everything is drawn in "photo pixels" (the pixels of [base]); the result is stretched over the same area.
 * It only draws what is already there, so it costs nothing while upscaling.
 */
class CompareView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    private var base: Bitmap? = null
    private var result: Bitmap? = null
    private var detail: Bitmap? = null // the full size result, only used to cut sharp patches when zoomed in
    private var frame = 0              // side of the crop frame in photo pixels, 0 = no frame

    private var scale = 1f             // screen pixels per photo pixel
    private var minScale = 1f
    private var tx = 0f                // screen position of the photo's top left corner
    private var ty = 0f
    private var split = 0.5f           // divider position as a fraction of the view width
    private var needFit = false

    private var patch: Bitmap? = null  // a sharp piece of the full size result for the part on screen
    private val patchSource = Rect()   // which pixels of [detail] the patch holds
    private var patchDetail: Bitmap? = null // what the patch was cut from, and at which zoom and position
    private var patchScale = 0f
    private var patchTx = 0f
    private var patchTy = 0f
    private val settle = Runnable { buildPatch() }

    private val photoPaint = Paint()
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; strokeWidth = dp(2f) }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#6C47FF") }
    private val handleRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(2f)
    }
    private val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; style = Paint.Style.STROKE; strokeWidth = dp(2.5f); strokeCap = Paint.Cap.ROUND
    }
    private val dimPaint = Paint().apply { color = Color.parseColor("#99000000") }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#00E5FF"); style = Paint.Style.STROKE; strokeWidth = dp(2f)
    }
    private val tagPaint = Paint().apply { color = Color.parseColor("#99000000") }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = dp(12f); textAlign = Paint.Align.CENTER
    }

    private val photoRect = RectF()
    private val tagRect = RectF()

    private val NONE = 0
    private val PAN = 1
    private val DIVIDER = 2
    private var drag = NONE
    private var lastX = 0f
    private var lastY = 0f
    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            removeCallbacks(settle)
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            // two fingers moving together also move the photo
            tx += detector.focusX - lastFocusX
            ty += detector.focusY - lastFocusY
            lastFocusX = detector.focusX
            lastFocusY = detector.focusY
            zoomAround(detector.focusX, detector.focusY, detector.scaleFactor)
            return true
        }
    })

    /**
     * What to show. The zoom and position are kept while [base] stays the same bitmap, so progress
     * updates do not reset them. A new [base] fits the whole photo on screen (and, with a frame,
     * moves the frame to [focus] when given).
     */
    fun setContent(base: Bitmap?, result: Bitmap?, detail: Bitmap?, frame: Int, focus: Rect?) {
        val newBase = base !== this.base
        val frameChanged = frame != this.frame
        this.base = base
        this.result = result
        if (this.detail !== detail) {
            this.detail = detail
            patch = null
        }
        this.frame = frame
        if (newBase) {
            patch = null
            split = 0.5f
            if (width > 0 && height > 0) {
                fit()
                if (focus != null && frame > 0) centerOn(focus.exactCenterX(), focus.exactCenterY())
            } else {
                needFit = true
            }
        } else if (frameChanged && width > 0 && height > 0) {
            // the frame has to fit on screen, so zoom out if the photo is zoomed in too far
            if (frame > 0 && scale > maxScale()) zoomAround(width / 2f, height / 2f, maxScale() / scale)
            clampPan()
        }
        removeCallbacks(settle)
        postDelayed(settle, 60)
        invalidate()
    }

    /** The photo area under the crop frame (in photo pixels), or null when there is no frame. */
    fun frameRect(): Rect? {
        val b = base ?: return null
        if (frame <= 0 || width == 0 || scale <= 0f) return null
        val x = ((width / 2f - tx) / scale - frame / 2f).roundToInt().coerceIn(0, max(0, b.width - frame))
        val y = ((height / 2f - ty) / scale - frame / 2f).roundToInt().coerceIn(0, max(0, b.height - frame))
        return Rect(x, y, x + frame, y + frame)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (base != null && w > 0 && h > 0) {
            fit()
            needFit = false
        }
    }

    private fun fit() {
        val b = base ?: return
        if (width == 0 || height == 0) return
        minScale = min(width / b.width.toFloat(), height / b.height.toFloat())
        scale = minScale
        tx = (width - b.width * scale) / 2f
        ty = (height - b.height * scale) / 2f
    }

    private fun centerOn(px: Float, py: Float) {
        tx = width / 2f - px * scale
        ty = height / 2f - py * scale
        clampPan()
    }

    private fun maxScale(): Float {
        var top = max(minScale * 4f, 12f)
        if (frame > 0) top = min(top, 0.9f * min(width, height) / frame) // the frame must stay on screen
        return max(top, minScale)
    }

    private fun zoomAround(fx: Float, fy: Float, factor: Float) {
        val next = (scale * factor).coerceIn(minScale, maxScale())
        val ratio = next / scale
        tx = fx - (fx - tx) * ratio
        ty = fy - (fy - ty) * ratio
        scale = next
        clampPan()
        invalidate()
    }

    private fun between(value: Float, low: Float, high: Float) =
        if (low > high) (low + high) / 2f else value.coerceIn(low, high)

    private fun clampPan() {
        val b = base ?: return
        if (frame > 0) {
            // the middle of the screen must stay where the whole frame is inside the photo
            val cx = width / 2f
            val cy = height / 2f
            tx = between(tx, cx - (b.width - frame / 2f) * scale, cx - (frame / 2f) * scale)
            ty = between(ty, cy - (b.height - frame / 2f) * scale, cy - (frame / 2f) * scale)
        } else {
            val cw = b.width * scale
            val ch = b.height * scale
            tx = if (cw <= width) (width - cw) / 2f else between(tx, width - cw, 0f)
            ty = if (ch <= height) (height - ch) / 2f else between(ty, height - ch, 0f)
        }
    }

    /** When zoomed in further than the screen preview can show, cut a sharp piece from the full size result. */
    private fun buildPatch() {
        val d = detail
        val b = base
        val r = result
        if (patch != null && patchDetail === d && patchScale == scale && patchTx == tx && patchTy == ty) return
        patch = null
        if (d == null || b == null || r == null || d.isRecycled || width == 0 || scale <= 0f) {
            invalidate()
            return
        }
        val factor = d.width.toFloat() / b.width            // 4
        val screenPerDetail = scale / factor                // screen pixels per pixel of the full result
        val previewPerDetail = r.width.toFloat() / d.width  // preview pixels per pixel of the full result
        if (screenPerDetail <= previewPerDetail * 1.05f) {  // the preview is already as sharp as the screen
            invalidate()
            return
        }
        val left = max(0f, -tx / scale)
        val top = max(0f, -ty / scale)
        val right = min(b.width.toFloat(), (width - tx) / scale)
        val bottom = min(b.height.toFloat(), (height - ty) / scale)
        val x0 = floor(left * factor).toInt().coerceIn(0, d.width - 1)
        val y0 = floor(top * factor).toInt().coerceIn(0, d.height - 1)
        val x1 = ceil(right * factor).toInt().coerceIn(x0 + 1, d.width)
        val y1 = ceil(bottom * factor).toInt().coerceIn(y0 + 1, d.height)
        if (x1 - x0 > MAX_PATCH || y1 - y0 > MAX_PATCH) {
            invalidate()
            return
        }
        try {
            patch = Bitmap.createBitmap(d, x0, y0, x1 - x0, y1 - y0)
            patchSource.set(x0, y0, x1, y1)
            patchDetail = d
            patchScale = scale
            patchTx = tx
            patchTy = ty
        } catch (e: Throwable) {
            patch = null
        }
        invalidate()
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(settle)
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        val b = base ?: return
        val r = result
        val w = width.toFloat()
        val h = height.toFloat()
        val splitX = if (r != null) split * w else w
        photoRect.set(0f, 0f, b.width.toFloat(), b.height.toFloat())

        // left side: the original (sharp pixels when zoomed in, smooth when shrunk)
        if (splitX > 0f) {
            canvas.save()
            canvas.clipRect(0f, 0f, splitX, h)
            canvas.translate(tx, ty)
            canvas.scale(scale, scale)
            photoPaint.isFilterBitmap = scale < 1f
            canvas.drawBitmap(b, null, photoRect, photoPaint)
            canvas.restore()
        }

        // right side: the upscaled result
        if (r != null && splitX < w) {
            canvas.save()
            canvas.clipRect(splitX, 0f, w, h)
            canvas.translate(tx, ty)
            canvas.scale(scale, scale)
            photoPaint.isFilterBitmap = true
            canvas.drawBitmap(r, null, photoRect, photoPaint)
            val p = patch
            val d = detail
            if (p != null && d != null && !p.isRecycled) {
                val f = d.width.toFloat() / b.width
                tagRect.set(patchSource.left / f, patchSource.top / f, patchSource.right / f, patchSource.bottom / f)
                canvas.drawBitmap(p, null, tagRect, photoPaint)
            }
            canvas.restore()
        }

        if (r != null) drawDivider(canvas, splitX, w, h)
        if (frame > 0 && r == null) drawFrame(canvas, w, h)
    }

    private fun drawDivider(canvas: Canvas, x: Float, w: Float, h: Float) {
        canvas.drawLine(x, 0f, x, h, linePaint)
        val cy = h / 2f
        val radius = dp(20f)
        canvas.drawCircle(x, cy, radius, handlePaint)
        canvas.drawCircle(x, cy, radius, handleRing)
        val a = dp(5f)
        val gap = dp(4f)
        // left arrow and right arrow
        canvas.drawLine(x - gap, cy - a, x - gap - a, cy, arrowPaint)
        canvas.drawLine(x - gap - a, cy, x - gap, cy + a, arrowPaint)
        canvas.drawLine(x + gap, cy - a, x + gap + a, cy, arrowPaint)
        canvas.drawLine(x + gap + a, cy, x + gap, cy + a, arrowPaint)
        // labels, only where there is room for them
        val pad = dp(10f)
        val tagWidth = dp(84f)
        if (x > tagWidth + pad * 2) tag(canvas, pad, "Original")
        if (w - x > tagWidth + pad * 2) tag(canvas, w - pad - tagWidth, "Upscaled")
    }

    private fun tag(canvas: Canvas, left: Float, text: String) {
        val tagHeight = dp(26f)
        tagRect.set(left, dp(10f), left + dp(84f), dp(10f) + tagHeight)
        canvas.drawRoundRect(tagRect, dp(13f), dp(13f), tagPaint)
        canvas.drawText(text, tagRect.centerX(), tagRect.centerY() + textPaint.textSize / 3f, textPaint)
    }

    private fun drawFrame(canvas: Canvas, w: Float, h: Float) {
        val side = frame * scale
        val left = w / 2f - side / 2f
        val top = h / 2f - side / 2f
        val right = left + side
        val bottom = top + side
        canvas.drawRect(0f, 0f, w, top, dimPaint)
        canvas.drawRect(0f, bottom, w, h, dimPaint)
        canvas.drawRect(0f, top, left, bottom, dimPaint)
        canvas.drawRect(right, top, w, bottom, dimPaint)
        canvas.drawRect(left, top, right, bottom, framePaint)
        val text = "$frame x $frame"
        val y = if (top > dp(30f)) top - dp(8f) else bottom + dp(20f)
        canvas.drawText(text, w / 2f, y, textPaint)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (base == null) return false
        scaleDetector.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                removeCallbacks(settle)
                drag = if (result != null && abs(e.x - split * width) <= dp(40f)) DIVIDER else PAN
                lastX = e.x
                lastY = e.y
            }
            MotionEvent.ACTION_POINTER_DOWN -> drag = NONE
            MotionEvent.ACTION_POINTER_UP -> {
                val keep = if (e.actionIndex == 0) 1 else 0
                if (keep < e.pointerCount) {
                    lastX = e.getX(keep)
                    lastY = e.getY(keep)
                }
                drag = PAN
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount == 1 && !scaleDetector.isInProgress) {
                    val dx = e.x - lastX
                    val dy = e.y - lastY
                    lastX = e.x
                    lastY = e.y
                    if (drag == DIVIDER) {
                        if (width > 0) split = (split + dx / width).coerceIn(0f, 1f)
                        invalidate()
                    } else if (drag == PAN) {
                        tx += dx
                        ty += dy
                        clampPan()
                        invalidate()
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drag = NONE
                removeCallbacks(settle)
                postDelayed(settle, 150)
            }
        }
        return true
    }

    private companion object {
        const val MAX_PATCH = 3072 // largest piece (in pixels) cut from the full size result
    }
}
