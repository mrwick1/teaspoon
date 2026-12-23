package dev.mrwick.pdftools

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.util.AttributeSet
import android.util.SizeF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.ui.R as Ui
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** One page with its marks. You can zoom, and tap, drag and resize a mark. */
class EditView(context: Context, attributes: AttributeSet) : ViewGroup(context, attributes) {
    interface Listener {
        /** Draws a part of the page, with [scale] dots for each point. Runs on [Pdfium.thread]. */
        fun picture(page: Page, part: RectF, scale: Float): Bitmap

        /** A tap that is not on a mark. It can be next to the page. */
        fun tapPage(x: Float, y: Float)
        fun tapMark(place: Int)
        fun change(place: Int, new: Mark)
        fun act(place: Int, action: Int): Boolean
    }

    lateinit var listener: Listener
    @Volatile private var page: Page? = null
    private var size = SizeF(1f, 1f)
    private var selected = -1
    private var moving: Mark? = null // The selected mark during a drag.

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val toView = Matrix()
    private val toPage = Matrix()
    private var scale = 1f // Dots on the screen for each point.
    private var zoom = 1f
    private var fresh = true // You did not zoom yet.
    private var panX = 0f
    private var panY = 0f

    private var whole: Bitmap? = null
    private var sharp: Bitmap? = null // The part that you see, after a zoom.
    private var sharpPart = RectF()
    private val paper = Paint().apply { color = Color.WHITE }
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val brand = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 2 * density }

    init {
        setWillNotDraw(false)
    }

    fun show(new: Page, size: SizeF, selected: Int) {
        val old = page
        page = new
        this.size = size
        this.selected = selected
        moving = null
        if (old?.id != new.id || old.turns != new.turns) {
            whole = null
            sharp = null
            fresh = true
        }
        while (childCount < new.marks.size) addView(MarkView(childCount))
        while (childCount > new.marks.size) removeViewAt(childCount - 1)
        new.marks.forEachIndexed { i, mark ->
            getChildAt(i).contentDescription = (mark.thing as? Words)?.text ?: resources.getString(R.string.signature)
        }
        place()
        if (whole == null && width > 0) load()
    }

    /** The middle of the part of the page that you see. */
    fun middle() = pagePoint(width / 2f, height / 2f).let { (x, y) -> x.coerceIn(0f, size.width) to y.coerceIn(0f, size.height) }

    /** Moves a screen reader to a new mark. It first goes to a button when the card closes, so wait for that. */
    fun speak(place: Int) {
        if (!context.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) return
        postDelayed({ getChildAt(place)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 1000)
    }

    private fun pagePoint(x: Float, y: Float) = floatArrayOf(x, y).also(toPage::mapPoints).let { it[0] to it[1] }

    // Where things are

    override fun onMeasure(widthSpec: Int, heightSpec: Int) = setMeasuredDimension(MeasureSpec.getSize(widthSpec), MeasureSpec.getSize(heightSpec))

    private var oldWidth = 0

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (right - left != oldWidth) fresh = true // You turned the phone.
        oldWidth = right - left
        place()
        if (changed && page != null) load()
    }

    private fun place() {
        val page = page ?: return
        if (width == 0) return
        val sideways = page.turns % 2 == 1
        val wide = if (sideways) size.height else size.width
        val high = if (sideways) size.width else size.height
        val edge = 16 * density
        val fit = min((width - 2 * edge) / wide, (height - 2 * edge) / high)
        if (fresh) {
            // On a phone on its side, the whole page would be too small to use. Start at its top.
            zoom = if (width > height) ((width - 2 * edge) / wide / fit).coerceIn(1f, 2.5f) else 1f
            panX = 0f
            panY = high * fit * zoom
            fresh = false
        }
        scale = fit * zoom
        // A page that is smaller than the screen stays in the middle.
        val spareX = max(0f, (wide * scale - width) / 2 + edge)
        val spareY = max(0f, (high * scale - height) / 2 + edge)
        panX = if (wide * scale <= width) 0f else panX.coerceIn(-spareX, spareX)
        panY = if (high * scale <= height) 0f else panY.coerceIn(-spareY, spareY)
        toView.setTranslate(-size.width / 2, -size.height / 2)
        toView.postRotate(90f * page.turns)
        toView.postScale(scale, scale)
        toView.postTranslate(width / 2f + panX, height / 2f + panY)
        toView.invert(toPage)
        for (i in 0 until childCount) {
            val box = box(mark(i))
            // A finger needs some space, also if the text is small.
            val x = max(0f, 48 * density - box.width()) / 2
            val y = max(0f, 48 * density - box.height()) / 2
            getChildAt(i).layout((box.left - x).toInt(), (box.top - y).toInt(), (box.right + x).toInt(), (box.bottom + y).toInt())
        }
        invalidate()
    }

    private fun mark(place: Int) = moving.takeIf { place == selected } ?: page!!.marks[place]

    private fun box(mark: Mark) = RectF().also { toView.mapRect(it, mark.box) }

    // The picture of the page

    @Volatile private var asked = 0 // Counts the parts that you wanted to see.

    private fun load() {
        sharp = null
        load(RectF(0f, 0f, size.width, size.height), scale / zoom, stale = { false }) { picture, _ -> whole = picture }
        if (zoom > 1) sharpen()
    }

    /** Skips the work if it is [stale] when its turn comes. */
    private fun load(part: RectF, scale: Float, stale: () -> Boolean, done: (Bitmap, RectF) -> Unit) {
        val page = page ?: return
        Pdfium.thread.execute {
            if (stale() || this.page?.id != page.id) return@execute
            val picture = listener.picture(page, part, scale)
            // The size in whole dots, so that nothing gets stretched.
            part.right = part.left + picture.width / scale
            part.bottom = part.top + picture.height / scale
            post {
                if (this.page?.id == page.id) done(picture, part)
                invalidate()
            }
        }
    }

    private val sharpenNow = Runnable {
        val part = RectF(0f, 0f, width.toFloat(), height.toFloat()).also(toPage::mapRect)
        if (zoom > 1.05f && part.intersect(0f, 0f, size.width, size.height)) {
            val number = ++asked
            load(part, scale, stale = { number != asked }) { picture, at ->
                sharp = picture
                sharpPart = at
            }
        }
    }

    private fun sharpen() {
        removeCallbacks(sharpenNow)
        postDelayed(sharpenNow, 100)
    }

    override fun onDraw(canvas: Canvas) {
        val page = page ?: return
        val all = RectF(0f, 0f, size.width, size.height)
        canvas.save()
        canvas.concat(toView)
        canvas.drawRect(all, paper)
        whole?.let { canvas.drawBitmap(it, null, all, smooth) }
        sharp?.let { canvas.drawBitmap(it, null, sharpPart, smooth) }
        canvas.clipRect(all)
        page.marks.indices.forEach { mark(it).draw(canvas) }
        canvas.restore()
        if (selected < 0) return
        brand.color = context.getColor(Ui.color.brand_text)
        brand.style = Paint.Style.STROKE
        val frame = frame()
        canvas.drawRect(frame, brand)
        brand.style = Paint.Style.FILL
        canvas.drawCircle(frame.right, frame.bottom, 9 * density, brand)
        canvas.drawCircle(frame.right, frame.bottom, 6 * density, paper)
        canvas.drawCircle(frame.right, frame.bottom, 4 * density, brand)
    }

    private fun frame() = box(mark(selected)).apply { inset(-6 * density, -6 * density) }

    // Touch

    private enum class Drag { NONE, PAGE, MOVE, SIZE }

    private var drag = Drag.NONE
    private var touched = -1
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var started = false
    private var pinched = false

    private val pinch = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val new = (zoom * detector.scaleFactor).coerceIn(1f, 6f)
            // The point between the fingers stays there.
            val x = detector.focusX - width / 2f
            val y = detector.focusY - height / 2f
            panX = x - (x - panX) * new / zoom
            panY = y - (y - panY) * new / zoom
            zoom = new
            place()
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    override fun onInterceptTouchEvent(event: MotionEvent) = true

    @SuppressLint("ClickableViewAccessibility") // A screen reader clicks the marks, and "Text" and "Sign" put a mark in the middle.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        page ?: return false
        pinch.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                started = false
                pinched = false
                downX = event.x
                downY = event.y
                touched = find(event.x, event.y)
                drag = if (onHandle(event.x, event.y)) Drag.SIZE else if (touched >= 0) Drag.MOVE else Drag.PAGE
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                pinched = true
                moving = null
                drag = Drag.NONE
                place()
            }
            MotionEvent.ACTION_MOVE -> if (!pinched) {
                if (!started && hypot(event.x - downX, event.y - downY) > slop) {
                    started = true
                    lastX = downX
                    lastY = downY
                    if (drag == Drag.MOVE && touched != selected) {
                        listener.tapMark(touched)
                        selected = touched
                    }
                }
                if (started) drag(event.x, event.y)
            }
            MotionEvent.ACTION_UP -> {
                if (started) drag(event.x, event.y) // Android can guess the points before this one.
                val new = moving
                when {
                    pinched -> Unit
                    new != null -> listener.change(selected, new)
                    started -> Unit
                    drag == Drag.SIZE -> Unit
                    touched >= 0 -> listener.tapMark(touched)
                    else -> pagePoint(event.x, event.y).let { (x, y) -> listener.tapPage(x, y) }
                }
                sharpen()
            }
            MotionEvent.ACTION_CANCEL -> {
                moving = null
                place()
            }
        }
        return true
    }

    private fun drag(x: Float, y: Float) {
        when (drag) {
            Drag.PAGE -> {
                panX += x - lastX
                panY += y - lastY
            }
            Drag.MOVE -> {
                val step = floatArrayOf(x - downX, y - downY).also(toPage::mapVectors)
                moving = page!!.marks[selected].let { it.copy(x = it.x + step[0], y = it.y + step[1]) }.inside(size)
            }
            Drag.SIZE -> {
                // The top left corner on the screen stays where it is.
                val old = page!!.marks[selected]
                val box = box(old)
                val part = hypot(x - box.left, y - box.top) / hypot(downX - box.left, downY - box.top)
                val new = old.resized(part, size)
                val (cornerX, cornerY) = pagePoint(box.left, box.top)
                val real = new.scale / old.scale
                moving = new.copy(x = cornerX + (old.x - cornerX) * real, y = cornerY + (old.y - cornerY) * real).inside(size)
            }
            Drag.NONE -> return
        }
        lastX = x
        lastY = y
        place()
    }

    private fun onHandle(x: Float, y: Float): Boolean {
        if (selected < 0) return false
        val frame = frame()
        val away = hypot(x - frame.right, y - frame.bottom)
        // On a small mark, the handle must leave space to move it.
        return away < 12 * density || away < 28 * density && !frame.contains(x, y)
    }

    /** The mark at this place. The selected one wins, and then the one on top. */
    private fun find(x: Float, y: Float): Int {
        fun hit(place: Int) = getChildAt(place).run { x >= left && x < right && y >= top && y < bottom }
        return if (selected >= 0 && hit(selected)) selected else (childCount - 1 downTo 0).firstOrNull(::hit) ?: -1
    }

    /** Draws nothing. It tells a screen reader where a mark is, what it says and what you can do with it. */
    private inner class MarkView(private val place: Int) : View(context) {
        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isClickable = true
            info.isSelected = place == selected
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            for ((id, name) in actions) info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, resources.getString(name)))
        }

        override fun performAccessibilityAction(action: Int, extras: Bundle?) = when {
            action == AccessibilityNodeInfo.ACTION_CLICK -> {
                listener.tapMark(place)
                true
            }
            actions.any { it.first == action } -> listener.act(place, action)
            else -> super.performAccessibilityAction(action, extras)
        }
    }

    private companion object {
        val actions = listOf(
            R.id.move_up to R.string.move_up, R.id.move_down to R.string.move_down, R.id.move_left to R.string.move_left,
            R.id.move_right to R.string.move_right, R.id.bigger to R.string.bigger, R.id.smaller to R.string.smaller, R.id.erase to R.string.delete,
        )
    }
}

/** Keeps the middle on the page, so you cannot lose the mark. */
fun Mark.inside(page: SizeF) = copy(x = x.coerceIn(0f, page.width), y = y.coerceIn(0f, page.height))

/** [part] times as big, but never too small to see or much bigger than the page. */
fun Mark.resized(part: Float, page: SizeF): Mark {
    val least = 4 / min(thing.width, thing.height)
    val most = 1.5f * max(page.width, page.height) / max(thing.width, thing.height)
    return copy(scale = (scale * part).coerceIn(least, max(least, most)))
}
