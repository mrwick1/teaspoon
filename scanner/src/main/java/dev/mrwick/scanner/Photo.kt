package dev.mrwick.scanner

import android.graphics.Bitmap
import dev.mrwick.pdfium.light
import kotlin.math.abs
import kotlin.math.max

enum class Side { LEFT, TOP, RIGHT, BOTTOM }

/** What may be wrong with a photo. [cut] has the sides where the paper goes out of the photo. */
class Findings(val blurry: Boolean, val cut: Set<Side>)

/** A guess, so only use it for a hint. [photo] is the whole photo with about a million dots. */
fun look(photo: Bitmap): Findings {
    val w = photo.width
    val h = photo.height
    val colors = IntArray(w * h)
    photo.getPixels(colors, 0, w, 0, 0, w, h)
    val light = IntArray(w * h) { light(colors[it]) }
    return Findings(sharpness(light, w, h) < SHARP, cutSides(light, w, h))
}

const val SHARP = 0.77f

/**
 * Makes the photo more blurry and measures how much detail that takes away. A sharp photo loses a lot,
 * and a blurry one has little to lose. From 0 to 1. Only counts places with strong edges, such as text.
 */
fun sharpness(light: IntArray, w: Int, h: Int): Float {
    var before = 0L
    var lost = 0L
    val reach = 4
    fun measure(count: Int, length: Int, at: (Int, Int) -> Int) {
        for (row in 0 until count step 2) {
            var sum = (0..2 * reach).sumOf { light[at(row, it)] }
            var last = sum
            for (i in reach + 1 until length - reach) {
                sum += light[at(row, i + reach)] - light[at(row, i - reach - 1)]
                val detail = abs(light[at(row, i)] - light[at(row, i - 1)])
                if (detail > 12) {
                    before += detail
                    lost += max(0, detail - abs(sum - last) / (2 * reach + 1))
                }
                last = sum
            }
        }
    }
    if (w <= 2 * reach + 1 || h <= 2 * reach + 1) return 1f
    measure(h, w) { row, i -> row * w + i }
    measure(w, h) { column, i -> i * w + column }
    // Almost no edges: an empty paper, or a very blurry one. An empty paper is rare.
    return if (before < w.toLong() * h / 50) 0f else lost.toFloat() / before
}

/** Paper is the bright part. It should not touch the border of the photo. */
private fun cutSides(light: IntArray, w: Int, h: Int): Set<Side> {
    val counts = IntArray(256)
    light.forEach { counts[it]++ }
    // The value that splits the dots best into dark and bright (Otsu).
    val all = light.sumOf { it.toLong() }.toDouble()
    var split = 0
    var best = 0.0
    var darkCount = 0
    var darkSum = 0.0
    var apart = 0.0
    for (value in 0..254) {
        darkCount += counts[value]
        darkSum += value.toDouble() * counts[value]
        val brightCount = light.size - darkCount
        if (darkCount == 0 || brightCount == 0) continue
        val between = (all - darkSum) / brightCount - darkSum / darkCount
        val score = between * between * darkCount * brightCount
        if (score > best) {
            best = score
            split = value
            apart = between
        }
    }
    if (apart < 40) return emptySet() // No clear difference between the paper and the table.
    fun paper(xs: IntRange, ys: IntRange): Float {
        var bright = 0
        for (y in ys) for (x in xs) if (light[y * w + x] > split) bright++
        return bright.toFloat() / (xs.count() * ys.count())
    }
    if (paper(w / 4..w * 3 / 4, h / 4..h * 3 / 4) < 0.5f) return emptySet() // The bright part is not a paper in the middle.
    val x = max(1, w / 100)
    val y = max(1, h / 100)
    return buildSet {
        if (paper(0 until x, 0 until h) > 0.15f) add(Side.LEFT)
        if (paper(0 until w, 0 until y) > 0.15f) add(Side.TOP)
        if (paper(w - x until w, 0 until h) > 0.15f) add(Side.RIGHT)
        if (paper(0 until w, h - y until h) > 0.15f) add(Side.BOTTOM)
    }
}
