package dev.mrwick.pdf

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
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
import android.widget.Button
import android.widget.CheckBox
import android.widget.RadioButton
import dev.mrwick.pdfium.Field
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.ui.R as Ui
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Where the words of a page are, and each line with its text, in points. Both are empty for a scan. */
class PageText(val words: List<RectF>, val lines: List<Pair<String, RectF>>)

/** One page with its marks and the boxes of its form. You can zoom, and tap, drag and resize a mark. */
class EditView(context: Context, attributes: AttributeSet) : ViewGroup(context, attributes) {
    interface Listener {
        /** Draws a part of the page, with [scale] dots for each point. Runs on [Pdfium.thread]. */
        fun picture(page: Page, part: RectF, scale: Float): Bitmap

        /** The boxes to fill in. Runs on [Pdfium.thread]. */
        fun fields(page: Page): List<Field>
        fun showFields()

        /** Runs on [Pdfium.thread]. */
        fun text(page: Page): PageText
        fun light(boxes: List<RectF>)

        /** The lines of text in the file that you can change. Runs on [Pdfium.thread]. */
        fun lines(page: Page): List<Pair<String, RectF>>

        /** A tap on one of the [lines]. */
        fun tapLine(place: Int, x: Float, y: Float)

        /** You drew a line. [points] hold an x and a y for each point. */
        fun draw(points: FloatArray)
        fun tapField(field: Field)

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
    private val markViews = ArrayList<MarkView>()
    private val fieldViews = ArrayList<FieldView>()
    var fields = listOf<Field>()
        private set

    /** The number of the box that you fill in now, or -1. It gets bigger and moves to the top, because the keyboard covers the rest. */
    var filling = -1
        set(new) {
            field = new
            place()
            if (zoom * near <= SHARP) sharp = null
            sharpen()
        }

    /** What the marker does, as in [Highlight]. */
    var style = Highlight.OVER

    /** The color of the marker while you highlight, or 0. */
    var marker = 0
        set(new) {
            val on = field == 0 && new != 0
            field = new
            if (on) loadText() else if (new == 0) showText(null)
        }

    /** You draw with it now, or null. It is as wide as on the page, in points. */
    var pen: Paint? = null
        set(new) {
            field = new
            showBoxes()
            showLines()
        }
    private val trail = ArrayList<Float>() // The line that you draw now, in points on the page.
    private val trailPath = Path()

    /** Null until we know it. */
    var text: PageText? = null
        private set
    private var light: Mark? = null // The highlight during a drag.
    private val lineViews = ArrayList<LineView>()

    /** The lines that you can change. Null until we know them. */
    var lines: List<Pair<String, RectF>>? = null
        private set

    private fun loadText() {
        showText(null)
        val page = page ?: return
        Pdfium.thread.execute {
            val new = if (this.page?.id == page.id) listener.text(page) else return@execute
            post {
                if (this.page?.id != page.id || marker == 0) return@post
                showText(new)
                listener.showFields()
            }
        }
    }

    private fun showText(new: PageText?) {
        text = new
        light = null
        showLines()
        showBoxes()
        place()
    }

    /** While you highlight, a screen reader finds the lines to highlight. If you do not draw, it finds the ones to change. */
    private fun showLines() {
        lineViews.forEach(::removeView)
        lineViews.clear()
        val new = if (marker != 0) text?.lines else if (pen == null) lines else null
        // Each view takes memory, and a page can have thousands of lines.
        if (context.getSystemService(AccessibilityManager::class.java).isEnabled) new?.forEachIndexed { i, (words, box) -> lineViews += LineView(words, box, i).also(::addView) }
        place()
    }

    /** A box to fill in does nothing while you highlight or draw. */
    private fun showBoxes() = fieldViews.forEach { it.visibility = if (marker == 0 && pen == null) VISIBLE else INVISIBLE }

    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val toView = Matrix()
    private val toPage = Matrix()
    private var scale = 1f // Dots on the screen for each point.
    private var zoom = 1f
    private var near = 1f // How much bigger the page is while you fill in a box.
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
        while (markViews.size < new.marks.size) MarkView(markViews.size).also { markViews += it; addView(it) }
        while (markViews.size > new.marks.size) removeView(markViews.removeAt(markViews.size - 1))
        if (old?.id != new.id || old.edits != new.edits) {
            lines = null
            linesOf = null
            showLines()
        }
        if (old?.id != new.id) {
            showFields(emptyList())
            if (marker != 0) loadText()
        }
        new.marks.forEachIndexed { i, mark ->
            markViews[i].contentDescription = when (mark.thing) {
                is Words -> mark.thing.text
                is Signature -> resources.getString(R.string.signature)
                is Picture -> resources.getString(R.string.photo)
                is Watermark -> resources.getString(R.string.watermark_says, mark.thing.text)
                is Highlight -> resources.getString(done[mark.thing.style])
                is Line -> resources.getString(R.string.drawing)
            }
        }
        place()
        if ((whole == null || old?.answers != new.answers || old.edits != new.edits) && width > 0) load()
    }

    private fun showFields(new: List<Field>) {
        if (new.map { it.index } != fields.map { it.index }) {
            fieldViews.forEach(::removeView)
            fieldViews.clear()
            new.forEach { fieldViews += FieldView(it).also(::addView) }
            showBoxes()
        }
        fields = new
        new.forEachIndexed { i, it -> fieldViews[i].show(it, i) }
        place()
    }

    /** The middle of the part of the page that you see. */
    fun middle() = pagePoint(width / 2f, height / 2f).let { (x, y) -> x.coerceIn(0f, size.width) to y.coerceIn(0f, size.height) }

    /** Moves a screen reader to a new mark. It first goes to a button when the card closes, so wait for that. */
    fun speak(place: Int) {
        if (!context.getSystemService(AccessibilityManager::class.java).isTouchExplorationEnabled) return
        postDelayed({ markViews.getOrNull(place)?.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }, 1000)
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
            zoom = if (width > 1.2f * height) ((width - 2 * edge) / wide / fit).coerceIn(1f, 2.5f) else 1f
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
        near = 1f
        // Only for now, so it is not a part of the zoom and the pan.
        fields.find { it.index == filling }?.let {
            val small = box(it)
            near = min(2.5f / zoom, (width - 2 * edge) / small.width()).coerceAtLeast(1f)
            toView.postScale(near, near)
            val box = box(it)
            val all = RectF(0f, 0f, size.width, size.height).also(toView::mapRect)
            // The text that says what to fill in is often on the left or above.
            val x = width / 2 - box.centerX()
            toView.postTranslate(
                if (all.width() <= width) width / 2 - all.centerX() else x.coerceIn(width - edge - all.right, edge - all.left),
                min(56 * density - box.top, edge - all.top),
            )
        }
        toView.invert(toPage)
        fields.forEachIndexed { i, it ->
            val box = box(it)
            fieldViews[i].layout(box.left.toInt(), box.top.toInt(), box.right.toInt() + 1, box.bottom.toInt() + 1)
        }
        for (view in lineViews) {
            val box = RectF(view.box).also(toView::mapRect)
            view.layout(box.left.toInt(), box.top.toInt(), box.right.toInt() + 1, box.bottom.toInt() + 1)
        }
        for (i in markViews.indices) {
            val box = box(mark(i))
            // A screen reader could not touch the things below it.
            if (mark(i).thing is Watermark) box.set(box.centerX(), box.centerY(), box.centerX(), box.centerY())
            // A finger needs some space, also if the text is small.
            val x = max(0f, 48 * density - box.width()) / 2
            val y = max(0f, 48 * density - box.height()) / 2
            markViews[i].layout((box.left - x).toInt(), (box.top - y).toInt(), (box.right + x).toInt(), (box.bottom + y).toInt())
        }
        invalidate()
    }

    private fun mark(place: Int) = moving.takeIf { place == selected } ?: page!!.marks[place]

    /** The line under the finger, or the nearest one if the finger just missed it: small text is hard to hit. */
    private fun findLine(x: Float, y: Float): Int {
        val lines = lines ?: return -1
        val far = { place: Int ->
            val box = RectF(lines[place].second).also(toView::mapRect)
            hypot(max(0f, max(box.left - x, x - box.right)), max(0f, max(box.top - y, y - box.bottom)))
        }
        return lines.indices.minByOrNull(far)?.takeIf { far(it) <= 8 * density } ?: -1
    }

    private fun box(mark: Mark) = RectF().also { toView.mapRect(it, mark.box) }
    private fun box(field: Field) = field.box.let { RectF(it.left * size.width, it.top * size.height, it.right * size.width, it.bottom * size.height) }.also(toView::mapRect)

    // The picture of the page

    @Volatile private var asked = 0 // Counts the parts that you wanted to see.

    private fun load() {
        // The old sharp part stays until the new one is there, or each answer would make the page flash.
        load(RectF(0f, 0f, size.width, size.height), scale / zoom, stale = { false }) { picture, _ ->
            whole = picture
            if (zoom * near <= SHARP) sharp = null
        }
        sharpen()
        val page = page ?: return
        Pdfium.thread.execute {
            val new = if (this.page?.id == page.id) listener.fields(page) else return@execute
            post {
                if (this.page?.id != page.id) return@post
                showFields(new)
                listener.showFields()
            }
            if (linesOf?.id != page.id || linesOf?.edits != page.edits) {
                val found = listener.lines(page)
                post {
                    if (this.page?.id != page.id || this.page?.edits != page.edits) return@post
                    linesOf = page
                    lines = found
                    showLines()
                    listener.showFields()
                }
            }
        }
    }

    @Volatile private var linesOf: Page? = null // The page of [lines].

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
        if (zoom * near > SHARP && part.intersect(0f, 0f, size.width, size.height)) {
            val number = ++asked
            load(part, scale * near, stale = { number != asked }) { picture, at ->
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
        brand.color = context.getColor(Ui.color.brand)
        brand.alpha = 40
        brand.style = Paint.Style.FILL
        for (it in fields) canvas.drawRect(it.box.left * size.width, it.box.top * size.height, it.box.right * size.width, it.box.bottom * size.height, brand)
        page.marks.indices.forEach { mark(it).draw(canvas) }
        light?.draw(canvas)
        pen?.takeIf { trail.isNotEmpty() }?.let {
            canvas.drawPath(trailPath, it)
            // The path ends in the middle of the last step. Go on to the finger.
            val last = trail.size - 2
            val before = maxOf(0, last - 2)
            canvas.drawLine((trail[before] + trail[last]) / 2, (trail[before + 1] + trail[last + 1]) / 2, trail[last] + 0.01f, trail[last + 1], it)
        }
        canvas.restore()
        brand.color = context.getColor(Ui.color.brand)
        brand.style = Paint.Style.STROKE
        fields.find { it.index == filling }?.let { canvas.drawRect(box(it).apply { inset(-2 * density, -2 * density) }, brand) }
        if (selected < 0) return
        brand.color = context.getColor(Ui.color.brand_text)
        val frame = frame()
        canvas.drawRect(frame, brand)
        if (mark(selected).thing.fixed) return
        brand.style = Paint.Style.FILL
        canvas.drawCircle(frame.right, frame.bottom, 9 * density, brand)
        canvas.drawCircle(frame.right, frame.bottom, 6 * density, paper)
        canvas.drawCircle(frame.right, frame.bottom, 4 * density, brand)
    }

    private fun frame() = box(mark(selected)).apply { inset(-6 * density, -6 * density) }

    // Touch

    private enum class Drag { NONE, PAGE, MOVE, SIZE, LIGHT, DRAW }

    private var drag = Drag.NONE
    private var touched = -1
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var started = false
    private var pinched = false
    private var fingersX = 0f // The middle of two fingers.
    private var fingersY = 0f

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
                forgetTrail()
                val (x, y) = pagePoint(event.x, event.y)
                drag = when {
                    pen != null && selected < 0 && x in 0f..size.width && y in 0f..size.height -> Drag.DRAW
                    onHandle(event.x, event.y) -> Drag.SIZE
                    marker != 0 && selected < 0 && canLight(event.x, event.y) -> Drag.LIGHT
                    touched >= 0 && !page!!.marks[touched].thing.fixed -> Drag.MOVE
                    else -> Drag.PAGE
                }
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                pinched = true
                moving = null
                light = null
                forgetTrail()
                fingersX = (event.getX(0) + event.getX(1)) / 2
                fingersY = (event.getY(0) + event.getY(1)) / 2
                drag = Drag.NONE
                place()
            }
            MotionEvent.ACTION_MOVE -> if (drag == Drag.DRAW) follow(event) else if (!pinched) {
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
            } else if (event.pointerCount == 2) {
                // One finger can be busy with the marker, so two fingers also move the page.
                val x = (event.getX(0) + event.getX(1)) / 2
                val y = (event.getY(0) + event.getY(1)) / 2
                panX += x - fingersX
                panY += y - fingersY
                fingersX = x
                fingersY = y
                place()
            }
            MotionEvent.ACTION_UP -> {
                if (drag == Drag.DRAW) follow(event) else if (started) drag(event.x, event.y) // Android can guess the points before this one.
                val new = moving
                val lit = light
                light = null
                when {
                    pinched -> Unit
                    drag == Drag.DRAW -> {
                        val points = trail.toFloatArray()
                        forgetTrail()
                        listener.draw(points)
                    }
                    new != null -> listener.change(selected, new)
                    lit != null -> listener.light(boxes(lit))
                    started -> Unit
                    drag == Drag.SIZE -> Unit
                    touched >= 0 -> listener.tapMark(touched)
                    drag == Drag.LIGHT -> lit(event.x, event.y)?.let(listener::light)
                    else -> {
                        val field = findField(event.x, event.y)
                        val (x, y) = pagePoint(event.x, event.y)
                        val line = if (marker != 0 || pen != null) -1 else findLine(event.x, event.y)
                        if (field != null) listener.tapField(field) else if (line >= 0) listener.tapLine(line, x, y) else listener.tapPage(x, y)
                    }
                }
                sharpen()
            }
            MotionEvent.ACTION_CANCEL -> {
                moving = null
                light = null
                forgetTrail()
                place()
            }
        }
        return true
    }

    private fun forgetTrail() {
        trail.clear()
        trailPath.rewind()
    }

    /** Adds the way of the finger since the last event to the line. */
    private fun follow(event: MotionEvent) {
        fun add(screenX: Float, screenY: Float) {
            val (x, y) = pagePoint(screenX, screenY)
            if (trail.isEmpty()) trailPath.moveTo(x, y) else {
                val oldX = trail[trail.size - 2]
                val oldY = trail[trail.size - 1]
                // More points than this make the line no better, only bigger.
                if (hypot(x - oldX, y - oldY) * scale < 1.5f * density) return
                trailPath.quadTo(oldX, oldY, (oldX + x) / 2, (oldY + y) / 2)
            }
            trail += x
            trail += y
        }
        if (trail.isEmpty()) add(downX, downY)
        for (i in 0 until event.historySize) add(event.getHistoricalX(i), event.getHistoricalY(i))
        add(event.x, event.y)
        invalidate()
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
            Drag.LIGHT -> light = lit(x, y)?.let { Highlight.on(it, marker, style) }
            Drag.NONE, Drag.DRAW -> return
        }
        lastX = x
        lastY = y
        place()
    }

    /** The marker works near text. On a scan, and to black out something, it works on the whole page. */
    private fun canLight(x: Float, y: Float): Boolean {
        val words = text?.words ?: return false
        val (pageX, pageY) = pagePoint(x, y)
        if (words.isEmpty() || style == Highlight.HIDES) return pageX in 0f..size.width && pageY in 0f..size.height
        return onText(words, x, y)
    }

    private fun onText(words: List<RectF>, x: Float, y: Float) = words.any { away(RectF(it).also(toView::mapRect), x, y) < 24 * density }

    /** What the marker covers between the start of the touch and this place: whole words, or a box on a scan or a photo. */
    private fun lit(x: Float, y: Float): List<RectF>? {
        val words = text?.words ?: return null
        val (fromX, fromY) = pagePoint(downX, downY)
        val (toX, toY) = pagePoint(x, y)
        if (words.isEmpty() || style == Highlight.HIDES && !onText(words, downX, downY)) {
            val box = RectF(min(fromX, toX), min(fromY, toY), max(fromX, toX), max(fromY, toY))
            return listOf(box).takeIf { box.intersect(0f, 0f, size.width, size.height) && min(box.width(), box.height()) >= 2 }
        }
        // A finger moves along a line, so a word on the same line wins from one that is above or below.
        // A small word wins from a big one, such as a watermark across the text.
        fun near(x: Float, y: Float) = words.indices.minByOrNull { i ->
            words[i].let { hypot(max(0f, max(it.left - x, x - it.right)), 5 * max(0f, max(it.top - y, y - it.bottom))) + it.height() / 2 }
        }!!
        val first = near(fromX, fromY)
        val last = near(toX, toY)
        return joined(words.subList(min(first, last), max(first, last) + 1))
    }

    private fun boxes(mark: Mark) = (mark.thing as Highlight).boxes.map { RectF(it).apply { offset(mark.box.left, mark.box.top) } }

    private fun away(box: RectF, x: Float, y: Float) = hypot(max(0f, max(box.left - x, x - box.right)), max(0f, max(box.top - y, y - box.bottom)))

    private fun onHandle(x: Float, y: Float): Boolean {
        if (selected < 0 || mark(selected).thing.fixed) return false
        val frame = frame()
        val away = hypot(x - frame.right, y - frame.bottom)
        // On a small mark, the handle must leave space to move it.
        return away < 12 * density || away < 28 * density && !frame.contains(x, y)
    }

    /** The mark at this place. The selected one wins, and then the one on top. */
    private fun find(x: Float, y: Float): Int {
        fun hit(place: Int): Boolean {
            val mark = page!!.marks[place]
            if (mark.thing is Watermark) return false // It covers the page, so each tap would hit it.
            if (mark.thing is Highlight) return boxes(mark).any { it.also(toView::mapRect).contains(x, y) }
            // You can circle a word and still tap inside the circle.
            if (mark.thing is Line && place != selected) return pagePoint(x, y).let { (x, y) -> mark.thing.away((x - mark.box.left) / mark.scale, (y - mark.box.top) / mark.scale) * mark.scale * scale } < 20 * density
            return markViews[place].run { x >= left && x < right && y >= top && y < bottom }
        }
        return if (selected >= 0 && hit(selected)) selected else (markViews.size - 1 downTo 0).firstOrNull(::hit) ?: -1
    }

    /** The box at this place or very near to it, because a box to tick is smaller than a finger. */
    private fun findField(x: Float, y: Float): Field? {
        if (marker != 0 || pen != null) return null
        return fields.minByOrNull { away(box(it), x, y) }?.takeIf { away(box(it), x, y) < 12 * density }
    }

    /** Draws nothing. It tells a screen reader what to fill in and what is there now. */
    private inner class FieldView(private var field: Field) : View(context) {
        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        }

        private val ticks get() = field.kind == Field.Kind.TICK || field.kind == Field.Kind.ONE_OF

        fun show(new: Field, place: Int) {
            field = new
            val name = new.label.ifEmpty { resources.getString(R.string.box_number, place + 1) }
            val value = if (new.secret) "" else if (new.options.isEmpty()) new.value else new.options.filter { it.on }.joinToString { it.text }.ifEmpty { new.value }
            contentDescription = when {
                ticks -> name
                new.kind == Field.Kind.SIGNATURE -> resources.getString(R.string.box_sign, name)
                value.isEmpty() -> resources.getString(R.string.box_empty, name)
                else -> resources.getString(R.string.box_value, name, value)
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.className = when (field.kind) {
                Field.Kind.TICK -> CheckBox::class.java
                Field.Kind.ONE_OF -> RadioButton::class.java
                else -> Button::class.java
            }.name
            info.isCheckable = ticks
            @Suppress("DEPRECATION") // The new call needs Android 16.
            info.isChecked = ticks && field.on
            info.isClickable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        }

        override fun performAccessibilityAction(action: Int, extras: Bundle?): Boolean {
            if (action != AccessibilityNodeInfo.ACTION_CLICK) return super.performAccessibilityAction(action, extras)
            listener.tapField(field)
            return true
        }
    }

    /** Draws nothing. Not everyone can drag over text, so a screen reader can highlight or change a line with a double tap. */
    private inner class LineView(words: String, val box: RectF, private val place: Int) : View(context) {
        init {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
            contentDescription = words
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isClickable = true
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, resources.getString(if (marker != 0) names[style] else R.string.change)))
        }

        override fun performAccessibilityAction(action: Int, extras: Bundle?): Boolean {
            if (action != AccessibilityNodeInfo.ACTION_CLICK) return super.performAccessibilityAction(action, extras)
            if (marker == 0) {
                listener.tapLine(place, box.left, box.bottom)
                return true
            }
            listener.light(listOf(box))
            @Suppress("DEPRECATION") // No text on the screen changes, so a live region has nothing to say.
            announceForAccessibility(resources.getString(done[style]))
            return true
        }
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
            for ((id, name) in actions) if (id == R.id.erase || page?.marks?.getOrNull(place)?.thing?.fixed == false) info.addAction(AccessibilityNodeInfo.AccessibilityAction(id, resources.getString(name)))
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
        val names = listOf(R.string.highlight, Ui.string.underline, R.string.strike, R.string.hide)
        val done = listOf(R.string.highlighted, R.string.underlined, R.string.struck, R.string.hidden)
        const val SHARP = 1.05f // From this zoom, a sharp part is worth it.
        val actions = listOf(
            R.id.move_up to R.string.move_up, R.id.move_down to R.string.move_down, R.id.move_left to R.string.move_left,
            R.id.move_right to R.string.move_right, R.id.bigger to R.string.bigger, R.id.smaller to R.string.smaller, R.id.erase to Ui.string.delete,
        )
    }
}

/** Keeps the middle on the page, so you cannot lose the mark. */
fun Mark.inside(page: SizeF) = copy(x = x.coerceIn(0f, page.width), y = y.coerceIn(0f, page.height))

/** [part] times as big, but never too small to see or much bigger than the page. */
fun Mark.resized(part: Float, page: SizeF): Mark {
    val least = min(scale, 4 / if (thing is Line) max(thing.width, thing.height) else min(thing.width, thing.height)) // A line can be very thin.
    val most = 1.5f * max(page.width, page.height) / max(thing.width, thing.height)
    return copy(scale = (scale * part).coerceIn(least, max(least, most)))
}
