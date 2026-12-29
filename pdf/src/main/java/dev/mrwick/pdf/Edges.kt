package dev.mrwick.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF

private const val SPACE = 0.02f // What stays white around the text, as a part of the width.
private const val LEAST = 0.6f // With less, a page with one short line would get huge letters.

val WHOLE_PAGE = RectF(0f, 0f, 1f, 1f)

/** The part of a page without its white edges. The numbers go from 0 to 1 across the page. [page] is a small picture of it. */
fun withoutEdges(page: Bitmap): RectF {
    val row = IntArray(page.width)
    var left = page.width
    var right = -1
    var top = -1
    var bottom = -1
    for (y in 0 until page.height) {
        page.getPixels(row, 0, page.width, 0, y, page.width, 1)
        val first = row.indexOfFirst(::isInk)
        if (first < 0) continue
        if (top < 0) top = y
        bottom = y
        left = minOf(left, first)
        right = maxOf(right, row.indexOfLast(::isInk))
    }
    if (right < 0) return WHOLE_PAGE
    val down = SPACE * page.width / page.height
    val part = RectF(
        (left.toFloat() / page.width - SPACE).coerceAtLeast(0f), (top.toFloat() / page.height - down).coerceAtLeast(0f),
        ((right + 1f) / page.width + SPACE).coerceAtMost(1f), ((bottom + 1f) / page.height + down).coerceAtMost(1f)
    )
    if (part.width() < LEAST) {
        part.left = (part.centerX() - LEAST / 2).coerceIn(0f, 1 - LEAST)
        part.right = part.left + LEAST
    }
    return part
}

/** The paper of a scan is not really white. */
private fun isInk(color: Int) = minOf(Color.red(color), Color.green(color), Color.blue(color)) < 215
