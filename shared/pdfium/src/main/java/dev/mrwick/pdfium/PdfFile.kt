package dev.mrwick.pdfium

import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import kotlin.math.max

private const val STREAM_END = "\r\nendstream\r\nendobj\r\n"

/** An object with data, such as a picture. The data starts at [start] in the file. */
internal class Stream(val entries: Map<String, String>, val start: Int, val length: Int)

/** A PDF as PDFium writes it: objects in plain text, one after the other, then one table with their places. */
internal class PdfFile(file: File) {
    private val data: ByteBuffer = FileChannel.open(file.toPath()).use {
        check(it.size() < Int.MAX_VALUE) // Android cannot look at more than 2 GB at once.
        it.map(FileChannel.MapMode.READ_ONLY, 0, it.size())
    }
    private val table: Int // The place of the table.
    private val places: Map<Int, Int> // Of each object, by its number.
    val order: List<Int> // The numbers of the objects, in the order of the file.

    init {
        val tail = text(max(0, data.limit() - 100), data.limit())
        table = tail.substringAfterLast("startxref").trim().substringBefore('\r').toInt()
        val places = HashMap<Int, Int>()
        rows { number, row -> if (row[17] == 'n') places[number] = row.substring(0, 10).toInt() }
        this.places = places
        order = places.keys.sortedBy(places::get)
        check(order.isNotEmpty() && places.getValue(order.last()) < table)
    }

    private fun text(from: Int, to: Int): String {
        val bytes = ByteArray(to - from)
        data.duplicate().run { position(from); get(bytes) }
        return String(bytes, Charsets.ISO_8859_1)
    }

    private fun line(from: Int): String {
        var end = from
        while (data[end] != '\n'.code.toByte()) end++
        return text(from, end + 1)
    }

    /** Gives each row of the table, with the number of its object, and the line above each [section]. Returns the place after the table. */
    private fun rows(section: (String) -> Unit = {}, row: (Int, String) -> Unit): Int {
        var at = table
        check(line(at).trim() == "xref")
        at += line(at).length
        while (true) {
            val head = line(at)
            if (head.startsWith("trailer")) return at
            val (first, count) = head.trim().split(' ').map(String::toInt)
            at += head.length
            section(head)
            repeat(count) { row(first + it, text(at, at + 20)); at += 20 }
        }
    }

    private val ends: Map<Int, Int> = order.zip(order.drop(1).map(places::getValue) + table).toMap()

    private fun end(number: Int) = ends.getValue(number)

    /** The data of an object, or null for an object that has no data. */
    fun stream(number: Int): Stream? {
        val dictionary = dictionary(number)
        val entries = dictionary.entries ?: return null
        val from = dictionary.end + "stream\r\n".length
        val to = end(number) - STREAM_END.length
        if (text(dictionary.end, dictionary.end + 6) != "stream") return null
        check(to >= from && text(dictionary.end, from) == "stream\r\n" && text(to, end(number)) == STREAM_END)
        return Stream(entries, from, to - from)
    }

    fun dictionary(number: Int) = Dictionary(data, body(number))

    /** The start of what is in an object, after the line with its number. */
    private fun body(number: Int) = places.getValue(number).let { it + line(it).length }

    /** What is in an object, without its data. */
    fun text(number: Int): String {
        val to = stream(number)?.let { it.start - "stream\r\n".length } ?: (end(number) - "\r\nendobj\r\n".length)
        return text(body(number), to)
    }

    fun data(stream: Stream): ByteBuffer = data.duplicate().apply { position(stream.start); limit(stream.start + stream.length) }

    /**
     * Writes the file to [out]. [change] gets the number of each object, and returns what writes the new content,
     * or null to keep the old object. [encrypt] is what is in one more object, which says how the file is locked.
     * [more] are other new objects, and the first one has the number [next].
     */
    fun copy(out: OutputStream, encrypt: String? = null, more: List<(Writer) -> Unit> = emptyList(), change: (Int) -> ((Writer) -> Unit)?) {
        val moved = HashMap<Int, Long>()
        val writer = Writer(out)
        fun keep(from: Int, to: Int) = writer.put(data.duplicate().apply { position(from); limit(to) })
        keep(0, places.getValue(order[0]))
        for (number in order) {
            moved[number] = writer.written
            val start = places.getValue(number)
            val write = change(number)
            if (write == null) keep(start, end(number))
            else {
                writer.put(line(start))
                write(writer)
                writer.put("\r\nendobj\r\n")
            }
        }
        // The new table has the same length, so only the places in it change.
        val rows = StringBuilder()
        val rest = rows({ rows.append(it) }) { number, row ->
            rows.append(moved[number]?.let { place(it) + row.substring(10) } ?: row)
        }
        var trailer = text(rest, data.limit())
        more.forEachIndexed { i, write ->
            rows.append("${next + i} 1\r\n${place(writer.written)} 00000 n\r\n")
            writer.put("${next + i} 0 obj\r\n")
            write(writer)
            writer.put("\r\nendobj\r\n")
        }
        if (more.isNotEmpty()) trailer = size.replaceFirst(trailer, "/Size ${next + more.size}")
        if (encrypt != null) {
            val number = next + more.size
            rows.append("$number 1\r\n${place(writer.written)} 00000 n\r\n")
            writer.put("$number 0 obj\r\n$encrypt\r\nendobj\r\n")
            // A locked file must have an ID.
            val id = if ("/ID" in trailer) "" else "/ID[${"<${"0".repeat(32)}>".repeat(2)}]"
            trailer = size.replaceFirst(trailer, "/Size ${number + 1}/Encrypt $number 0 R$id")
        }
        val start = writer.written
        writer.put(line(table) + rows)
        writer.put(trailer.replaceAfterLast("startxref", "\r\n$start\r\n%%EOF\r\n"))
    }

    private val trailer = text(rows { _, _ -> }, data.limit())

    /** The number of the first new object. */
    val next = size.find(trailer)!!.groupValues[1].toInt()

    /** The numbers of the pages, in their order. */
    fun pages(): List<Int> {
        val pages = ArrayList<Int>()
        val seen = HashSet<Int>()
        fun walk(number: Int) {
            val entries = dictionary(number).entries ?: return
            val kids = entries["Kids"]
            if (kids == null) pages += number else if (seen.add(number)) references(kids).forEach(::walk)
        }
        val root = dictionary(references(Regex("/Root\\s+\\d+ \\d+ R").find(trailer)!!.value).single()).entries!!
        walk(references(root.getValue("Pages")).single())
        return pages
    }

    /** The numbers of the objects with what is on the page [number], in their order. */
    fun contents(number: Int): List<Int> {
        val value = dictionary(number).entries!!["Contents"] ?: return emptyList()
        val found = references(value)
        // One object can hold the list.
        val only = found.singleOrNull() ?: return found
        return if (dictionary(only).entries == null) references(text(only)) else found
    }

    private fun references(value: String) = reference.findAll(value).map { it.groupValues[1].toInt() }.filter { it in places }.toList()

    private fun place(at: Long) = at.toString().padStart(10, '0')

    private companion object {
        val size = Regex("/Size +(\\d+)")
        val reference = Regex("(\\d+)\\s+\\d+\\s+R")
    }
}

/** Writes a file and counts the bytes. */
internal class Writer(out: OutputStream) {
    private val channel = Channels.newChannel(out)
    var written = 0L
        private set

    fun put(bytes: ByteArray) = put(ByteBuffer.wrap(bytes))
    fun put(text: String) = put(text.toByteArray(Charsets.ISO_8859_1))

    fun put(bytes: ByteBuffer) {
        written += bytes.remaining()
        channel.write(bytes)
    }
}

/** Reads the dictionary at [start]. [entries] has the text of each value, or is null if there is no dictionary. */
internal class Dictionary(private val data: ByteBuffer, start: Int) {
    var end = start
        private set
    val entries: Map<String, String>? = if (at(0) == '<' && at(1) == '<') read() else null

    private fun at(more: Int) = if (end + more < data.limit()) data[end + more].toInt().toChar() else throw IllegalStateException()

    private fun read(): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        end += 2
        while (true) {
            space()
            if (at(0) == '>') break
            check(at(0) == '/')
            val key = slice(::skip).substring(1)
            space()
            found[key] = slice {
                skip()
                if (data[end - 1] in digits) reference()
            }
        }
        end += 2
        return found
    }

    private fun slice(move: () -> Unit): String {
        val from = end
        move()
        return String(ByteArray(end - from) { data[from + it] }, Charsets.ISO_8859_1)
    }

    private fun space() {
        while (at(0) in " \r\n\t") end++
    }

    /** A value such as "12 0 R" is three words. */
    private fun reference() {
        val from = end
        space(); skip(); space()
        if (at(0) == 'R') end++ else end = from
    }

    private fun skip() {
        when (at(0)) {
            '(' -> {
                var open = 0
                do {
                    when (at(0)) {
                        '\\' -> end++
                        '(' -> open++
                        ')' -> open--
                    }
                    end++
                } while (open > 0)
            }
            '[' -> { end++; space(); while (at(0) != ']') { skip(); space() }; end++ }
            '<' -> if (at(1) == '<') read() else { while (at(0) != '>') end++; end++ }
            else -> do end++ while (at(0) !in " \r\n\t/<>[]()")
        }
    }

    private companion object {
        val digits = '0'.code.toByte()..'9'.code.toByte()
    }
}
