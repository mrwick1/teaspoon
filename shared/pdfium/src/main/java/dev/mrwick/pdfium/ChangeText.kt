package dev.mrwick.pdfium

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream

/**
 * New content for one operator that shows text. [show] is its place among all such operators of the page, and [array] is
 * what the operator TJ gets. [squeeze] makes the letters narrower, and 1 keeps them as they are.
 */
data class TextEdit(val show: Int, val array: String, val squeeze: Float)

/** We cannot change the text of this page, because of the way the file is made. */
class CannotChange(why: String) : Exception(why)

/**
 * Writes the PDF [from] to [to] with the text [edits] of each page, by its index. Only the operators in the edits change.
 * The rest of each page stays as it is, letter by letter. [from] must come from [Pdfium.save] or [Pdfium.saveUnlocked].
 */
fun changeText(from: File, to: File, edits: Map<Int, List<TextEdit>>) {
    val file = PdfFile(from)
    val pages = file.pages()
    val uses = pages.flatMap { file.contents(it).distinct() }.groupingBy { it }.eachCount()
    val changed = HashMap<Int, ByteArray>()
    val more = ArrayList<(Writer) -> Unit>()
    val contents = HashMap<Int, List<Int>>() // Of the pages that get an object of their own.
    for ((index, list) in edits) {
        if (list.isEmpty()) continue
        val page = pages[index]
        val numbers = file.contents(page)
        val new = numbers.toMutableList()
        Content(file, numbers).change(list).forEach { (place, data) ->
            // Two pages can share a part, such as the top of a letter. The other page must not change.
            if (uses.getValue(numbers[place]) == 1 && numbers.count { it == numbers[place] } == 1) changed[numbers[place]] = data
            else {
                new[place] = file.next + more.size
                more += { it.stream(data) }
            }
        }
        if (new != numbers) contents[page] = new
    }
    to.outputStream().buffered(1 shl 16).use { out ->
        file.copy(out, more = more) { number ->
            changed[number]?.let { data -> { it.stream(data) } } ?: contents[number]?.let { list ->
                { new ->
                    val entries = file.dictionary(number).entries!! + ("Contents" to list.joinToString(" ", "[", "]") { "$it 0 R" })
                    new.put(entries.entries.joinToString("", "<<", ">>") { "/${it.key} ${it.value}" })
                }
            }
        }
    }
}

private fun Writer.stream(data: ByteArray) {
    val small = ByteArrayOutputStream()
    DeflaterOutputStream(small, Deflater(Deflater.BEST_COMPRESSION)).use { it.write(data) }
    put("<</Filter/FlateDecode/Length ${small.size()}>>stream\r\n")
    put(small.toByteArray())
    put("\r\nendstream")
}

/** The content of a page. It can be in several parts, and they count as one with a space between them. */
internal class Content(file: PdfFile, numbers: List<Int>) {
    private val parts = numbers.map { number ->
        val stream = file.stream(number) ?: return@map ByteArray(0)
        val data = file.data(stream).let { data -> ByteArray(data.remaining()).also(data::get) }
        val filter = stream.entries["Filter"]?.trim('[', ']', ' ').orEmpty()
        if ("DecodeParms" in stream.entries) throw CannotChange("parameters")
        filter.split('/').map(String::trim).filter(String::isNotEmpty).fold(data) { old, name ->
            when (name) {
                "FlateDecode", "Fl" -> inflate(old)
                "ASCII85Decode", "A85" -> ascii85(old)
                else -> throw CannotChange(name)
            }
        }
    }
    private val starts = parts.runningFold(0) { at, it -> at + it.size + 1 }
    val all = ByteArrayOutputStream().also { out -> parts.forEach { out.write(it); out.write('\n'.code) } }.toByteArray()
    val shows: List<Show> by lazy { try { Shows(all).all } catch (e: IndexOutOfBoundsException) { throw CannotChange("content") } }

    /** Returns the new data of each part that changes, by its place. */
    fun change(edits: List<TextEdit>): Map<Int, ByteArray> = edits.groupBy { edit ->
        val show = shows.getOrNull(edit.show) ?: throw CannotChange("edit")
        val part = starts.indexOfLast { it <= show.start }
        if (show.end > starts[part] + parts[part].size) throw CannotChange("operator in two parts")
        part
    }.mapValues { (part, list) ->
        val out = ByteArrayOutputStream()
        var at = starts[part]
        for (edit in list.sortedBy { it.show }) {
            val show = shows[edit.show]
            out.write(all, at, show.start - at)
            val squeezed = edit.squeeze != 1f
            val before = when (show.operator) {
                "'" -> " T* "
                "\"" -> " ${show.spaces} T* "
                else -> " " // The word before an array needs no space, but a number does.
            } + if (squeezed) "${show.stretch * edit.squeeze} Tz " else ""
            out.write("$before[${edit.array}] TJ${if (squeezed) " ${show.stretch} Tz" else ""}".toByteArray())
            at = show.end
        }
        out.write(all, at, starts[part] + parts[part].size - at)
        out.toByteArray()
    }
}

/** A file can be cut off, and PDFium then shows what is there. We need all of it. */
private fun inflate(data: ByteArray) = try {
    InflaterInputStream(ByteArrayInputStream(data)).use { it.readBytes() }
} catch (e: java.io.IOException) {
    throw CannotChange("damaged content")
}

private fun ascii85(data: ByteArray): ByteArray {
    val out = ByteArrayOutputStream()
    var group = 0L
    var count = 0
    for (byte in data) {
        val c = byte.toInt().toChar()
        if (c == '~') break
        if (c == 'z' && count == 0) { repeat(4) { out.write(0) }; continue }
        if (c !in '!'..'u') continue
        group = group * 85 + (c - '!')
        if (++count == 5) {
            for (i in 3 downTo 0) out.write((group shr (8 * i)).toInt())
            group = 0
            count = 0
        }
    }
    if (count > 1) {
        repeat(5 - count) { group = group * 85 + 84 }
        for (i in 0 until count - 1) out.write((group shr (8 * (3 - i))).toInt())
    }
    return out.toByteArray()
}
