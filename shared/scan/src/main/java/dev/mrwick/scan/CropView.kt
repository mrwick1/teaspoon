package dev.mrwick.scan

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import dev.mrwick.photos.WHOLE
import dev.mrwick.photos.matrix
import dev.mrwick.photos.turned
import dev.mrwick.ui.R as Ui
import kotlin.math.min
import kotlin.math.roundToInt

private val names = listOf(R.string.scan_corner_1, R.string.scan_corner_2, R.string.scan_corner_3, R.string.scan_corner_4)

/** A photo with a handle on each corner of the paper. A tap selects a corner, and [nudge] moves the selected one. */
class CropView(context: Context, attributes: AttributeSet?) : FrameLayout(context, attributes) {
    var photo: Bitmap? = null
        set(value) {
            field = value
            place()
        }

    /** The name of the corner that you selected. */
    var onSelect: (Int) -> Unit = {}

    /** The new corners, after you let go. */
    var onMove: (FloatArray) -> Unit = {}

    private var corners = WHOLE
    private var turns = 0
    private var selected = 0 // The place in [corners].
    private var dragging = false
    private val toView = Matrix() // From 0..1 across the photo to this view.
    private val toPhoto = Matrix()

    private val density = resources.displayMetrics.density
    private val brand = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(Ui.color.brand); strokeWidth = 2 * density }
    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val shade = Paint().apply { color = 0x80000000.toInt() }
    private val image = Paint(Paint.FILTER_BITMAP_FLAG)
    private val path = Path()

    private val handles = List(4) { Handle(it) }

    init {
        setWillNotDraw(false)
        val size = (56 * density).toInt()
        handles.forEach { addView(it, LayoutParams(size, size)) }
    }

    fun show(page: ScanPage) {
        corners = page.corners.clone()
        turns = page.turns
        image.colorFilter = if (page.blackAndWhite) ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) }) else null
        place()
        select(selected)
    }

    private fun select(corner: Int) {
        selected = corner
        onSelect(names[(corner + turns) % 4])
        handles.forEachIndexed { i, it -> it.isSelected = i == corner }
        invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (changed) place()
    }

    private fun point(corner: Int) = floatArrayOf(corners[corner * 2], corners[corner * 2 + 1]).also(toView::mapPoints)

    /** Finds the size of the photo on the screen, and puts the handles on the corners. */
    private fun place() {
        val photo = photo ?: return
        val edge = 24 * density // A handle on the edge of the photo stays inside this view.
        val wide = (if (turns % 2 == 0) photo.width else photo.height).toFloat()
        val high = (if (turns % 2 == 0) photo.height else photo.width).toFloat()
        val scale = min((width - 2 * edge) / wide, (height - 2 * edge) / high)
        if (scale <= 0) return
        toView.set(matrix(WHOLE, turned(turns, wide * scale, high * scale)))
        toView.postTranslate((width - wide * scale) / 2, (height - high * scale) / 2)
        toView.invert(toPhoto)
        for ((i, handle) in handles.withIndex()) {
            val (x, y) = point(i)
            handle.x = x - handle.layoutParams.width / 2
            handle.y = y - handle.layoutParams.height / 2
            // As you see it, so after the turns.
            val (across, down) = FloatArray(2).also { matrix(WHOLE, turned(turns, 100f, 100f)).mapPoints(it, floatArrayOf(corners[i * 2], corners[i * 2 + 1])) }
                .map { it.roundToInt() }
            handle.contentDescription = resources.getString(R.string.scan_corner_place, resources.getString(names[(i + turns) % 4]), across, down)
        }
        invalidate()
    }

    /** Moves a corner by some dots on the screen. It stays in the photo, and the shape stays one that a paper can have. */
    private fun move(corner: Int, x: Float, y: Float): Boolean {
        val to = point(corner)
        to[0] += x
        to[1] += y
        toPhoto.mapPoints(to)
        val new = corners.clone()
        new[corner * 2] = to[0].coerceIn(0f, 1f)
        new[corner * 2 + 1] = to[1].coerceIn(0f, 1f)
        if (new.contentEquals(corners) || !isPaper(new)) return false
        corners = new
        place()
        return true
    }

    /** Moves the selected corner by 1 percent of the photo on the screen. */
    fun nudge(x: Int, y: Int) {
        val step = floatArrayOf(0f, 0f, 1f, 1f).also(toView::mapPoints)
        val moved = move(selected, x * kotlin.math.abs(step[2] - step[0]) / 100, y * kotlin.math.abs(step[3] - step[1]) / 100)
        if (moved) onMove(corners)
        announceForAccessibility(handles[selected].contentDescription)
    }

    override fun onDraw(canvas: Canvas) {
        val photo = photo ?: return
        val draw = Matrix().apply { setScale(1f / photo.width, 1f / photo.height); postConcat(toView) }
        canvas.drawBitmap(photo, draw, image)
        path.rewind()
        for (i in 0..3) point(i).let { (x, y) -> if (i == 0) path.moveTo(x, y) else path.lineTo(x, y) }
        path.close()
        canvas.save()
        canvas.clipOutPath(path)
        canvas.concat(toView)
        canvas.drawRect(0f, 0f, 1f, 1f, shade)
        canvas.restore()
        brand.style = Paint.Style.STROKE
        canvas.drawPath(path, brand)
        brand.style = Paint.Style.FILL
        for (i in 0..3) {
            val (x, y) = point(i)
            canvas.drawCircle(x, y, (if (i == selected) 14 else 10) * density, white)
            canvas.drawCircle(x, y, (if (i == selected) 11 else 7) * density, brand)
        }
        if (dragging) drawLens(canvas, photo, draw)
    }

    /** Your finger covers the corner, so a round lens at the top shows what is below it. */
    private fun drawLens(canvas: Canvas, photo: Bitmap, draw: Matrix) {
        val (x, y) = point(selected)
        val size = 52 * density
        val middle = if (x < width / 2) width - size - 8 * density else size + 8 * density
        path.rewind()
        path.addCircle(middle, size + 8 * density, size, Path.Direction.CW)
        canvas.drawCircle(middle, size + 8 * density, size + 2 * density, white)
        canvas.save()
        canvas.clipPath(path)
        canvas.drawColor(Color.BLACK)
        canvas.translate(middle - x * 2.5f, size + 8 * density - y * 2.5f)
        canvas.scale(2.5f, 2.5f)
        canvas.drawBitmap(photo, draw, image)
        canvas.restore()
        canvas.drawLine(middle - 10 * density, size + 8 * density, middle + 10 * density, size + 8 * density, brand)
        canvas.drawLine(middle, size - 2 * density, middle, size + 18 * density, brand)
    }

    /** The part of a corner that you touch. [CropView] draws it. */
    private inner class Handle(private val corner: Int) : View(context) {
        private var lastX = 0f
        private var lastY = 0f

        init {
            isFocusable = true
            setOnClickListener { select(corner) }
        }

        @SuppressLint("ClickableViewAccessibility") // A tap also selects, and the arrow buttons move the corner.
        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent.requestDisallowInterceptTouchEvent(true)
                    dragging = true
                    select(corner)
                }
                MotionEvent.ACTION_MOVE -> move(corner, event.rawX - lastX, event.rawY - lastY)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dragging = false
                    this@CropView.invalidate()
                    onMove(corners)
                }
            }
            lastX = event.rawX
            lastY = event.rawY
            return true
        }
    }
}

/** True if each corner turns to the right and the shape is not almost flat. */
fun isPaper(corners: FloatArray) = (0..3).all {
    fun x(i: Int) = corners[i % 4 * 2]
    fun y(i: Int) = corners[i % 4 * 2 + 1]
    (x(it + 1) - x(it)) * (y(it + 2) - y(it + 1)) - (y(it + 1) - y(it)) * (x(it + 2) - x(it + 1)) > 0.002f
}
