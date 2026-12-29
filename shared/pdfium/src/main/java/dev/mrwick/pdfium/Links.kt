package dev.mrwick.pdfium

import android.graphics.RectF

/**
 * A link on a page. It goes to an [address] outside, or if that is null to a [place] in the document: the number of the page,
 * plus how far down that page. The [boxes] go from 0 to 1 across the page.
 */
class Link(val address: String?, val place: Float, val boxes: List<RectF>)

/** The links on page [index]. If two of them are at the same spot, the first one counts. */
fun Pdfium.links(doc: Long, index: Int): List<Link> {
    val (addresses, numbers) = linksOf(doc, index) ?: return emptyList()
    numbers as FloatArray
    val boxes = numbers.indices.step(6).groupBy { numbers[it].toInt() }
    return (addresses as Array<*>).mapIndexedNotNull { i, address ->
        val own = boxes[i] ?: return@mapIndexedNotNull null
        Link(address as String?, numbers[own[0] + 1], own.map { RectF(numbers[it + 2], numbers[it + 3], numbers[it + 4], numbers[it + 5]) })
    }
}

/** A line of the table of contents. The first [level] is 0. For [place], see [Link]. */
class Chapter(val title: String, val level: Int, val place: Float)

/** The table of contents that is in the file. Many files have none. */
fun Pdfium.contents(doc: Long): List<Chapter> {
    val (titles, numbers) = contentsOf(doc) ?: return emptyList()
    numbers as FloatArray
    return List(numbers.size / 2) { Chapter(((titles as Array<*>)[it] as String).trim(), numbers[it * 2].toInt(), numbers[it * 2 + 1]) }
}
