package dev.mrwick.magnifier

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.os.Bundle
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction

/**
 * Lies on the live picture, and takes the touches for it. It draws the frozen picture when there is one. You zoom
 * with two fingers, and you move the frozen picture with one.
 */
class PictureView(context: Context, attributes: AttributeSet?) : View(context, attributes) {
    /** Two fingers ask for this much more zoom. */
    var onZoom: (Float) -> Unit = {}
    var onTap: () -> Unit = {}

    /** The frozen picture. */
    var photo: Bitmap? = null
        private set
    private var degrees = 0
    private var x = 0.5f // The place of the photo in the middle of the screen, as it stands on the screen.
    private var y = 0.5f

    var zoom = 1f
        set(value) {
            field = value
            move(0f, 0f)
        }

    /** The colors for the photo. */
    var paint: Paint? = null
        set(value) {
            field = value
            invalidate()
        }

    private val plain = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()

    /** Shows [photo], turned by [degrees] to the right, or the live picture if it is null. */
    fun freeze(photo: Bitmap?, degrees: Int = 0) {
        this.photo = photo
        this.degrees = degrees
        x = 0.5f
        y = 0.5f
        move(0f, 0f)
    }

    private val sideways get() = degrees % 180 != 0
    private fun across() = photo!!.let { if (sideways) it.height else it.width }
    private fun down() = photo!!.let { if (sideways) it.width else it.height }
    private fun scale() = maxOf(width.toFloat() / across(), height.toFloat() / down()) * zoom

    /** Moves the photo by this many dots of the screen. The photo always fills the screen. */
    private fun move(byX: Float, byY: Float) {
        invalidate()
        if (photo == null || width == 0 || height == 0) return
        val wide = across() * scale()
        val high = down() * scale()
        val left = (width / wide / 2).coerceAtMost(0.5f)
        val top = (height / high / 2).coerceAtMost(0.5f)
        x = (x - byX / wide).coerceIn(left, 1 - left)
        y = (y - byY / high).coerceIn(top, 1 - top)
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) = move(0f, 0f)

    override fun onDraw(canvas: Canvas) {
        val photo = photo ?: return
        val scale = scale()
        matrix.setTranslate(-photo.width / 2f, -photo.height / 2f)
        matrix.postRotate(degrees.toFloat())
        matrix.postScale(scale, scale)
        matrix.postTranslate(width / 2f + (0.5f - x) * across() * scale, height / 2f + (0.5f - y) * down() * scale)
        canvas.drawBitmap(photo, matrix, paint ?: plain)
    }

    // Touch

    private val fingers = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            onZoom(detector.scaleFactor)
            return true
        }
    })

    private val finger = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent) = performClick()
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float): Boolean {
            move(-distanceX, -distanceY)
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility") // A tap calls performClick.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        fingers.onTouchEvent(event)
        return finger.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    // A screen reader

    private val ways = listOf(
        Triple(R.id.look_left, R.string.move_left, 0.5f to 0f),
        Triple(R.id.look_right, R.string.move_right, -0.5f to 0f),
        Triple(R.id.look_up, R.string.move_up, 0f to 0.5f),
        Triple(R.id.look_down, R.string.move_down, 0f to -0.5f),
    )

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        if (photo != null) ways.forEach { info.addAction(AccessibilityAction(it.first, resources.getString(it.second))) }
        else if (isClickable) info.addAction(AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, resources.getString(R.string.focus)))
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val way = ways.find { it.first == action } ?: return super.performAccessibilityAction(action, arguments)
        move(way.third.first * width, way.third.second * height)
        return true
    }
}
