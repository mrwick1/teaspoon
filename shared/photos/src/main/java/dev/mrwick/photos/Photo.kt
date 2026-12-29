package dev.mrwick.photos

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.Matrix
import android.graphics.Paint
import android.media.ExifInterface
import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val MOST_READ = 16_000_000 // Dots of the photo. More is too much for a weak phone.
private const val MOST_PAGE = 5_500_000 // Dots of the page. Enough for A4 at 230 dots per inch.

/** The corners of a square from 0 to 1: top left, top right, bottom right, bottom left. */
val WHOLE get() = floatArrayOf(0f, 0f, 1f, 0f, 1f, 1f, 0f, 1f)

/** Where each corner of the file goes, for each of the 8 ways to hold a camera. */
private val held = listOf("0123", "1032", "2301", "3210", "0321", "1230", "2103", "3012")

/** The corners of a box, but corner i is at place [places]\[i] of [WHOLE]. */
private fun corners(places: List<Int>, width: Float, height: Float) =
    FloatArray(8) { WHOLE[places[it / 2] * 2 + it % 2] * if (it % 2 == 0) width else height }

/** The corners of a box after [turns] quarter turns to the right. */
fun turned(turns: Int, width: Float, height: Float) = corners(List(4) { (it + turns) % 4 }, width, height)

/** Moves the four points of [from] to the points of [to]. */
fun matrix(from: FloatArray, to: FloatArray) = Matrix().apply { setPolyToPoly(from, 0, to, 0, 4) }

/** How you held the camera, from 1 to 8. Android does not turn a photo itself, of any type. */
internal fun turnOf(type: String?, open: () -> ExifInterface): Int {
    val turn = try {
        open().getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
    } catch (e: Exception) { // Older phones cannot read this from each type of file.
        if (type == "image/jpeg") throw e
        1
    }
    return if (turn in 1..8) turn else 1
}

/** A photo on the disk. [width] and [height] are the way that you see it. Throws if the file is not a photo. */
class Photo(private val file: File) {
    private val fileWidth: Int
    private val fileHeight: Int
    private val turn: Int
    val width: Int
    val height: Int

    init {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        check(bounds.outWidth > 0 && bounds.outHeight > 0)
        fileWidth = bounds.outWidth
        fileHeight = bounds.outHeight
        turn = turnOf(bounds.outMimeType) { ExifInterface(file.path) }
        width = if (turn > 4) fileHeight else fileWidth
        height = if (turn > 4) fileWidth else fileHeight
    }

    /** The part between the corners [cut], made flat, with at most [most] dots. The corners go from 0 to 1 across the photo. [paper] is the color behind its clear parts. */
    fun flat(cut: FloatArray, turns: Int, most: Int = MOST_PAGE, paper: Int = Color.WHITE): Bitmap {
        fun side(a: Int, b: Int) = hypot((cut[a * 2] - cut[b * 2]) * width, (cut[a * 2 + 1] - cut[b * 2 + 1]) * height)
        val across = max(max(side(0, 1), side(3, 2)), 1f)
        val down = max(max(side(0, 3), side(1, 2)), 1f)
        val scale = minOf(1f, sqrt(most / (across * down)))
        val w = max(1, (across * scale).roundToInt())
        val h = max(1, (down * scale).roundToInt())

        val options = BitmapFactory.Options()
        options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        options.inSampleSize = 1
        fun tooBig() = fileWidth.toLong() * fileHeight / options.inSampleSize / options.inSampleSize > MOST_READ
        while (tooBig() || scale * options.inSampleSize <= 0.5f) options.inSampleSize *= 2
        val from = BitmapFactory.decodeFile(file.path, options)!!

        // From the file to the photo as you see it, and then from the cut to the page.
        val all = matrix(corners(listOf(0, 1, 2, 3), from.width.toFloat(), from.height.toFloat()), corners(held[turn - 1].map { it - '0' }, 1f, 1f))
        val sideways = turns % 2 == 1
        val page = Bitmap.createBitmap(if (sideways) h else w, if (sideways) w else h, Bitmap.Config.ARGB_8888)
        all.postConcat(matrix(cut, turned(turns, page.width.toFloat(), page.height.toFloat())))
        page.eraseColor(paper)
        Canvas(page).drawBitmap(from, all, Paint(Paint.FILTER_BITMAP_FLAG))
        from.recycle()
        return page
    }
}

/** How bright a color is, from 0 to 255. */
fun light(color: Int) = (Color.red(color) * 77 + Color.green(color) * 150 + Color.blue(color) * 29) shr 8

/**
 * Makes the paper white and the text dark, also if a shadow lies on the paper. For this it finds how
 * bright the paper is in each part of the page, and compares each dot with that.
 */
fun blackAndWhite(page: Bitmap) {
    val step = max(8, max(page.width, page.height) / 48)
    val columns = (page.width + step - 1) / step
    val rows = (page.height + step - 1) / step
    val line = IntArray(page.width)
    var paper = Array(rows) { IntArray(columns) }
    val counts = Array(columns) { IntArray(256) }
    for (row in 0 until rows) {
        counts.forEach { it.fill(0) }
        val lines = row * step until minOf(page.height, (row + 1) * step)
        for (y in lines) {
            page.getPixels(line, 0, page.width, 0, y, page.width, 1)
            for (x in line.indices) counts[x / step][light(line[x])]++
        }
        for (column in 0 until columns) {
            // The paper is brighter than 9 of 10 dots. The brightest one can be a reflection.
            var left = minOf(step, page.width - column * step) * lines.count() / 10
            var value = 255
            while (value > 0 && left >= counts[column][value]) left -= counts[column][value--]
            paper[row][column] = value
        }
    }
    fun around(from: Array<IntArray>, combine: (List<Int>) -> Int) = Array(rows) { y ->
        IntArray(columns) { x ->
            combine((max(0, y - 1)..minOf(rows - 1, y + 1)).flatMap { row -> (max(0, x - 1)..minOf(columns - 1, x + 1)).map { from[row][it] } })
        }
    }
    // A thick letter can fill a whole part, so use the brightest part around it. Then make it smooth.
    repeat(2) { paper = around(paper) { it.max() } }
    repeat(2) { paper = around(paper) { it.average().toInt() } }

    for (y in 0 until page.height) {
        page.getPixels(line, 0, page.width, 0, y, page.width, 1)
        val down = ((y + 0.5f) / step - 0.5f).coerceIn(0f, rows - 1f)
        val above = paper[down.toInt()]
        val below = paper[minOf(rows - 1, down.toInt() + 1)]
        val part = down - down.toInt()
        for (x in line.indices) {
            val across = ((x + 0.5f) / step - 0.5f).coerceIn(0f, columns - 1f)
            val left = across.toInt()
            val right = minOf(columns - 1, left + 1)
            val a = above[left] + (above[right] - above[left]) * (across - left)
            val b = below[left] + (below[right] - below[left]) * (across - left)
            val white = max(a + (b - a) * part, 40f) // Without this, a dark part would turn into noise.
            val value = ((light(line[x]) / white - 0.3f) / 0.6f * 255).toInt().coerceIn(0, 255)
            line[x] = Color.rgb(value, value, value)
        }
        page.setPixels(line, 0, page.width, 0, y, page.width, 1)
    }
}
