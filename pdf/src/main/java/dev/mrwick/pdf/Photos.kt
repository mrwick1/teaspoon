package dev.mrwick.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import kotlin.math.abs

/**
 * Finds the photos in [boxes], from Pdfium.pictureBoxes. [page] is the picture of the whole page. The result goes from 0
 * to 1 across the page. A scan or a drawing on white is not a photo, because it is mostly paper. An icon
 * is not a photo either.
 */
fun photos(boxes: FloatArray, page: Bitmap): List<RectF> {
    val all = ArrayList<RectF>()
    for (i in boxes.indices step 4) {
        val box = RectF(boxes[i], boxes[i + 1], boxes[i + 2], boxes[i + 3])
        // Some PDFs cut one photo into strips. A strip of white sky alone looks like paper.
        val last = all.lastOrNull()
        val down = last != null && near(last.left, box.left) && near(last.right, box.right) && touch(last.top, last.bottom, box.top, box.bottom)
        val across = last != null && near(last.top, box.top) && near(last.bottom, box.bottom) && touch(last.left, last.right, box.left, box.right)
        if (down || across) last!!.union(box) else all += box
    }
    return all.filter { it.width() * it.height() > SMALL && !isPaper(it, page) }
}

private const val SMALL = 0.002f // An icon of 1 cm on A4. Thousands of these would make the scroll slow.
private const val CLOSE = 0.002f // About one point on a page.

private fun near(a: Float, b: Float) = abs(a - b) < CLOSE

private fun touch(from: Float, to: Float, otherFrom: Float, otherTo: Float) = otherFrom < to + CLOSE && from < otherTo + CLOSE

/** True if at least half of [box] is light and has almost no color. */
private fun isPaper(box: RectF, page: Bitmap): Boolean {
    val steps = 24
    var light = 0
    for (row in 0 until steps) for (column in 0 until steps) {
        val x = (box.left + box.width() * (column + 0.5f) / steps) * page.width
        val y = (box.top + box.height() * (row + 0.5f) / steps) * page.height
        val color = page.getPixel(x.toInt().coerceIn(0, page.width - 1), y.toInt().coerceIn(0, page.height - 1))
        val parts = intArrayOf(Color.red(color), Color.green(color), Color.blue(color))
        if (parts.min() > 150 && parts.max() - parts.min() < 50) light++
    }
    return light * 2 >= steps * steps
}
