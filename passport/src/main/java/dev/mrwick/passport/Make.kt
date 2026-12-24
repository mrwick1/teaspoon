package dev.mrwick.passport

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import dev.mrwick.photos.Photo
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/** The part [corners] of [photo] in exactly the dots of [size]. It only cuts and resizes. Slow. */
fun cut(photo: Photo, corners: FloatArray, size: Size): Bitmap {
    val part = photo.flat(corners, 0, size.width * size.height * 4) // Twice as wide first, because a resize to less than half skips dots.
    val made = Bitmap.createScaledBitmap(part, size.width, size.height, true)
    if (made !== part) part.recycle()
    return made
}

/** Writes a JPEG of at most [most] bytes and at least [least]. Returns false if that is not possible. The file says how big the photo is on paper. */
fun writeJpeg(photo: Bitmap, to: File, dotsPerInch: Int, most: Int = Int.MAX_VALUE, least: Int = 0): Boolean {
    val bytes = ByteArrayOutputStream()
    fun size(quality: Int): Int {
        bytes.reset()
        check(photo.compress(Bitmap.CompressFormat.JPEG, quality, bytes))
        return bytes.size()
    }
    var best: ByteArray? = null
    var low = 40
    var high = if (least > 0) 100 else 95
    if (size(high) <= most) best = bytes.toByteArray()
    else while (low <= high) {
        val quality = (low + high) / 2
        if (size(quality) <= most) {
            best = bytes.toByteArray()
            low = quality + 1
        } else high = quality - 1
    }
    val jpeg = best ?: return false
    if (String(jpeg, 6, 4, Charsets.ISO_8859_1) == "JFIF") {
        jpeg[13] = 1 // The next two numbers are dots per inch.
        for (at in listOf(14, 16)) {
            jpeg[at] = (dotsPerInch shr 8).toByte()
            jpeg[at + 1] = dotsPerInch.toByte()
        }
    }
    to.outputStream().use { out ->
        out.write(jpeg, 0, jpeg.size - 2)
        // A plain photo can be too small for a form that wants a least size. A comment in the file makes it bigger and does not change the picture.
        val room = least - jpeg.size
        if (room > 0) out.write(byteArrayOf(-1, 0xFE.toByte(), ((room + 2) shr 8).toByte(), (room + 2).toByte()) + ByteArray(room) { ' '.code.toByte() })
        out.write(jpeg, jpeg.size - 2, 2)
    }
    return true
}

/** Paper that a print shop has, in mm. */
enum class Paper(val wide: Float, val high: Float) { PHOTO(101.6f, 152.4f), A4(210f, 297f) }

private const val EDGE = 4f // A printer can cut off a bit at the edge of the paper.
private const val GAP = 1f // Then 8 photos of 35 by 45 mm fit on 4 by 6 inches.
private const val DOTS_PER_MM = 300 / MM_PER_INCH

/** Where each photo is on the paper, in mm. The paper can lie on its side, if more photos fit then. */
class Sheet(size: Size, paper: Paper) {
    val wide: Float
    val high: Float
    val places: List<RectF>

    init {
        fun fit(length: Float, photo: Float) = ((length - 2 * EDGE + GAP) / (photo + GAP)).toInt()
        fun count(wide: Float, high: Float) = fit(wide, size.wide) * fit(high, size.high)
        val turn = count(paper.high, paper.wide) > count(paper.wide, paper.high)
        wide = if (turn) paper.high else paper.wide
        high = if (turn) paper.wide else paper.high
        val columns = fit(wide, size.wide)
        val rows = fit(high, size.high)
        val left = (wide - columns * (size.wide + GAP) + GAP) / 2
        val top = (high - rows * (size.high + GAP) + GAP) / 2
        places = List(columns * rows) {
            val x = left + it % columns * (size.wide + GAP)
            val y = top + it / columns * (size.high + GAP)
            RectF(x, y, x + size.wide, y + size.high)
        }
    }
}

/** The paper with copies of [photo], and a thin line around each one that shows where to cut. Slow. */
fun draw(sheet: Sheet, photo: Bitmap): Bitmap {
    val page = Bitmap.createBitmap((sheet.wide * DOTS_PER_MM).roundToInt(), (sheet.high * DOTS_PER_MM).roundToInt(), Bitmap.Config.ARGB_8888)
    page.eraseColor(Color.WHITE)
    val canvas = Canvas(page)
    val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    val line = Paint().apply { color = 0xFFB4BBC1.toInt() }
    for (place in sheet.places) {
        val on = RectF(place.left * DOTS_PER_MM, place.top * DOTS_PER_MM, place.right * DOTS_PER_MM, place.bottom * DOTS_PER_MM)
        canvas.drawRect(RectF(on).apply { inset(-2f, -2f) }, line)
        canvas.drawBitmap(photo, null, on, smooth)
    }
    return page
}
