package dev.mrwick.pdfium

/** A part of a page to read aloud. The numbers go from 0 to 1 across the page. */
class Paragraph(var text: String, var left: Float, var top: Float, var right: Float, var bottom: Float)

private const val BULLETS = "•◦▪‣●○■–"

/**
 * Joins the lines from [Pdfium.text] into paragraphs. A PDF does not say where a paragraph starts, so this looks at
 * the space between the lines, their size and where they end. The order stays as it is in the file.
 */
fun paragraphs(page: Array<Any>?): List<Paragraph> {
    page ?: return emptyList()
    val boxes = page[1] as FloatArray
    val lines = (page[0] as String).split('\n').dropLast(1).mapIndexed { i, text ->
        Paragraph(text, boxes[i * 4], boxes[i * 4 + 1], boxes[i * 4 + 2], boxes[i * 4 + 3])
    }.filter { it.right > 0 && it.left < 1 && it.bottom > 0 && it.top < 1 } // Nobody can see the others.
    // The usual space between two lines, as a part of the line height. It is large in a text with double spacing.
    val usual = lines.zipWithNext { a, b -> (b.top - a.bottom) / (a.bottom - a.top) }
        .filter { it in -0.5f..1.5f }.sorted().let { if (it.isEmpty()) 0f else it[it.size / 2] }
    val found = ArrayList<Paragraph>()
    var last: Paragraph? = null
    for (line in lines) {
        val into = found.lastOrNull()
        if (into == null || startsNew(line, last!!, into, usual)) {
            found += Paragraph(line.text, line.left, line.top, line.right, line.bottom)
        } else {
            into.text += line.text
            into.left = minOf(into.left, line.left)
            into.top = minOf(into.top, line.top)
            into.right = maxOf(into.right, line.right)
            into.bottom = maxOf(into.bottom, line.bottom)
        }
        last = line
    }
    found.forEach { it.text = it.text.trim() }
    return found
}

private fun startsNew(line: Paragraph, last: Paragraph, into: Paragraph, usual: Float): Boolean {
    val height = line.bottom - line.top
    val lastHeight = last.bottom - last.top
    if (!last.text.endsWith(' ')) return false // The line starts in the middle of a word.
    if (height > lastHeight * 1.25f || lastHeight > height * 1.25f) return true
    if (line.top < last.top - lastHeight / 2) return true // The next column.
    if ((line.top - last.bottom) / lastHeight > usual + 0.35f) return true
    if (line.text[0] in BULLETS) return true
    if (last.text.trimEnd().last().isDigit() && line.text[0].isDigit()) return true // A table, or a list of chapters.
    if (last.text.trimEnd().last() !in ".!?:") return false
    return last.right < into.right - 0.05f || line.left > last.left + 0.01f
}
