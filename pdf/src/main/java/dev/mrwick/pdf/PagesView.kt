package dev.mrwick.pdf

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider
import android.view.animation.DecelerateInterpolator
import android.widget.EdgeEffect
import android.widget.OverScroller
import dev.mrwick.pdfium.Link
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.links
import dev.mrwick.ui.R as Ui
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val MAX_ZOOM = 8.0
private const val TAP_ZOOM = 2.5
private const val MAX_PAGE_PIXELS = 8_000_000.0 // 32 MB. A very long page would not fit in memory.

// Turns the lightness around and leaves the hue. White becomes #1A1A1A and black becomes #E6E6E6.
private val DARK = floatArrayOf(
    0.46f, -1.14f, -0.12f, 0f, 230f,
    -0.34f, -0.34f, -0.12f, 0f, 230f,
    -0.34f, -1.14f, 0.68f, 0f, 230f,
    0f, 0f, 0f, 1f, 0f,
)

/**
 * Shows the pages of [doc] in one column, fitted to the width at zoom 1. Owns [doc].
 *
 * Each page near the screen has one bitmap at zoom 1. When that is too coarse, one more bitmap the
 * size of the screen holds the sharp picture of what is visible.
 */
@SuppressLint("ViewConstructor")
class PagesView(context: Context, val doc: Long, private val sizes: FloatArray, private var start: Float) :
    View(context) {

    val count = sizes.size / 2
    private val density = resources.displayMetrics.density
    private val gap = 8 * density

    // Where things are. Pixels at zoom 1 in [tops], pixels at the current zoom in x and y.
    private val tops = DoubleArray(count + 1)
    var zoom = 1.0
        private set
    private var x = 0.0
    private var y = 0.0

    private class Sharp(val bitmap: Bitmap, var x: Double = 0.0, var y: Double = 0.0, var zoom: Double = 0.0)

    private val bitmaps = HashMap<Int, Bitmap>()
    private val photos = HashMap<Int, List<RectF>>() // Only for dark pages. See [photos].
    private val parts = HashMap<Int, RectF>() // The pages without their white edges, for [cut].
    private val links = HashMap<Int, List<Link>>() // PDFium looks for them once the pages on the screen are ready.
    private var sharp: Sharp? = null
    private var spare: Sharp? = null
    private var drawing = false // True while the PDFium thread works for this view.
    private var drawingPage = -1 // The page in work, or -1 for the sharp picture.
    private var stopped = false // True if nobody needs the piece in work. It is not complete then.
    @Volatile
    var closed = false
        private set

    /** Empty space above the first page, for the bar. */
    private val topSpace = resources.getDimension(Ui.dimen.bar).toDouble()

    /** Runs when you tap the page. */
    var onTap = {}

    /** Runs when you scroll down to read on. */
    var onReadOn = {}

    /** Runs when you tap a link. */
    var onLink: (Link) -> Unit = {}

    /** Runs when a screen reader asks for the links in a part of a page. */
    var onLinks: (List<Link>) -> Unit = {}

    /** Runs when you tap the page number. */
    var onNumber = {}

    /** Runs once, after the first page is on the screen. */
    var onFirstPage = {}

    /** The text that you selected. */
    val selection by lazy { Selection(this) }

    /** The matches to mark. */
    var finder: Finder? = null

    /** The paragraph that you hear now, and its page. */
    var reading: Pair<Int, Paragraph>? = null
        set(value) {
            field = value
            invalidate()
        }

    /** Shows white paper as black. The colors keep their hue, and photos do not change. */
    var dark = false
        set(value) {
            field = value
            val filter = if (value) ColorMatrixColorFilter(DARK) else null
            smooth.colorFilter = filter
            white.colorFilter = filter
            invalidate()
        }

    /** Hides the white edges of the pages, so the text gets bigger. */
    var cut = false
        set(value) {
            if (field == value) return
            field = value
            keepPages(IntRange.EMPTY)
            if (width > 0) keepPlace { zoom = 1.0; x = 0.0 }
        }

    private fun part(page: Int) = if (cut) parts[page] ?: WHOLE_PAGE else WHOLE_PAGE

    private val white = Paint().apply { color = Color.WHITE }
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val real = Paint(Paint.FILTER_BITMAP_FLAG) // For photos on dark pages.
    private val pillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(android.R.color.white)
        textSize = 14 * density * resources.configuration.fontScale
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }

    private val scroller = OverScroller(context)
    private var zoomAnimation: ValueAnimator? = null
    private val topEdge = EdgeEffect(context)
    private val bottomEdge = EdgeEffect(context)

    private val pill = RectF()
    private var pillAlpha = 0f
    private var pillGrab = Float.NaN // Finger position inside the pill during a drag.
    private var pillFade: ValueAnimator? = null
    private val hidePill = Runnable {
        pillFade = ValueAnimator.ofFloat(1f, 0f).setDuration(200).apply {
            addUpdateListener { pillAlpha = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    init {
        setBackgroundColor(context.getColor(Ui.color.background))
        isFocusable = true
        isClickable = true
        accessibilityLiveRegion = ACCESSIBILITY_LIVE_REGION_POLITE
    }

    /** The page at the top of the screen, plus how far down that page the screen starts. */
    var position: Float
        get() {
            if (width == 0) return start
            return if (y < 0) 0f else placeAt(y)
        }
        private set(value) {
            val page = value.toInt().coerceIn(0, count - 1)
            y = if (value == 0f) -topSpace else (tops[page] + down(page, value - page) * (tops[page + 1] - tops[page])) * zoom
        }

    private fun placeAt(contentY: Double): Float {
        val page = pageAt(contentY)
        val down = ((contentY / zoom - tops[page]) / (tops[page + 1] - tops[page])).toFloat().coerceIn(0f, 0.999f)
        return page + part(page).run { top + down * height() }.coerceAtMost(0.999f)
    }

    /** How far down the part of a page that you see a place is. [place] goes from 0 to 1 down the whole page. */
    private fun down(page: Int, place: Float) = part(page).run { (place - top) / height() }.coerceIn(0f, 0.999f)

    /** Makes the pages as long as they are after a [change], and keeps what is below the bar where it is. */
    private fun keepPlace(change: () -> Unit) {
        val below = y + topSpace
        val place = placeAt(below)
        val old = y
        change()
        layPages()
        val page = place.toInt()
        if (y > -topSpace) y = (tops[page] + down(page, place - page) * (tops[page + 1] - tops[page])) * zoom - topSpace
        changes++
        spare = sharp ?: spare
        sharp = null
        moved += y - old
        moveTo(x, y)
    }

    private fun layPages() {
        for (page in 0 until count) tops[page + 1] = tops[page] + pageHeight(page) + gap
    }

    private var changes = 0 // How many times [keepPlace] ran.
    private var moved = 0.0 // How far [keepPlace] moved the pages since the start of this fling.

    fun close() {
        closed = true
        selection.clear()
        keepPages(IntRange.EMPTY)
        // A few broken pages never finish and cannot be stopped. They would block every other PDF.
        val stuck = Runnable { Process.killProcess(Process.myPid()) }
        val main = Handler(Looper.getMainLooper())
        if (drawing) {
            stopDrawing()
            main.postDelayed(stuck, 10_000)
        }
        Pdfium.thread.execute {
            main.removeCallbacks(stuck)
            Pdfium.close(doc)
        }
    }

    private fun stopDrawing() {
        stopped = true
        Pdfium.stop(doc, true)
    }

    // Layout

    private fun pageHeight(page: Int): Double {
        val ratio = sizes[page * 2 + 1].toDouble() / sizes[page * 2]
        val part = part(page)
        return maxOf(1.0, width * (if (ratio.isFinite() && ratio > 0) ratio else 1.4) * part.height() / part.width())
    }

    override fun onSizeChanged(w: Int, h: Int, oldW: Int, oldH: Int) {
        if (w == 0 || count == 0) return
        val keep = if (oldW == 0) start else keptPosition
        if (w != oldW) keepPages(IntRange.EMPTY)
        sharp = null
        spare = null
        layPages()
        if (oldW != 0) x = x / oldW * w
        position = keep
        moveTo(x, y)
    }

    // The position from before a rotation. onSizeChanged runs after width has changed.
    private var keptPosition = start

    private val maxX get() = width * (zoom - 1)
    private val contentHeight get() = (tops[count] - gap) * zoom
    private val maxY get() = contentHeight - height
    private val scrolls get() = maxY > -topSpace

    private fun moveTo(newX: Double, newY: Double) {
        // Whole pixels keep the text sharp.
        x = round(newX.coerceIn(0.0, maxX))
        // A short document goes to the middle, but never under the bar.
        y = round(if (scrolls) newY.coerceIn(-topSpace, maxY) else min(maxY / 2, -topSpace))
        keptPosition = position
        selection.moved()
        val description = resources.getString(R.string.page, currentPage() + 1, count)
        if (description != contentDescription) contentDescription = description
        if (touchReader.isTouchExplorationEnabled) {
            removeCallbacks(tellMoved)
            postDelayed(tellMoved, 100)
        }
        invalidate()
    }

    private fun zoomTo(target: Double, focusX: Float, focusY: Float) {
        val next = target.coerceIn(1.0, MAX_ZOOM)
        val change = next / zoom
        zoom = next
        moveTo((x + focusX) * change - focusX, (y + focusY) * change - focusY)
    }

    private fun pageAt(contentY: Double): Int {
        val found = tops.binarySearch(contentY / zoom)
        return (if (found >= 0) found else -found - 2).coerceIn(0, count - 1)
    }

    /** A small picture of [currentPage], or null if it is not drawn yet. */
    fun preview(maxWidth: Int, maxHeight: Int): Bitmap? {
        var page = bitmaps[currentPage()] ?: return null
        // One big step would skip most of the pixels, and thin text would disappear.
        while (page.width >= 2 * maxWidth && page.height >= 2) {
            page = Bitmap.createScaledBitmap(page, page.width / 2, page.height / 2, true)
        }
        val fullHeight = page.height.toFloat() * maxWidth / page.width
        val picture = Bitmap.createBitmap(maxWidth, fullHeight.roundToInt().coerceIn(1, maxHeight), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(page, null, RectF(0f, 0f, maxWidth.toFloat(), fullHeight), Paint(Paint.FILTER_BITMAP_FLAG))
        return picture
    }

    /**
     * Goes to a place in the document: the number of a page, plus how far down that page. With [below], it ends up just
     * below the bar, or else at the top of the screen, as [position] says it.
     */
    fun goTo(place: Float, below: Boolean = true) {
        stopMotion()
        position = place
        moveTo(x, if (below) y - topSpace - gap else y)
        showPill()
    }

    fun currentPage() = pageAt(y + height / 2.0)

    /** Where [page] goes for a screen at [x], [y], in whole pixels. */
    private fun placePart(page: Int, x: Double, y: Double, zoom: Double, out: Rect) {
        val top = (tops[page] * zoom - y).roundToInt()
        out.set((-x).roundToInt(), top, (width * zoom - x).roundToInt(), top + (pageHeight(page) * zoom).roundToInt())
    }

    /** The same for the whole page, with the white edges that you do not see. */
    private fun place(page: Int, x: Double, y: Double, zoom: Double, out: Rect) {
        placePart(page, x, y, zoom, out)
        val part = part(page)
        if (part === WHOLE_PAGE) return
        val wide = out.width() / part.width()
        val high = out.height() / part.height()
        val left = (out.left - part.left * wide).roundToInt()
        val top = (out.top - part.top * high).roundToInt()
        out.set(left, top, left + wide.roundToInt(), top + high.roundToInt())
    }

    // Drawing

    private val spot = Rect()
    private val sharpSpot = RectF()
    private val photoSpot = Rect()

    override fun onDraw(canvas: Canvas) {
        if (count == 0 || closed) return
        for (page in pageAt(y)..pageAt(y + height)) {
            placePart(page, x, y, zoom, spot)
            val bitmap = bitmaps[page]
            if (bitmap == null) canvas.drawRect(spot, white) else drawPicture(canvas, bitmap, RectF(spot))
        }
        sharp?.let {
            val scale = zoom / it.zoom
            val left = (it.x * scale - x).toFloat()
            val top = (it.y * scale - y).toFloat()
            sharpSpot.set(left, top, left + (it.bitmap.width * scale).toFloat(), top + (it.bitmap.height * scale).toFloat())
            drawPicture(canvas, it.bitmap, sharpSpot)
        }
        drawMarks(canvas)
        reading?.let { (page, it) ->
            markPaint.color = context.getColor(R.color.selected)
            if (page in visiblePages) canvas.drawRect(spot(page, it.left, it.top, it.right, it.bottom), markPaint)
        }
        selection.draw(canvas)
        drawPill(canvas)
        drawEdges(canvas)
        drawNext()
    }

    private fun drawPicture(canvas: Canvas, bitmap: Bitmap, to: RectF) {
        canvas.drawBitmap(bitmap, null, to, smooth)
        if (!dark) return
        for (page in visiblePages) {
            place(page, x, y, zoom, photoSpot)
            for (photo in photos[page] ?: continue) {
                canvas.save()
                val inside = canvas.clipRect(
                    photoSpot.left + photo.left * photoSpot.width(), photoSpot.top + photo.top * photoSpot.height(),
                    photoSpot.left + photo.right * photoSpot.width(), photoSpot.top + photo.bottom * photoSpot.height()
                )
                if (inside) canvas.drawBitmap(bitmap, null, to, real)
                canvas.restore()
            }
        }
    }

    /** Starts the most useful piece of PDF drawing, if none is running. Each result calls onDraw again. */
    private fun drawNext() {
        val first = pageAt(y)
        val last = pageAt(y + height)
        val missing = (first..last).firstOrNull(::isMissing)
        if (drawing) {
            // You went on to another page. A slow phone must not finish the old one first.
            if (missing != null && drawingPage !in first..last) stopDrawing()
            return
        }
        keepPages(first - 1..last + 1)
        if (missing != null) return prepare(missing)
        if (zoom > 1 || (first..last).any { bitmaps.getValue(it).width < width }) {
            val done = sharp
            if (done == null || done.x != x || done.y != y || done.zoom != zoom) {
                if (!scaling.isInProgress && zoomAnimation?.isRunning != true) drawSharp(first, last)
                return
            }
        } else {
            sharp = null
        }
        val near = intArrayOf(last + 1, first - 1).firstOrNull { it in 0 until count && isMissing(it) }
        if (near != null) return prepare(near)
        (first..last).firstOrNull { it !in links }?.let(::findLinks)
    }

    private fun prepare(page: Int) = if (cut && page !in parts) findEdges(page) else drawPage(page)

    private fun findEdges(page: Int) {
        val w = 240
        val h = (w * (sizes[page * 2 + 1] / sizes[page * 2]).let { if (it.isFinite() && it > 0) it else 1.4f }).roundToInt().coerceIn(1, 2400)
        drawingPage = page
        onPdfiumThread({
            val small = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val drawn = Pdfium.render(doc, page, small, 0, 0, w, h)
            (if (drawn) withoutEdges(small) else WHOLE_PAGE).also { small.recycle() }
        }) {
            if (stopped || closed || page in parts) return@onPdfiumThread
            if (cut) keepPlace { parts[page] = it } else parts[page] = it
        }
    }

    private fun findLinks(page: Int) {
        drawingPage = page
        onPdfiumThread({ Pdfium.links(doc, page) }) { links[page] = it }
    }

    /** The links on [page] that touch a part of it, as far as we know them. */
    fun linksIn(page: Int, part: RectF) = links[page].orEmpty().filter { link -> link.boxes.any { RectF.intersects(it, part) } }

    private fun linkAt(x: Float, y: Float): Link? {
        val near = 6 * density // Small print is hard to hit.
        fun hit(space: Float) = visiblePages.firstNotNullOfOrNull { page ->
            links[page]?.find { link -> link.boxes.any { RectF(spot(page, it.left, it.top, it.right, it.bottom)).apply { inset(-space, -space) }.contains(x, y) } }
        }
        return hit(0f) ?: hit(near)
    }

    private fun isMissing(page: Int) = page !in bitmaps || dark && page !in photos

    /** Frees the other pages at once, because Android can wait long before it cleans them up. */
    private fun keepPages(pages: IntRange) {
        bitmaps.entries.removeAll { (page, bitmap) -> (page !in pages).also { if (it) bitmap.recycle() } }
        photos.keys.retainAll(bitmaps.keys)
        links.keys.retainAll(bitmaps.keys)
    }

    private fun drawPage(page: Int) {
        val fullHeight = pageHeight(page)
        val part = part(page)
        val scale = min(1.0, sqrt(MAX_PAGE_PIXELS / (width * fullHeight)))
        val forWidth = width
        val w = (width * scale).roundToInt().coerceAtLeast(1)
        val h = (fullHeight * scale).roundToInt().coerceAtLeast(1)
        drawingPage = page
        val findPhotos = dark
        onPdfiumThread({
            val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val wide = w / part.width()
            val high = h / part.height()
            val drawn = Pdfium.render(doc, page, bitmap, (-part.left * wide).roundToInt(), (-part.top * high).roundToInt(), wide.roundToInt(), high.roundToInt())
            bitmap to if (!findPhotos) null else if (drawn) photosIn(part, page, bitmap) else emptyList()
        }) { (bitmap, found) ->
            if (!stopped && !closed && width == forWidth && part === part(page)) {
                bitmaps.put(page, bitmap)?.recycle()
                if (found != null) photos[page] = found
            } else {
                bitmap.recycle()
            }
        }
    }

    /** The photos on the [part] of a page that [picture] shows. */
    private fun photosIn(part: RectF, page: Int, picture: Bitmap): List<RectF> {
        val boxes = Pdfium.pictureBoxes(doc, page)
        for (i in boxes.indices) boxes[i] = if (i % 2 == 0) (boxes[i] - part.left) / part.width() else (boxes[i] - part.top) / part.height()
        return photos(boxes, picture).map {
            RectF(part.left + it.left * part.width(), part.top + it.top * part.height(), part.left + it.right * part.width(), part.top + it.bottom * part.height())
        }
    }

    private fun drawSharp(first: Int, last: Int) {
        val target = spare ?: Sharp(Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888))
        spare = null
        target.x = x
        target.y = y
        target.zoom = zoom
        drawingPage = -1
        val before = changes
        val spots = (first..last).map { page -> Rect().also { place(page, x, y, zoom, it) } }
        val seen = (first..last).map { page -> Rect().also { placePart(page, x, y, zoom, it) } }
        onPdfiumThread({
            target.bitmap.eraseColor(Color.TRANSPARENT)
            spots.forEachIndexed { i, it ->
                Pdfium.render(doc, first + i, target.bitmap, it.left, it.top, it.width(), it.height(), seen[i].top, seen[i].bottom)
            }
        }) {
            if (stopped || changes != before) {
                spare = target
            } else if (target.bitmap.width == width && target.bitmap.height == height) {
                spare = sharp
                sharp = target
            }
        }
    }

    private fun <T> onPdfiumThread(work: () -> T, done: (T) -> Unit) {
        drawing = true
        stopped = false
        Pdfium.stop(doc, false)
        Pdfium.thread.execute {
            val result = work()
            post {
                drawing = false
                done(result)
                reportDrawn()
                invalidate()
            }
        }
    }

    private var reported = false

    private fun reportDrawn() {
        if (reported) return
        reported = true
        (context as? Activity)?.reportFullyDrawn() // Android logs the time to the first page.
        if (!closed) onFirstPage()
    }

    private fun drawEdges(canvas: Canvas) {
        var more = false
        if (!topEdge.isFinished) {
            topEdge.setSize(width, height)
            more = topEdge.draw(canvas)
        }
        if (!bottomEdge.isFinished) {
            val saved = canvas.save()
            canvas.rotate(180f, width / 2f, height / 2f)
            bottomEdge.setSize(width, height)
            more = bottomEdge.draw(canvas) or more
            canvas.restoreToCount(saved)
        }
        if (more) postInvalidateOnAnimation()
    }

    // The page number. It is also the handle for fast scrolling.

    private fun showPill() {
        if (count < 2 || maxY <= 0) return
        pillFade?.cancel()
        pillAlpha = 1f
        removeCallbacks(hidePill)
        if (pillGrab.isNaN()) postDelayed(hidePill, 1500)
    }

    private val pillHeight get() = maxOf(40 * density, textPaint.textSize * 2)
    private val pillTravel get() = height - pillHeight - 2 * gap - topSpace.toFloat()

    private fun drawPill(canvas: Canvas) {
        if (pillAlpha > 0) {
            // Measured for the longest number, so the pill does not change width while it moves.
            val pillWidth = textPaint.measureText(resources.getString(R.string.page_short, count, count)) + 28 * density
            val top = (topSpace + gap + pillTravel * (y / maxY).coerceIn(0.0, 1.0)).toFloat()
            pill.set(width - gap - pillWidth, top, width - gap, top + pillHeight)
            pillPaint.color = context.getColor(Ui.color.brand)
            pillPaint.alpha = (pillPaint.alpha * pillAlpha).toInt()
            textPaint.alpha = (255 * pillAlpha).toInt()
            canvas.drawRoundRect(pill, pillHeight / 2, pillHeight / 2, pillPaint)
            val text = resources.getString(R.string.page_short, currentPage() + 1, count)
            canvas.drawText(text, pill.centerX(), pill.centerY() - (textPaint.ascent() + textPaint.descent()) / 2, textPaint)
        } else {
            pill.setEmpty()
        }
        if (Build.VERSION.SDK_INT >= 29) { // The Back gesture must not steal a drag on the pill.
            systemGestureExclusionRects = if (pill.isEmpty) emptyList() else listOf(Rect().also(pill::roundOut))
        }
    }

    private var pillMoved = false

    private fun touchPill(event: MotionEvent): Boolean {
        val slop = 8 * density
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (pill.isEmpty || event.x < pill.left - slop || event.y !in pill.top - slop..pill.bottom + slop) return false
                stopMotion()
                pillGrab = event.y - pill.top
                pillMoved = false
            }
            MotionEvent.ACTION_MOVE -> if (!pillGrab.isNaN()) {
                // A tap can shake a little, and must not move the pages.
                if (abs(event.y - pillGrab - pill.top) > slop) pillMoved = true
                if (pillMoved) moveTo(x, (event.y - pillGrab - gap - topSpace) / pillTravel * maxY)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (!pillGrab.isNaN()) {
                pillGrab = Float.NaN
                showPill()
                if (!pillMoved && event.actionMasked == MotionEvent.ACTION_UP) onNumber()
                return true
            }
        }
        if (pillGrab.isNaN()) return false
        showPill()
        return true
    }

    // Search

    private val markPaint = Paint()

    private fun drawMarks(canvas: Canvas) {
        val finder = finder ?: return
        for (page in pageAt(y)..pageAt(y + height)) {
            val boxes = finder.found[page] ?: continue
            place(page, x, y, zoom, spot)
            for (i in boxes.indices step 5) {
                val selected = page == finder.page && boxes[i].toInt() == finder.match
                markPaint.color = context.getColor(if (selected) R.color.mark_selected else R.color.mark)
                canvas.drawRect(
                    spot.left + boxes[i + 1] * spot.width(), spot.top + boxes[i + 2] * spot.height(),
                    spot.left + boxes[i + 3] * spot.width(), spot.top + boxes[i + 4] * spot.height(), markPaint
                )
            }
        }
    }

    /** Scrolls to the selected match, if it is not in the part that the bar and the keyboard leave free. */
    fun showMatch() {
        val finder = finder ?: return
        val boxes = finder.found[finder.page] ?: return
        val i = boxes.indices.step(5).first { boxes[it].toInt() == finder.match }
        place(finder.page, x, y, zoom, spot)
        val left = spot.left + boxes[i + 1] * spot.width()
        val top = spot.top + boxes[i + 2] * spot.height()
        val inX = left >= 0 && spot.left + boxes[i + 3] * spot.width() <= width
        val inY = top >= topSpace && top < height * 0.45
        stopMotion()
        moveTo(if (inX) x else x + left - width / 3.0, if (inY) y else y + top - height * 0.25)
    }

    // Touch

    private var scaled = false // True if the second tap of a double tap became a zoom drag.

    private val scaling = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var focusX = 0f
        private var focusY = 0f

        override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
            stopMotion()
            scaled = true
            focusX = detector.focusX
            focusY = detector.focusY
            return true
        }

        override fun onScale(detector: ScaleGestureDetector): Boolean {
            x += focusX - detector.focusX
            y += focusY - detector.focusY
            focusX = detector.focusX
            focusY = detector.focusY
            zoomTo(zoom * detector.scaleFactor, focusX, focusY)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) = invalidate()
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(event: MotionEvent): Boolean {
            stopMotion()
            scaled = false
            return true
        }

        override fun onScroll(from: MotionEvent?, to: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaling.isInProgress) return true
            val wanted = y + dy
            moveTo(x + dx, wanted)
            if (wanted < -topSpace && scrolls) topEdge.onPull(-dy / height, to.x / width)
            if (wanted > maxY && scrolls) bottomEdge.onPull(dy / height, 1 - to.x / width)
            showPill()
            if (dy > 0) onReadOn()
            return true
        }

        override fun onSingleTapConfirmed(event: MotionEvent): Boolean {
            if (selection.active) return true.also { selection.clear() }
            val link = linkAt(event.x, event.y) ?: return performClick()
            onLink(link)
            return true
        }

        override fun onLongPress(event: MotionEvent) {
            if (!scaling.isInProgress) selection.start(event.x, event.y)
        }

        override fun onFling(from: MotionEvent?, to: MotionEvent, vx: Float, vy: Float): Boolean {
            if (scaled || !scrolls && maxX <= 0) return true
            moved = 0.0
            val bottom = maxY.coerceAtLeast(y).toInt()
            scroller.fling(x.toInt(), y.toInt(), -vx.toInt(), -vy.toInt(), 0, maxX.toInt(), min(-topSpace.toInt(), y.toInt()), bottom)
            postInvalidateOnAnimation()
            return true
        }

        override fun onDoubleTapEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_UP && !scaled) {
                animateZoom(if (zoom > 1.05) 1.0 else TAP_ZOOM, event.x, event.y)
            }
            return true
        }
    })

    private fun animateZoom(target: Double, focusX: Float, focusY: Float) {
        val from = zoom
        zoomAnimation = ValueAnimator.ofFloat(0f, 1f).setDuration(220).apply {
            interpolator = DecelerateInterpolator(1.5f)
            addUpdateListener {
                val done = it.animatedFraction
                zoomTo(if (done == 1f) target else from + (target - from) * done, focusX, focusY)
            }
            start()
        }
    }

    private fun stopMotion() {
        scroller.forceFinished(true)
        zoomAnimation?.cancel()
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        val wanted = scroller.currY + moved.toInt()
        moveTo(scroller.currX.toDouble(), wanted.toDouble())
        val hit = if (!scrolls) null else if (wanted <= -topSpace.toInt()) topEdge else if (wanted >= maxY.toInt()) bottomEdge else null
        if (hit != null && scroller.finalY == scroller.currY && abs(scroller.finalY - scroller.startY) > 0) {
            hit.onAbsorb(scroller.currVelocity.toInt())
            scroller.forceFinished(true)
        }
        showPill()
        postInvalidateOnAnimation()
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap()
        return true
    }

    @SuppressLint("ClickableViewAccessibility") // The gesture detector finds the taps and calls performClick.
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (touchPill(event) || selection.touch(event)) return true
        scaling.onTouchEvent(event)
        gestures.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            topEdge.onRelease()
            bottomEdge.onRelease()
            invalidate()
        }
        return true
    }

    // Keyboard and screen reader

    private fun scrollScreens(screens: Double): Boolean {
        stopMotion()
        val before = y
        moveTo(x, y + height * screens)
        showPill()
        return y != before
    }

    override fun onKeyDown(code: Int, event: KeyEvent) = when (code) {
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_SPACE -> scrollScreens(0.9)
        KeyEvent.KEYCODE_PAGE_UP -> scrollScreens(-0.9)
        KeyEvent.KEYCODE_DPAD_DOWN -> scrollScreens(0.1)
        KeyEvent.KEYCODE_DPAD_UP -> scrollScreens(-0.1)
        else -> super.onKeyDown(code, event)
    }

    // Only a screen reader that you use with touch needs the text, so nobody else pays for it.
    private val touchReader = context.getSystemService(AccessibilityManager::class.java)
    private val spoken by lazy { SpokenPages(this) }
    private val tellMoved = Runnable { spoken.moved() }

    val visiblePages get() = pageAt(y)..pageAt(y + height)

    override fun getAccessibilityNodeProvider(): AccessibilityNodeProvider? =
        if (touchReader.isTouchExplorationEnabled && width > 0 && count > 0 && !closed) spoken else null

    override fun dispatchHoverEvent(event: MotionEvent) =
        accessibilityNodeProvider != null && spoken.hover(event) || super.dispatchHoverEvent(event)

    /** Where a part of [page] is in this view. The numbers go from 0 to 1 across the page. */
    fun spot(page: Int, left: Float, top: Float, right: Float, bottom: Float): Rect {
        place(page, x, y, zoom, spot)
        return Rect(
            (spot.left + left * spot.width()).toInt(), (spot.top + top * spot.height()).toInt(),
            (spot.left + right * spot.width()).toInt(), (spot.top + bottom * spot.height()).toInt()
        )
    }

    /** True if a part of [spot] is on the screen, below the bar. */
    fun isSeen(spot: Rect) = spot.bottom > topSpace && spot.top < height

    /** Scrolls until you see [part], or its start if it is too large. */
    fun show(part: Rect) {
        val inX = part.left >= 0 && (part.right <= width || part.left < width / 3)
        val inY = part.top >= topSpace && (part.bottom <= height || part.top < height / 3)
        if (inX && inY) return
        stopMotion()
        moveTo(if (inX) x else x + part.left - gap, if (inY) y else y + part.top - topSpace - gap)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable = scrolls
        if (y < maxY) info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (y > -topSpace) info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?) = when (action) {
        AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> scrollScreens(0.9)
        AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> scrollScreens(-0.9)
        else -> super.performAccessibilityAction(action, arguments)
    }
}
