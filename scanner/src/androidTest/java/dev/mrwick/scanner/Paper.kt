package dev.mrwick.scanner

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import dev.mrwick.photos.matrix
import dev.mrwick.photos.turned
import java.io.File
import java.util.Random

/** The corners of the paper in [paperPhoto], from 0 to 1. */
val PAPER = floatArrayOf(0.2f, 0.12f, 0.83f, 0.17f, 0.9f, 0.88f, 0.1f, 0.9f)

/** A page of text with a red box at the top left and a blue one at the bottom right. */
fun paper(): Bitmap {
    val page = Bitmap.createBitmap(1240, 1754, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(page)
    canvas.drawColor(Color.rgb(235, 233, 226))
    val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 40, 45); textSize = 34f }
    for (line in 0 until 28) canvas.drawText("Line $line of a letter that a person wants to keep for a long time.", 110f, 260f + line * 46, ink)
    canvas.drawRect(20f, 20f, 200f, 200f, Paint().apply { color = Color.RED })
    canvas.drawRect(1040f, 1554f, 1220f, 1734f, Paint().apply { color = Color.BLUE })
    return page
}

/**
 * [paper] on a dark table, with a shadow and some noise, as a phone camera sees it. [blur] makes it less sharp.
 * [width] is the width of the photo, and its height is 4/3 of that. [table] draws the table. [softShadow] puts a thin shadow around the paper.
 */
fun paperPhoto(
    corners: FloatArray = PAPER, blur: Int = 1, width: Int = 2250, softShadow: Boolean = false, page: Bitmap = paper(),
    table: (Canvas, Int, Int) -> Unit = { canvas, _, _ -> canvas.drawColor(Color.rgb(92, 70, 54)) },
): Bitmap {
    val height = width * 4 / 3
    val photo = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(photo)
    table(canvas, width, height)
    val to = FloatArray(8) { corners[it] * if (it % 2 == 0) width else height }
    if (softShadow) {
        val path = Path().apply { for (i in 0..3) (if (i == 0) ::moveTo else ::lineTo)(to[i * 2] + width / 150f, to[i * 2 + 1] + width / 110f); close() }
        canvas.drawPath(path, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x70000000; maskFilter = BlurMaskFilter(width / 70f, BlurMaskFilter.Blur.NORMAL) })
    }
    canvas.drawBitmap(page, matrix(turned(0, page.width.toFloat(), page.height.toFloat()), to), Paint(Paint.FILTER_BITMAP_FLAG))
    page.recycle()
    val shadow = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), 0x00000000, 0x70000000, Shader.TileMode.CLAMP)
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint().apply { shader = shadow })
    if (blur > 1) { // Smaller and big again, twice, takes away the detail.
        val small = Bitmap.createScaledBitmap(photo, width / blur, height / blur, true)
        canvas.drawBitmap(small, null, RectF(0f, 0f, width.toFloat(), height.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        small.recycle()
    }
    val random = Random(1)
    val line = IntArray(width)
    for (y in 0 until height) {
        photo.getPixels(line, 0, width, 0, y, width, 1)
        for (x in line.indices) {
            val more = random.nextInt(13) - 6
            val c = line[x]
            line[x] = Color.rgb((Color.red(c) + more).coerceIn(0, 255), (Color.green(c) + more).coerceIn(0, 255), (Color.blue(c) + more).coerceIn(0, 255))
        }
        photo.setPixels(line, 0, width, 0, y, width, 1)
    }
    return photo
}

/** Also frees the memory, because a phone with 1 GB ends the test if it has many of these. */
fun Bitmap.saveTo(file: File): File {
    file.outputStream().use { compress(Bitmap.CompressFormat.JPEG, 90, it) }
    recycle()
    return file
}

/** A table of wood: boards with a dark gap between them. [tilt] turns the boards, in degrees. */
fun boards(tilt: Float): (Canvas, Int, Int) -> Unit = { canvas, width, height ->
    canvas.save()
    canvas.rotate(tilt, width / 2f, height / 2f)
    val paint = Paint()
    val board = height / 20f
    var y = -height.toFloat()
    var i = 0
    while (y < 2f * height) {
        paint.color = if (i++ % 2 == 0) Color.rgb(120, 84, 52) else Color.rgb(96, 66, 42)
        canvas.drawRect(-width.toFloat(), y, 2f * width, y + board, paint)
        paint.color = Color.rgb(40, 28, 20)
        canvas.drawRect(-width.toFloat(), y, 2f * width, y + 3f, paint)
        y += board
    }
    canvas.restore()
}
