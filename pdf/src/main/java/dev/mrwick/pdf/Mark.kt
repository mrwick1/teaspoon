package dev.mrwick.pdf

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.SizeF
import dev.mrwick.pdfium.Look
import dev.mrwick.pdfium.TextEdit
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Something that you can put on a page, in its own units. */
sealed class Thing {
    abstract val width: Float
    abstract val height: Float

    /** The screen and a save can draw the same thing at the same time, on two threads. */
    @Synchronized
    fun draw(canvas: Canvas, color: Int) = onDraw(canvas, color)

    protected abstract fun onDraw(canvas: Canvas, color: Int)
}

/** Text with letters of [Words.SIZE] units. A line gets no longer than [wrap]. [font] is a sum of [Words.SERIF] and so on. */
class Words(val text: String, val wrap: Float, val font: Int = 0) : Thing() {
    @SuppressLint("WrongConstant") // The bold and italic parts of [font] are a style.
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
        textSize = SIZE
        // The start is the usual font of the phone.
        if (font != 0) typeface = Typeface.create(if (font and MONO != 0) Typeface.MONOSPACE else if (font and SERIF != 0) Typeface.SERIF else Typeface.SANS_SERIF, font and Typeface.BOLD_ITALIC)
    }
    private val layout = min(wrap, Layout.getDesiredWidth(text, paint)).let {
        StaticLayout.Builder.obtain(text, 0, text.length, paint, ceil(it).toInt().coerceAtLeast(1)).build()
    }
    override val width get() = layout.width.toFloat()
    override val height get() = layout.height.toFloat()
    val line get() = layout.getLineBottom(0).toFloat()
    val baseline get() = layout.getLineBaseline(0).toFloat()

    override fun onDraw(canvas: Canvas, color: Int) {
        paint.color = color
        layout.draw(canvas)
    }

    companion object {
        const val SIZE = 12f // Near the real size. Old versions of Android draw much smaller letters badly.
        const val BOLD = Typeface.BOLD
        const val ITALIC = Typeface.ITALIC
        const val SERIF = 4
        const val MONO = 8

        /** Writes [text] where a line of the PDF with this [look] was, in the font of the phone that is most like it. [old] is what the line said, and [most] is the longest that it can get. */
        fun like(look: Look, text: String, old: String, most: (Float) -> Float): Mark {
            val font = (if (look.bold) BOLD else 0) + (if (look.italic) ITALIC else 0) + (if (look.mono) MONO else if (look.serif) SERIF else 0)
            val words = Words(text, Float.MAX_VALUE, font)
            val plain = look.size / SIZE
            // Fonts of the same size can be much wider or narrower.
            val near = plain * ((look.right - look.left) / (Words(old, Float.MAX_VALUE, font).width * plain)).coerceIn(0.85f, 1.1f)
            val scale = min(near, most(look.left) / words.width)
            val (startX, startY) = turnStep(look.left, look.baseline, look.turns)
            val (stepX, stepY) = turnStep(words.width / 2 * scale, (words.height / 2 - words.baseline) * scale, look.turns)
            return Mark(words, startX + stepX, startY + stepY, scale, look.turns, look.color)
        }
    }
}

/** A signature: the lines that you drew, or a PNG with the ink from a photo. [bytes] is also how it is kept on the phone. */
class Signature(val bytes: ByteArray) : Thing() {
    private val photo = if (bytes[0] == LINES) null else BitmapFactory.decodeByteArray(bytes, 0, bytes.size)!!
    private var inked: Bitmap? = null
    private var ink = 0
    private val path = Path()
    private val pen = pen(PEN)
    override val width: Float
    override val height: Float

    init {
        if (photo != null) {
            width = photo.width.toFloat()
            height = photo.height.toFloat()
        } else {
            val lines = DataInputStream(ByteArrayInputStream(bytes, 1, bytes.size - 1)).run {
                List(readInt()) { FloatArray(readInt()) { readFloat() } }
            }
            lines.forEach { path.addLine(it) }
            val points = lines.flatMap { it.asList() }
            val left = points.filterIndexed { i, _ -> i % 2 == 0 }.min() - PEN
            val top = points.filterIndexed { i, _ -> i % 2 == 1 }.min() - PEN
            width = points.filterIndexed { i, _ -> i % 2 == 0 }.max() + PEN - left
            height = points.filterIndexed { i, _ -> i % 2 == 1 }.max() + PEN - top
            path.offset(-left, -top)
        }
    }

    override fun onDraw(canvas: Canvas, color: Int) {
        if (photo == null) {
            pen.color = color
            return canvas.drawPath(path, pen)
        }
        if (inked == null || ink != color) {
            // Not a color filter: not every version of Android can write one to a PDF.
            inked = Bitmap.createBitmap(photo.width, photo.height, Bitmap.Config.ARGB_8888).also {
                it.eraseColor(color)
                Canvas(it).drawBitmap(photo, null, RectF(0f, 0f, width, height), Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN) })
            }
            ink = color
        }
        canvas.drawBitmap(inked!!, null, RectF(0f, 0f, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
    }

    /** A picture that is at most [most] dots wide. */
    fun picture(most: Int): Bitmap {
        val scale = min(most / width, most / 2 / height)
        val picture = Bitmap.createBitmap(ceil(width * scale).toInt(), ceil(height * scale).toInt(), Bitmap.Config.ARGB_8888)
        picture.eraseColor(Color.WHITE)
        draw(Canvas(picture).apply { scale(scale, scale) }, Color.BLACK)
        return picture
    }

    companion object {
        const val PEN = 3f
        private const val LINES: Byte = 1 // A PNG starts with another number.

        /** [lines] hold an x and a y for each point. */
        fun of(lines: List<FloatArray>): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).run {
                writeByte(LINES.toInt())
                writeInt(lines.size)
                lines.forEach { line -> writeInt(line.size); line.forEach(::writeFloat) }
            }
            return bytes.toByteArray()
        }
    }
}

/** A photo or a stamp, from a [file] of [Pictures]. */
class Picture(val file: File) : Thing() {
    private val bitmap = BitmapFactory.decodeFile(file.path)!!.apply { setHasMipMap(true) } // It is often much smaller on the screen.
    override val width = bitmap.width.toFloat()
    override val height = bitmap.height.toFloat()

    override fun onDraw(canvas: Canvas, color: Int) = canvas.drawBitmap(bitmap, null, RectF(0f, 0f, width, height), Paint(Paint.FILTER_BITMAP_FLAG))
}

/** Marker over some text, a line [UNDER] or [THROUGH] it, or a black box that [HIDES] it, as [style] says. The [boxes] start at 0, 0, and one unit is a point. */
class Highlight(val boxes: List<RectF>, val style: Int = OVER) : Thing() {
    private val paint = Paint().apply { if (this@Highlight.style == OVER) xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY) } // The text stays black.
    override val width = boxes.maxOf { it.right }
    override val height = boxes.maxOf { it.bottom }

    override fun onDraw(canvas: Canvas, color: Int) {
        paint.color = color
        for (box in boxes) {
            // The same numbers are in teaspoon.c.
            val wide = min(box.height() / 16, 2f)
            when (style) {
                OVER, HIDES -> canvas.drawRect(box, paint)
                UNDER -> canvas.drawRect(box.left, box.bottom - wide, box.right, box.bottom, paint)
                else -> (box.top + box.height() * 0.57f).let { canvas.drawRect(box.left, it - wide / 2, box.right, it + wide / 2, paint) }
            }
        }
    }

    companion object {
        const val OVER = 0
        const val UNDER = 1
        const val THROUGH = 2

        /** On save, the page becomes a picture, so what is below the box is not in the new file. See [Page.hides]. */
        const val HIDES = 3

        /** [boxes] are in points from the top left corner of the page. */
        fun on(boxes: List<RectF>, color: Int, style: Int): Mark {
            // A letter can be bigger than its box, and a black box must not leave a part of it.
            val large = if (style == HIDES) boxes.map { RectF(it).apply { inset(-1f, -min(it.height() * 0.1f, 2f)) } } else boxes
            val all = RectF(large[0]).apply { large.forEach(::union) }
            val thing = Highlight(large.map { RectF(it).apply { offset(-all.left, -all.top) } }, style)
            return Mark(thing, all.centerX(), all.centerY(), 1f, 0, color)
        }
    }
}

/** Pale text from corner to corner of a page of [width] by [height] points. */
class Watermark(val text: String, override val width: Float, override val height: Float) : Thing() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        textSize = 100f
        // As long as most of the page, but a short text must not get huge.
        textSize = min(100 * 0.75f * hypot(width, height) / measureText(text), min(width, height) / 5)
    }

    override fun onDraw(canvas: Canvas, color: Int) {
        paint.color = color
        canvas.save()
        canvas.rotate(-Math.toDegrees(atan2(height, width).toDouble()).toFloat(), width / 2, height / 2)
        canvas.drawText(text, width / 2, height / 2 - (paint.ascent() + paint.descent()) / 2, paint)
        canvas.restore()
    }

    companion object {
        const val COLOR = 0x40606060

        /** [size] is the size of the page before its [turns]. The text reads from left to right as you see the page now. */
        fun on(size: SizeF, turns: Int, text: String): Mark {
            val sideways = turns % 2 == 1
            val thing = Watermark(text, if (sideways) size.height else size.width, if (sideways) size.width else size.height)
            return Mark(thing, size.width / 2, size.height / 2, 1f, (-turns).mod(4), COLOR)
        }
    }
}

/** It belongs to its place on the page, so you cannot move it or change its size. */
val Thing.fixed get() = this is Highlight || this is Watermark

/** Where the number of a page goes. */
enum class Corner(val label: Int) { MIDDLE(R.string.number_middle), RIGHT(R.string.number_right), TOP(R.string.number_top) }

/** The [number] of a page, near its edge as you see the page now. [size] is the size before its [turns]. */
fun numberOn(size: SizeF, turns: Int, number: Int, corner: Corner): Mark {
    val sideways = turns % 2 == 1
    val wide = if (sideways) size.height else size.width
    val high = if (sideways) size.width else size.height
    val unit = min(wide, high) / 595 // As on A4.
    val words = Words(number.toString(), Float.MAX_VALUE)
    val scale = 11 / Words.SIZE * unit
    val edge = 28 * unit
    val (x, y) = turnStep(
        if (corner == Corner.MIDDLE) 0f else wide / 2 - edge - words.width * scale / 2,
        if (corner == Corner.TOP) edge - high / 2 else high / 2 - edge, -turns
    )
    return Mark(words, size.width / 2 + x, size.height / 2 + y, scale, (-turns).mod(4), Color.BLACK)
}

/** A line that you drew with a pen of [wide] units. [points] hold an x and a y for each point and start at 0, 0. */
class Line(val points: FloatArray, val wide: Float) : Thing() {
    private val pen = pen(wide)
    private val path = Path().apply { addLine(points); offset(wide / 2, wide / 2) }
    override val width = points.filterIndexed { i, _ -> i % 2 == 0 }.max() + wide
    override val height = points.filterIndexed { i, _ -> i % 2 == 1 }.max() + wide

    override fun onDraw(canvas: Canvas, color: Int) {
        pen.color = color
        canvas.drawPath(path, pen)
    }

    /** How far this place is from the line, both in units. */
    fun away(x: Float, y: Float): Float {
        val inX = x - wide / 2
        val inY = y - wide / 2
        return points.indices.step(2).minOf { i ->
            val before = max(0, i - 2)
            val fromX = points[before]
            val fromY = points[before + 1]
            val stepX = points[i] - fromX
            val stepY = points[i + 1] - fromY
            val long = stepX * stepX + stepY * stepY
            val part = if (long == 0f) 0f else (((inX - fromX) * stepX + (inY - fromY) * stepY) / long).coerceIn(0f, 1f)
            hypot(inX - fromX - part * stepX, inY - fromY - part * stepY)
        }
    }

    companion object {
        /** [points] are in points from the top left corner of the page. */
        fun on(points: FloatArray, wide: Float, color: Int): Mark {
            val left = points.filterIndexed { i, _ -> i % 2 == 0 }.min()
            val top = points.filterIndexed { i, _ -> i % 2 == 1 }.min()
            val thing = Line(FloatArray(points.size) { points[it] - if (it % 2 == 0) left else top }, wide)
            return Mark(thing, left + (thing.width - wide) / 2, top + (thing.height - wide) / 2, 1f, 0, color)
        }
    }
}

fun pen(wide: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
    style = Paint.Style.STROKE
    strokeWidth = wide
    strokeCap = Paint.Cap.ROUND
    strokeJoin = Paint.Join.ROUND
}

/** Makes one box of the [words] that are next to each other on a line. */
fun joined(words: List<RectF>): List<RectF> {
    val lines = ArrayList<RectF>()
    for (word in words) {
        val last = lines.lastOrNull()
        val high = min(last?.height() ?: 0f, word.height())
        if (last != null && min(last.bottom, word.bottom) - max(last.top, word.top) > high / 2 && word.left - last.right < 2 * high && last.left - word.right < 2 * high) last.union(word)
        else lines += RectF(word)
    }
    // Lines that touch would get a dark stripe between them, because the marker goes over it twice.
    for ((above, below) in lines.zipWithNext()) {
        val over = above.bottom - below.top
        if (over > 0 && over < min(above.height(), below.height()) / 2 && above.left < below.right && below.left < above.right) {
            above.bottom -= over / 2
            below.top = above.bottom
        }
    }
    return lines
}

/** Adds a line through the [points] without sharp corners. A tap is a dot. */
fun Path.addLine(points: FloatArray) {
    moveTo(points[0], points[1])
    for (i in 2 until points.size - 1 step 2) quadTo(points[i - 2], points[i - 1], (points[i - 2] + points[i]) / 2, (points[i - 1] + points[i + 1]) / 2)
    lineTo(points[points.size - 2] + if (points.size == 2) 0.01f else 0f, points[points.size - 1])
}

/**
 * A [thing] on a page. [x] and [y] are its middle in points from the top left corner of the page, before
 * the turns that you gave the page. One unit of the thing is [scale] points.
 */
data class Mark(val thing: Thing, val x: Float, val y: Float, val scale: Float, val turns: Int, val color: Int) {
    val box: RectF
        get() {
            val across = (if (turns % 2 == 0) thing.width else thing.height) * scale / 2
            val down = (if (turns % 2 == 0) thing.height else thing.width) * scale / 2
            return RectF(x - across, y - down, x + across, y + down)
        }

    fun draw(canvas: Canvas) {
        canvas.save()
        canvas.translate(x, y)
        canvas.rotate(90f * turns)
        canvas.scale(scale, scale)
        canvas.translate(-thing.width / 2, -thing.height / 2)
        thing.draw(canvas, color)
        canvas.restore()
    }
}

/** The marks of all pages and the changes of their text, for when Android ends the activity. A signature that you used many times is in it once. */
fun marksToBytes(pages: List<Page>): ByteArray {
    val bytes = ByteArrayOutputStream()
    val things = pages.flatMap { page -> page.marks.map { it.thing } }.distinct()
    DataOutputStream(bytes).run {
        writeInt(things.size)
        for (thing in things) when (thing) {
            is Words -> {
                writeByte(0)
                writeUTF(thing.text)
                writeFloat(thing.wrap)
                writeInt(thing.font)
            }
            is Signature -> {
                writeByte(1)
                writeInt(thing.bytes.size)
                write(thing.bytes)
            }
            is Highlight -> {
                writeByte(2)
                writeInt(thing.style)
                writeInt(thing.boxes.size)
                for (box in thing.boxes) listOf(box.left, box.top, box.right, box.bottom).forEach(::writeFloat)
            }
            is Picture -> { // Only its name, because Android ends the app if this gets too big.
                writeByte(4)
                writeUTF(thing.file.path)
            }
            is Watermark -> {
                writeByte(5)
                writeUTF(thing.text)
                writeFloat(thing.width)
                writeFloat(thing.height)
            }
            is Line -> {
                // Android ends the app if this gets too big, so a number takes 2 bytes and not 4.
                val unit = max(thing.width, thing.height) / 0xFFFF
                writeByte(3)
                writeFloat(thing.wide)
                writeFloat(unit)
                writeInt(thing.points.size)
                thing.points.forEach { writeShort((it / unit).roundToInt()) }
            }
        }
        writeInt(pages.sumOf { it.edits.size })
        for (page in pages) for (edit in page.edits) {
            writeInt(page.id)
            writeInt(edit.show)
            writeFloat(edit.squeeze)
            writeInt(edit.array.length)
            writeBytes(edit.array)
        }
        for (page in pages) for (mark in page.marks) {
            listOf(page.id, things.indexOf(mark.thing), mark.turns, mark.color).forEach(::writeInt)
            listOf(mark.x, mark.y, mark.scale).forEach(::writeFloat)
        }
    }
    return bytes.toByteArray()
}

/** Puts the marks and the changes back on their pages. */
fun marksFromBytes(bytes: ByteArray, pages: List<Page>): List<Page> = DataInputStream(ByteArrayInputStream(bytes)).run {
    val things = List(readInt()) {
        when (readByte().toInt()) {
            0 -> Words(readUTF(), readFloat(), readInt())
            1 -> Signature(ByteArray(readInt()).also(::readFully))
            2 -> readInt().let { style -> Highlight(List(readInt()) { RectF(readFloat(), readFloat(), readFloat(), readFloat()) }, style) }
            5 -> Watermark(readUTF(), readFloat(), readFloat())
            4 -> File(readUTF()).takeIf { it.exists() }?.let(::Picture)
            else -> {
                val wide = readFloat()
                val unit = readFloat()
                Line(FloatArray(readInt()) { readUnsignedShort() * unit }, wide)
            }
        }
    }
    val edits = List(readInt()) { readInt() to readInt().let { show -> readFloat().let { TextEdit(show, String(ByteArray(readInt()).also(::readFully)), it) } } }
    val marks = HashMap<Int, List<Mark>>()
    while (available() > 0) {
        val id = readInt()
        val thing = things[readInt()]
        val turns = readInt()
        val color = readInt()
        val x = readFloat()
        val y = readFloat()
        val scale = readFloat()
        if (thing != null) marks[id] = marks[id].orEmpty() + Mark(thing, x, y, scale, turns, color)
    }
    pages.map { page -> page.copy(marks = marks[page.id].orEmpty(), edits = edits.filter { it.first == page.id }.map { it.second }) }
}

/** A quarter turn to the right, [times] times, of a step on the page. */
fun turnStep(x: Float, y: Float, times: Int): Pair<Float, Float> = when (times.mod(4)) {
    1 -> -y to x
    2 -> -x to -y
    3 -> y to -x
    else -> x to y
}
