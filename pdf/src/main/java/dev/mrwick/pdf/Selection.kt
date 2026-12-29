package dev.mrwick.pdf

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.os.Build
import android.view.ActionMode
import android.view.HapticFeedbackConstants
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import dev.mrwick.pdfium.Pdfium
import java.text.BreakIterator
import kotlin.math.abs

/** The text of a page, letter by letter. [boxes] has 4 numbers for each letter. See [Pdfium.letters]. */
class Letters(val text: String, private val boxes: FloatArray) {
    fun left(at: Int) = boxes[at * 4]
    fun top(at: Int) = boxes[at * 4 + 1]
    fun right(at: Int) = boxes[at * 4 + 2]
    fun bottom(at: Int) = boxes[at * 4 + 3]
    private fun seen(at: Int) = right(at) > left(at) && bottom(at) > top(at)

    /** The letter that is nearest to a point, or -1. A letter on the same line wins from one that is above or below. */
    fun near(x: Float, y: Float): Int {
        var best = -1
        var least = Float.MAX_VALUE
        for (i in text.indices) if (seen(i)) {
            val aside = maxOf(left(i) - x, x - right(i), 0f)
            val away = maxOf(top(i) - y, y - bottom(i), 0f)
            val far = aside + away * 8
            if (far < least) { least = far; best = i }
        }
        return best
    }

    /** The word at a point, or null if there is none close to it. */
    fun wordAt(x: Float, y: Float): IntRange? {
        val at = near(x, y)
        if (at < 0 || abs(x - x.coerceIn(left(at), right(at))) > 0.05f || abs(y - y.coerceIn(top(at), bottom(at))) > 0.02f) return null
        val words = BreakIterator.getWordInstance().also { it.setText(text) }
        val end = words.following(at)
        return words.previous() until end
    }

    /** One box for each line of [part]: left, top, right and bottom. */
    fun lines(part: IntRange): List<FloatArray> {
        val lines = ArrayList<FloatArray>()
        for (i in part) if (seen(i)) {
            val last = lines.lastOrNull()
            val middle = (top(i) + bottom(i)) / 2
            // A letter after a gap of more than two letters is in another column.
            if (last != null && middle > last[1] && middle < last[3] && left(i) - last[2] < 2 * (last[3] - last[1]) && right(i) > last[0]) {
                last[0] = minOf(last[0], left(i))
                last[1] = minOf(last[1], top(i))
                last[2] = maxOf(last[2], right(i))
                last[3] = maxOf(last[3], bottom(i))
            } else {
                lines += floatArrayOf(left(i), top(i), right(i), bottom(i))
            }
        }
        return lines
    }

    /** The first and the last place in [part] with a box, or null. */
    fun ends(part: IntRange): Pair<Int, Int>? = part.firstOrNull(::seen)?.let { it to part.last(::seen) }

    /**
     * [part] as a person would type it. The end of a line on the page is a space, unless the line is short: then a
     * paragraph or a row ends there.
     */
    fun copy(part: IntRange): String {
        val widest = lines(part).maxOfOrNull { it[2] } ?: 0f
        val copy = StringBuilder()
        var edge = 0f
        for (i in part) {
            if (seen(i)) edge = right(i)
            if (text[i] != '\n') copy.append(text[i])
            else if (edge < widest - 0.08f) copy.append('\n')
            else if (copy.isNotEmpty() && !copy.last().isWhitespace()) copy.append(' ')
        }
        return copy.lines().joinToString("\n") { it.trim() }.trim()
    }
}

/** Puts [text] on the clipboard. */
fun Context.copyText(text: String) {
    getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(null, text))
    if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show() // Newer phones show it themselves.
}

/** The text that you select on a page of [view], with the two handles and the small bar that Android shows for it. */
class Selection(private val view: PagesView) {
    private var page = -1
    private var letters: Letters? = null
    private var first = 0
    private var last = 0 // The last letter is in the selection.
    private var bar: ActionMode? = null
    private var held = 0 // The handle under your finger: -1 is the start, 1 is the end.
    private var holdX = 0f
    private var holdY = 0f
    private var tries = 0

    private val shade = Paint().apply { color = view.context.getColor(R.color.selected) }
    private val handles = view.context.obtainStyledAttributes(intArrayOf(android.R.attr.textSelectHandleLeft, android.R.attr.textSelectHandleRight)).run {
        val both = List(2) { getDrawable(it)!! }
        recycle()
        both
    }

    val active get() = letters != null

    /** Selects the word at a point of the view, once PDFium has read the page. */
    fun start(x: Float, y: Float) {
        clear()
        val at = view.visiblePages.firstOrNull { view.spot(it, 0f, 0f, 1f, 1f).contains(x.toInt(), y.toInt()) } ?: return
        val spot = view.spot(at, 0f, 0f, 1f, 1f)
        val partX = (x - spot.left) / spot.width()
        val partY = (y - spot.top) / spot.height()
        val id = ++tries
        Pdfium.thread.execute {
            val found = Pdfium.letters(view.doc, at)?.let { Letters(it[0] as String, it[1] as FloatArray) }
            val word = found?.wordAt(partX, partY)
            view.post {
                if (id != tries || view.closed) return@post
                if (word == null || found.ends(word) == null) {
                    if (found == null) Toast.makeText(view.context, R.string.no_text_here, Toast.LENGTH_SHORT).show()
                    return@post
                }
                page = at
                letters = found
                first = word.first
                last = word.last
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                view.invalidate()
                bar = view.startActionMode(Bar(), ActionMode.TYPE_FLOATING)
            }
        }
    }

    fun clear() {
        tries++
        letters = null
        held = 0
        bar?.finish()
        bar = null
        view.invalidate()
    }

    /** The page moved under the selection. */
    fun moved() {
        bar?.invalidateContentRect()
    }

    fun draw(canvas: Canvas) {
        val letters = letters ?: return
        if (page !in view.visiblePages) return
        for (line in letters.lines(first..last)) canvas.drawRect(view.spot(page, line[0], line[1], line[2], line[3]), shade)
        for (side in intArrayOf(-1, 1)) place(side)?.let { (x, y) ->
            val handle = handle(side)
            // The tip of a handle of Android is not in its middle.
            val left = x - (handle.intrinsicWidth * if (side < 0) 0.75f else 0.25f).toInt()
            handle.setBounds(left, y, left + handle.intrinsicWidth, y + handle.intrinsicHeight)
            handle.draw(canvas)
        }
    }

    private fun handle(side: Int): Drawable = handles[if (side < 0) 0 else 1]

    /** Where the tip of a handle is. */
    private fun place(side: Int): Pair<Int, Int>? {
        val letters = letters ?: return null
        val (from, to) = letters.ends(first..last) ?: return null
        return if (side < 0) view.spot(page, letters.left(from), 0f, 1f, letters.bottom(from)).run { left to bottom }
        else view.spot(page, 0f, 0f, letters.right(to), letters.bottom(to)).run { right to bottom }
    }

    /** Moves a handle with your finger. Returns false if the finger is not on one. */
    fun touch(event: MotionEvent): Boolean {
        val letters = letters ?: return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val room = 24 * view.resources.displayMetrics.density
                val hit = listOf(1, -1).mapNotNull { side ->
                    val (x, y) = place(side) ?: return@mapNotNull null
                    val middle = x + side * handle(side).intrinsicWidth * 0.25f
                    val low = y + handle(side).intrinsicHeight / 2f
                    if (abs(event.x - middle) > room || abs(event.y - low) > room) null else Triple(side, x - event.x, y - event.y)
                }.minByOrNull { abs(it.second) + abs(it.third) } ?: return false
                held = hit.first
                holdX = hit.second
                holdY = hit.third
            }
            MotionEvent.ACTION_MOVE -> if (held != 0) {
                val spot = view.spot(page, 0f, 0f, 1f, 1f)
                val line = letters.ends(first..last)!!.let { if (held < 0) it.first else it.second }
                // The tip is below the line, so aim at the middle of a line of that height.
                val y = (event.y + holdY - spot.top) / spot.height() - (letters.bottom(line) - letters.top(line)) / 2
                val at = letters.near((event.x + holdX - spot.left) / spot.width(), y)
                if (at >= 0) {
                    if (held < 0) first = minOf(at, last) else last = maxOf(at, first)
                    view.invalidate()
                }
                bar?.hide(1000)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (held != 0) {
                held = 0
                bar?.hide(0)
                bar?.invalidateContentRect()
                return true
            }
        }
        return held != 0
    }

    private inner class Bar : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
            menu.add(0, android.R.id.copy, 0, android.R.string.copy)
            menu.add(0, android.R.id.selectAll, 1, R.string.select_page)
            return true
        }

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu) = false

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
            val letters = letters ?: return false
            if (item.itemId == android.R.id.copy) {
                view.context.copyText(letters.copy(first..last))
                clear()
            } else {
                first = 0
                last = letters.text.length - 1
                mode.invalidateContentRect()
                view.invalidate()
            }
            return true
        }

        override fun onDestroyActionMode(mode: ActionMode) {
            if (bar != mode) return
            bar = null
            clear()
        }

        override fun onGetContentRect(mode: ActionMode, host: View, out: Rect) {
            val lines = letters?.lines(first..last).orEmpty()
            if (lines.isEmpty()) return super.onGetContentRect(mode, host, out)
            out.set(view.spot(page, lines.minOf { it[0] }, lines.minOf { it[1] }, lines.maxOf { it[2] }, lines.maxOf { it[3] }))
            out.bottom += handle(1).intrinsicHeight
            if (!out.intersect(0, 0, view.width, view.height)) out.set(0, 0, view.width, 1)
        }
    }
}
