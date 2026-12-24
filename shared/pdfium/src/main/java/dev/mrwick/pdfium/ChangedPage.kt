package dev.mrwick.pdfium

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import java.io.File
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** What happened to a line of a page. */
sealed interface Changed {
    /** All the changes of the page now. If the font does not have all letters, the line is empty and [look] says how to write it. */
    class Done(val edits: List<TextEdit>, val look: Look?) : Changed
    object TooLong : Changed
    object Failed : Changed
}

/**
 * Page [index] of the open document [source] in a small PDF of its own, with [edits] of its text. Use it on [Pdfium.thread],
 * and close it. Throws an exception if we cannot change the page. [folder] is for the small PDF.
 */
class ChangedPage(source: Long, index: Int, private val folder: File, val edits: List<TextEdit>) : AutoCloseable {
    private val file = File.createTempFile("page", ".pdf", folder)
    val doc: Long
    private val width: Float
    private val height: Float

    init {
        var open = -1L
        try {
            val whole = if (edits.isEmpty()) file else File.createTempFile("page", ".pdf", folder)
            try {
                ParcelFileDescriptor.open(whole, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
                    if (!Pdfium.save(it.fd, -1, longArrayOf(source), intArrayOf(0), intArrayOf(index), intArrayOf(0))) throw CannotChange("save")
                }
                if (edits.isNotEmpty()) changeText(whole, file, mapOf(0 to edits))
            } finally {
                if (whole != file) whole.delete()
            }
            open = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd())
            val size = if (Pdfium.isError(open)) FloatArray(0) else Pdfium.pageSizes(open)
            if (size.size != 2) throw CannotChange("open")
            width = size[0]
            height = size[1]
        } catch (e: Exception) {
            if (!Pdfium.isError(open)) Pdfium.close(open)
            file.delete()
            throw e
        }
        doc = open
    }

    /** The lines that you can change. Empty if there are none. */
    val lines: List<Line> by lazy {
        try {
            val pdf = PdfFile(file)
            Lines(doc, 0, Content(pdf, pdf.contents(pdf.pages().single())), edits).all
        } catch (e: RuntimeException) { // A file that we do not understand. You can still do all other things with it.
            emptyList()
        } catch (e: CannotChange) {
            emptyList()
        }
    }

    override fun close() {
        Pdfium.close(doc)
        file.delete()
    }

    /** Makes [line] say [text], and checks that nothing else on the page changed. */
    fun change(line: Line, text: String): Changed {
        val change = line.change(text, free(line))
        if (change == Change.TooLong) return Changed.TooLong
        if (change is Change.Edits) {
            val box = line.area(min(change.from, line.start), max(change.to, line.end))
            check(change.list, box) { after -> text.letters().isEmpty() || after.lines.any { RectF.intersects(it.box, line.box) && text.letters() in it.text.letters() } }?.let { return Changed.Done(it, null) }
        }
        // The font does not have all letters, or not where we looked. Use one of the phone.
        val look = line.look ?: return Changed.Failed
        return Changed.Done(check(line.clear() ?: return Changed.Failed, line.box) { true } ?: return Changed.Failed, look)
    }

    /** All the edits with these [new] ones, or null if they change the page outside of [box] or if it does not get [good]. */
    private fun check(new: List<TextEdit>, box: RectF, good: (ChangedPage) -> Boolean) = try {
        ChangedPage(doc, 0, folder, new.map { it.copy(squeeze = it.squeeze / squeeze(it.show)) }).use { after ->
            if (same(after, box) && good(after)) edits.filter { old -> new.none { it.show == old.show } } + new else null
        }
    } catch (e: CannotChange) {
        null
    }

    private fun squeeze(show: Int) = edits.find { it.show == show }?.squeeze ?: 1f

    private fun String.letters() = filter { it.isLetterOrDigit() }

    /** Draws the page, or a [part] of it, with [scale] dots for each point. */
    private fun draw(scale: Float, part: RectF = RectF(0f, 0f, width, height)): Bitmap {
        val picture = Bitmap.createBitmap(ceil(part.width() * scale).toInt().coerceAtLeast(1), ceil(part.height() * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        picture.eraseColor(Color.WHITE)
        Pdfium.render(doc, 0, picture, (-part.left * scale).roundToInt(), (-part.top * scale).roundToInt(), (width * scale).roundToInt(), (height * scale).roundToInt())
        return picture
    }

    private fun same(after: ChangedPage, except: RectF): Boolean {
        val scale = min(1.5f, 1200 / max(width, height))
        val old = draw(scale)
        val new = after.draw(scale)
        val more = 5 + 0.3f * min(except.width(), except.height()) * scale // A letter can be bigger than its space.
        val box = RectF(except.left * scale - more, except.top * scale - more, except.right * scale + more, except.bottom * scale + more)
        val rows = List(2) { IntArray(old.width) }
        var other = 0
        for (y in 0 until old.height) {
            old.getPixels(rows[0], 0, old.width, 0, y, old.width, 1)
            new.getPixels(rows[1], 0, old.width, 0, y, old.width, 1)
            if (rows[0].contentEquals(rows[1])) continue
            for (x in rows[0].indices) if (away(rows[0][x], rows[1][x]) > 60 && !box.contains(x.toFloat(), y.toFloat())) other++
        }
        old.recycle()
        new.recycle()
        return other <= 12
    }

    private fun away(a: Int, b: Int) = maxOf(abs(Color.red(a) - Color.red(b)), abs(Color.green(a) - Color.green(b)), abs(Color.blue(a) - Color.blue(b)))

    /** How far you can write on both sides of [line] before something else on the page is in the way, such as the edge of a table. */
    private fun free(line: Line): Pair<Double, Double> {
        val (x, y) = line.along
        // A turned line is rare. It cannot get longer.
        if (abs(x * y) > 0.01) return line.start to line.end
        val most = (max(width, height) * 2).toDouble()
        val page = RectF(EDGE, EDGE, width - EDGE, height - EDGE)
        val gap = 0.25 * line.high
        fun side(from: Double, step: Int): Double {
            val strip = line.area(min(from, from + step * most), max(from, from + step * most), 0.7, 0.15)
            if (!strip.intersect(page)) return from
            val scale = min(3f, 2400 / max(strip.width(), strip.height()))
            val picture = draw(scale, strip)
            // Along the line, from its end.
            val level = abs(x) > 0.5
            val count = if (level) picture.width else picture.height
            val high = if (level) picture.height else picture.width
            val back = (if (level) x else y) * step < 0
            val dots = IntArray(high)
            var paper = 0
            var far = count
            for (i in 0 until count) {
                val at = if (back) count - 1 - i else i
                if (level) picture.getPixels(dots, 0, 1, at, 0, 1, high) else picture.getPixels(dots, 0, high, 0, at, high, 1)
                if (i == 0) paper = dots[0]
                // The last letter can be a little wider than its space.
                if (i > gap * scale && dots.any { away(it, paper) > 24 }) {
                    far = i
                    break
                }
            }
            picture.recycle()
            return if (far == count) from + step * (count / scale).toDouble() else from + step * max(0.0, far / scale - gap)
        }
        return side(line.start, -1) to side(line.end, 1)
    }

    private companion object {
        const val EDGE = 12f // Points. Many printers leave this much white.
    }
}
