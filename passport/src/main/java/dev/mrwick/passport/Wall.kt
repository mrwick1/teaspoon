package dev.mrwick.passport

import android.graphics.Bitmap
import android.graphics.Color
import dev.mrwick.photos.light
import kotlin.math.max

enum class Wall { GOOD, DARK, UNEVEN, COLORED }

/** Looks at the wall next to the head: the left and the right edge of the photo, from the top to about the ears. A guess, so only use it for a hint. */
fun wallOf(photo: Bitmap, crop: Crop): Wall {
    val step = max(1f, crop.width / 200)
    val lights = mutableListOf<Int>()
    var color = 0L
    var dots = 0
    for (side in listOf(0f, 0.93f)) for (part in 0 until PARTS) {
        var sum = 0L
        var count = 0
        var y = crop.top + crop.height * 0.5f * part / PARTS
        while (y < crop.top + crop.height * 0.5f * (part + 1) / PARTS) {
            var x = crop.left + crop.width * side
            while (x < crop.left + crop.width * (side + 0.07f)) {
                val dot = photo.getPixel(x.toInt().coerceIn(0, photo.width - 1), y.toInt().coerceIn(0, photo.height - 1))
                sum += light(dot)
                color += maxOf(Color.red(dot), Color.green(dot), Color.blue(dot)) - minOf(Color.red(dot), Color.green(dot), Color.blue(dot))
                count++
                dots++
                x += step
            }
            y += step
        }
        lights += (sum / max(1, count)).toInt()
    }
    return when {
        lights.average() < 130 -> Wall.DARK
        lights.max() - lights.min() > 70 -> Wall.UNEVEN
        color / max(1, dots) > 45 -> Wall.COLORED
        else -> Wall.GOOD
    }
}

private const val PARTS = 4
