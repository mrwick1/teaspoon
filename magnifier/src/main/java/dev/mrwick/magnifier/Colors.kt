package dev.mrwick.magnifier

import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint

private const val CONTRAST = 2.5f
private const val MIDDLE = 128f

/** The ways to show the picture. [paper] and [ink] are what dark print on light paper turns into. */
enum class Colors(val label: Int, val paper: Int, val ink: Int) {
    NORMAL(R.string.color_normal, 0, 0),
    BLACK_ON_WHITE(R.string.color_black_on_white, Color.WHITE, Color.BLACK),
    WHITE_ON_BLACK(R.string.color_white_on_black, Color.BLACK, Color.WHITE),
    YELLOW_ON_BLACK(R.string.color_yellow_on_black, Color.BLACK, Color.YELLOW);

    /** Draws the picture in these colors, or as it is without a paint. */
    val paint = if (paper == ink) null else Paint(Paint.FILTER_BITMAP_FLAG).also { it.colorFilter = ColorMatrixColorFilter(matrix()) }

    /** Each color goes from [ink] for a dark dot to [paper] for a light dot, with more contrast around the middle. */
    private fun matrix() = ColorMatrix(listOf<(Int) -> Int>(Color::red, Color::green, Color::blue).flatMap { part ->
        val from = part(ink)
        val by = (part(paper) - from) / 255f * CONTRAST
        listOf(0.299f * by, 0.587f * by, 0.114f * by, 0f, if (by == 0f) from.toFloat() else 127.5f - by * MIDDLE)
    }.toFloatArray() + floatArrayOf(0f, 0f, 0f, 1f, 0f))
}
