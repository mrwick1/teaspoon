package dev.mrwick.passport

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import dev.mrwick.ui.R as Ui
import kotlin.math.min

/** The photo behind a frame that does not move. In the frame are a line for the chin and a band for the top of the hair, except for a signature. */
class FrameView(context: Context, attributes: AttributeSet?) : View(context, attributes) {
    private var photo: Bitmap? = null
    private lateinit var size: Size
    private lateinit var crop: Crop

    /** You moved the photo with your fingers. */
    var onMove: () -> Unit = {}

    /** You let go of the photo. */
    var onRest: () -> Unit = {}

    private val density = resources.displayMetrics.density
    private val frame = RectF()
    private val toView = Matrix()
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val shade = Paint().apply { color = 0x99000000.toInt() }
    private val brand = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(Ui.color.brand); strokeWidth = 2 * density }
    private val band = Paint().apply { color = context.getColor(Ui.color.brand); alpha = 70 }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = resources.getDimension(R.dimen.label)
    }
    private val chin = resources.getString(R.string.line_chin)
    private val hair = resources.getString(R.string.line_hair)

    fun show(photo: Bitmap, size: Size, crop: Crop) {
        this.photo = photo
        this.size = size
        this.crop = crop
        layOut()
        invalidate()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) = layOut()

    private fun layOut() {
        if (photo == null) return
        val edge = 16 * density
        val scale = min((width - 2 * edge) / size.width, (height - 2 * edge) / size.height)
        val across = size.width * scale
        val down = size.height * scale
        frame.set((width - across) / 2, (height - down) / 2, (width + across) / 2, (height + down) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        val photo = photo ?: return
        val scale = frame.width() / crop.width
        toView.setScale(scale, scale)
        toView.postTranslate(frame.left - crop.left * scale, frame.top - crop.top * scale)
        canvas.drawBitmap(photo, toView, image)
        canvas.save()
        canvas.clipOutRect(frame)
        canvas.drawPaint(shade)
        canvas.restore()

        fun row(part: Float) = frame.top + part * frame.height()
        val chinAt = size.top + size.aim
        val head = size.head // A signature has no head, so it has no lines.
        if (head != null) {
            canvas.drawRect(frame.left, row(chinAt - head.endInclusive), frame.right, row(chinAt - head.start), band)
            canvas.drawLine(frame.left, row(chinAt), frame.right, row(chinAt), brand)
        }
        brand.style = Paint.Style.STROKE
        canvas.drawRect(frame, brand)
        brand.style = Paint.Style.FILL
        if (head == null) return
        name(canvas, hair, row(chinAt - size.aim))
        name(canvas, chin, row(chinAt))
    }

    /** A small sign on the left end of a line. */
    private fun name(canvas: Canvas, text: String, middle: Float) {
        val high = label.descent() - label.ascent()
        val sign = RectF(frame.left, middle - high / 2 - 2 * density, frame.left + label.measureText(text) + 12 * density, middle + high / 2 + 2 * density)
        canvas.drawRect(sign, brand)
        canvas.drawText(text, sign.left + 6 * density, middle - (label.descent() + label.ascent()) / 2, label)
    }

    private var lastX = 0f
    private var lastY = 0f
    private var fingers = 0
    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            crop.zoom(1 / detector.scaleFactor, (detector.focusX - frame.left) / frame.width(), (detector.focusY - frame.top) / frame.height())
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility") // The buttons below the photo do the same.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (photo == null || !isEnabled) return false
        pinch.onTouchEvent(event)
        // The middle of all fingers that stay down moves the photo. If a finger comes or goes, the middle jumps, so start again there.
        val gone = if (event.actionMasked == MotionEvent.ACTION_POINTER_UP) event.actionIndex else -1
        val down = (0 until event.pointerCount).filter { it != gone }
        val x = down.map { event.getX(it) }.average().toFloat()
        val y = down.map { event.getY(it) }.average().toFloat()
        if (event.actionMasked == MotionEvent.ACTION_MOVE && down.size == fingers) {
            val scale = frame.width() / crop.width
            crop.move((lastX - x) / scale, (lastY - y) / scale)
            onMove()
            invalidate()
        }
        if (event.actionMasked == MotionEvent.ACTION_UP) onRest()
        lastX = x
        lastY = y
        fingers = down.size
        return true
    }
}
