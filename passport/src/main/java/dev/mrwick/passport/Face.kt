package dev.mrwick.passport

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.media.FaceDetector
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

// How far it is from the middle of the eyes, in distances between the eyes. See decision 43 for how we measured this.
private const val TO_CROWN = 1.66f
private const val TO_CHIN = 1.81f

/** Where a head is, from 0 to 1 across the photo. [crown] is the top of the hair. The [chin] is a guess from the eyes, so a person must check it. */
class Face(val middle: Float, val eyes: Float, val crown: Float, val chin: Float)

/** Finds the biggest face, with the part that Android has had since its first version. Null if there is none. */
fun findFace(photo: Bitmap): Face? {
    val scale = min(1f, 480f / max(photo.width, photo.height)) // More dots find no more faces, and take longer.
    val width = max(2, (photo.width * scale).toInt() / 2 * 2) // It takes only an even width.
    val height = max(2, (photo.height * scale).toInt())
    val small = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565) // And only this format.
    Canvas(small).run {
        scale(width / photo.width.toFloat(), height / photo.height.toFloat())
        drawBitmap(photo, 0f, 0f, Paint(Paint.FILTER_BITMAP_FLAG))
    }
    val found = arrayOfNulls<FaceDetector.Face>(4)
    val count = FaceDetector(width, height, found.size).findFaces(small, found)
    val face = found.take(count).filterNotNull().maxByOrNull { it.eyesDistance() }
    val eyes = PointF().also { face?.getMidPoint(it) }
    val apart = face?.eyesDistance() ?: 0f
    val crown = if (face == null) 0f else crown(small, eyes, apart) ?: (eyes.y - TO_CROWN * apart)
    small.recycle()
    return if (face == null) null else Face(eyes.x / width, eyes.y / height, crown / height, (eyes.y + TO_CHIN * apart) / height)
}

/** The row where the hair starts. From the top down, it is the first one where the middle has another color than the wall on both sides. */
private fun crown(photo: Bitmap, eyes: PointF, apart: Float): Float? {
    fun color(y: Int, from: Float, to: Float): IntArray? {
        val xs = max(0, from.toInt())..min(photo.width - 1, to.toInt())
        if (xs.isEmpty()) return null
        val sum = IntArray(3)
        for (x in xs) photo.getPixel(x, y).let { sum[0] += Color.red(it); sum[1] += Color.green(it); sum[2] += Color.blue(it) }
        return IntArray(3) { sum[it] / xs.count() }
    }
    fun isHair(y: Int): Boolean {
        val middle = color(y, eyes.x - apart * 0.25f, eyes.x + apart * 0.25f) ?: return false
        val walls = listOfNotNull(color(y, eyes.x - apart * 1.9f, eyes.x - apart * 1.5f), color(y, eyes.x + apart * 1.5f, eyes.x + apart * 1.9f))
        return walls.isNotEmpty() && walls.all { wall -> (0..2).maxOf { abs(wall[it] - middle[it]) } > 24 }
    }
    val rows = max(0, (eyes.y - apart * 2.8f).toInt())..(eyes.y - apart * 1.2f).toInt()
    val first = rows.firstOrNull { y -> (y..min(y + 2, rows.last)).all(::isHair) } ?: return null
    return if (first == rows.first && first > 0) null else first.toFloat() // The wall is not plain, so this says nothing.
}
