package dev.mrwick.pdfium

import java.io.File
import java.nio.ByteBuffer

private val draws = Regex("/([^\\s/<>\\[\\](){}%]+)\\s+Do\\b")
private val escaped = Regex("#([0-9A-Fa-f]{2})")

/**
 * Writes the PDF [from] to [to] without the pictures that its pages list but do not draw. The pages of a file often share
 * one list, so a page can bring along a picture that was only on another page. If we cannot read the content of a page,
 * everything stays. [from] must come from [Pdfium.save].
 */
fun dropUnused(from: File, to: File) {
    val file = PdfFile(from)
    val pages = file.pages()
    val changed = HashMap<Int, String>()
    fun plain(name: String) = escaped.replace(name) { it.groupValues[1].toInt(16).toChar().toString() }
    fun drawn(parts: List<Int>) = draws.findAll(String(Content(file, parts).all, Charsets.ISO_8859_1)).map { plain(it.groupValues[1]) }
    // A form or a pattern without a list of its own uses the one of the page.
    val open = file.order.filter { number ->
        file.stream(number)?.entries?.let { (it["Subtype"] == "/Form" || "PatternType" in it) && "Resources" !in it } == true
    }
    val names = try { (pages.map(file::contents) + open.map(::listOf)).flatMapTo(HashSet(), ::drawn) } catch (e: CannotChange) { null }

    /** Keeps only [names] in the dictionary at the end of [path]. A dictionary on the way can be an object of its own. */
    fun keep(value: String, path: List<String>): String {
        if (!value.trimStart().startsWith("<<")) {
            for (number in file.references(value)) changed[number] = keep(changed[number] ?: file.text(number), path)
            return value
        }
        val entries = Dictionary(ByteBuffer.wrap(value.trimStart().toByteArray(Charsets.ISO_8859_1)), 0).entries!!
        val new = if (path.isEmpty()) entries.filterKeys { plain(it) in names!! }
        else entries + (path[0] to keep(entries[path[0]] ?: return value, path.drop(1)))
        return new.entries.joinToString("", "<<", ">>") { "/${it.key} ${it.value}" }
    }
    if (names != null) for (page in pages) changed[page] = keep(changed[page] ?: file.text(page), listOf("Resources", "XObject"))

    val used = HashSet<Int>()
    val next = ArrayDeque(file.references(file.trailer))
    while (next.isNotEmpty()) {
        val number = next.removeLast()
        if (used.add(number)) next += file.references(changed[number] ?: file.text(number))
    }
    to.outputStream().buffered(1 shl 16).use { out ->
        file.copy(out) { number ->
            val text = if (number in used) changed[number] else "null"
            if (text == null) null else { new -> new.put(text) }
        }
    }
}
