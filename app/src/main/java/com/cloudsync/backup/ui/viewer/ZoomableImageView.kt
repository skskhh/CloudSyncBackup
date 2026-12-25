package com.cloudsync.backup.ui.viewer

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs

/** Pinch-to-zoom + edge-aware pan + double-tap-to-zoom ImageView that cooperates with ViewPager2. */
class ZoomableImageView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    private val displayRect = RectF()
    private val imgMatrix = Matrix()
    private val baseMatrix = Matrix()
    private var scaleFactor = 1f
    private val minScale = 1f
    private val maxScale = 6f
    private var lastTouchX = 0f
    private var lastTouchY = 0f

    private fun resetToFit() {
        val d = drawable ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat()
        val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0f || vh <= 0f || dw <= 0f || dh <= 0f) return
        val scale = minOf(vw / dw, vh / dh)
        val dx = (vw - dw * scale) / 2f
        val dy = (vh - dh * scale) / 2f
        baseMatrix.reset()
        baseMatrix.setScale(scale, scale)
        baseMatrix.postTranslate(dx, dy)
        imgMatrix.set(baseMatrix)
        imageMatrix = imgMatrix
        scaleFactor = 1f
    }

    private fun currentDisplayRect(): RectF? {
        val d = drawable ?: return null
        displayRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        imgMatrix.mapRect(displayRect)
        return displayRect
    }

    private fun clampBounds() {
        val rect = currentDisplayRect() ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        val deltaX = when {
            rect.width() <= vw -> (vw - rect.width()) / 2f - rect.left
            rect.left > 0f -> -rect.left
            rect.right < vw -> vw - rect.right
            else -> 0f
        }
        val deltaY = when {
            rect.height() <= vh -> (vh - rect.height()) / 2f - rect.top
            rect.top > 0f -> -rect.top
            rect.bottom < vh -> vh - rect.bottom
            else -> 0f
        }
        if (deltaX != 0f || deltaY != 0f) {
            imgMatrix.postTranslate(deltaX, deltaY)
        }
    }

    override fun setImageDrawable(drawable: android.graphics.drawable.Drawable?) {
        super.setImageDrawable(drawable)
        resetToFit()
    }

    override fun setImageBitmap(bm: android.graphics.Bitmap?) {
        super.setImageBitmap(bm)
        resetToFit()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        resetToFit()
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val prev = scaleFactor
            scaleFactor = (scaleFactor * detector.scaleFactor).coerceIn(minScale, maxScale)
            val factor = scaleFactor / prev
            imgMatrix.postScale(factor, factor, detector.focusX, detector.focusY)
            clampBounds()
            imageMatrix = imgMatrix
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (scaleFactor > minScale + 0.01f) {
                imgMatrix.set(baseMatrix)
                scaleFactor = 1f
            } else {
                imgMatrix.postScale(3f, 3f, e.x, e.y)
                scaleFactor = 3f
                clampBounds()
            }
            imageMatrix = imgMatrix
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaleFactor > minScale + 0.01f) {
                imgMatrix.postTranslate(-dx, -dy)
                clampBounds()
                imageMatrix = imgMatrix
            }
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount > 1) {
            // Multi-touch pinch must never be hijacked by an enclosing ViewPager2!
            parent?.requestDisallowInterceptTouchEvent(true)
        } else {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastTouchX = event.x
                    lastTouchY = event.y
                    parent?.requestDisallowInterceptTouchEvent(scaleFactor > minScale + 0.01f)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (scaleFactor > minScale + 0.01f) {
                        val dx = event.x - lastTouchX
                        val dy = event.y - lastTouchY
                        val rect = currentDisplayRect()
                        val atLeftEdge = rect != null && rect.left >= -1f && dx > 0f
                        val atRightEdge = rect != null && rect.right <= width + 1f && dx < 0f
                        val horizontalSwipeAtEdge = abs(dx) > abs(dy) && (atLeftEdge || atRightEdge)
                        parent?.requestDisallowInterceptTouchEvent(!horizontalSwipeAtEdge)
                    } else {
                        parent?.requestDisallowInterceptTouchEvent(false)
                    }
                    lastTouchX = event.x
                    lastTouchY = event.y
                }
            }
        }
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }
}
