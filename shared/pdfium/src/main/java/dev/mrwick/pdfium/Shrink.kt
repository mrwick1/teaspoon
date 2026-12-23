package dev.mrwick.pdfium

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.util.concurrent.FutureTask
import java.util.zip.CRC32
import kotlin.math.ceil
import kotlin.math.max

/** A smaller picture is not worth it. */
private const val LEAST = 10_000

/** What the new JPEG says about itself. All other entries of the old picture stay, such as the one for clear parts. */
private val replaced = setOf(
    "Type", "Subtype", "Width", "Height", "ColorSpace", "BitsPerComponent", "Filter", "DecodeParms", "Decode", "Length", "Alternates"
)

/**
 * Writes the PDF [from] to [to], with each picture as a JPEG of at most about [dpi] dots per inch on the page.
 * All else stays the same: text, lines, bookmarks and forms. Returns false if no picture gets smaller. Throws an
 * exception if it does not work. In both cases [to] is of no use.
 *
 * [from] must come from [Pdfium.save], because this reads only the simple kind of PDF that PDFium writes.
 * [memory] is how many bytes this may use. It skips a picture that needs more. [progress] gets the number of
 * finished pictures and of all pictures. Slow, so do not call it on [Pdfium.thread] or on the main thread.
 */
fun shrink(from: File, to: File, dpi: Int, quality: Int, memory: Long, progress: (Int, Int) -> Unit = { _, _ -> }): Boolean {
    val file = PdfFile(from)
    val doc = engine { Pdfium.open(ParcelFileDescriptor.open(from, MODE_READ_ONLY).detachFd()) }
    check(!Pdfium.isError(doc))
    try {
        val jobs = file.match(uses(doc)).toSortedMap()
        if (jobs.isEmpty()) return false
        var done = 0
        var smaller = false
        to.outputStream().buffered(1 shl 16).use { out ->
            file.copy(out) { number ->
                jobs[number]?.let { (picture, use) ->
                    progress(done++, jobs.size)
                    val jpeg = jpeg(doc, use, dpi, quality, memory)
                    // A small gain is not worth the loss.
                    if (jpeg == null || jpeg.data.size > picture.length * 0.8) null
                    else {
                        smaller = true
                        jpeg.entries(picture.entries) to jpeg.data
                    }
                }
            }
        }
        return smaller
    } finally {
        engine { Pdfium.close(doc) }
    }
}

/** Other work for PDFium, such as the page on the screen, can go between two of these. */
private fun <T> engine(work: () -> T): T = FutureTask(work).also(Pdfium.thread::execute).get()

/** Where PDFium finds a picture, and the largest size that it has on a page. */
private class Use(val page: Int, val number: Int, val width: Int, val height: Int, var across: Double, var down: Double)

/** The length and the CRC-32 of a picture. PDFium does not say which object of the file a picture is, so this finds it. */
private typealias Mark = Pair<Int, Long>

private fun uses(doc: Long): Map<Mark, Use> {
    val uses = HashMap<Mark, Use>()
    for (page in 0 until engine { Pdfium.pageSizes(doc) }.size / 2) {
        for (it in engine { Pdfium.pictures(doc, page, LEAST) }.asList().chunked(7)) {
            val use = uses.getOrPut(it[5].toInt() to it[6].toLong()) { Use(page, it[0].toInt(), it[1].toInt(), it[2].toInt(), 0.0, 0.0) }
            use.across = max(use.across, it[3])
            use.down = max(use.down, it[4])
        }
    }
    return uses
}

private class Jpeg(val width: Int, val height: Int, val data: ByteArray) {
    fun entries(old: Map<String, String>) = old.filterKeys { it !in replaced }.entries.joinToString("") { "/${it.key} ${it.value}" } +
        "/Type/XObject/Subtype/Image/Width $width/Height $height/ColorSpace/DeviceRGB/BitsPerComponent 8/Filter/DCTDecode/Length ${data.size}"
}

private fun jpeg(doc: Long, use: Use, dpi: Int, quality: Int, memory: Long): Jpeg? {
    val scale = max(use.across * dpi / 72 / use.width, use.down * dpi / 72 / use.height)
    if (scale <= 0 || !scale.isFinite()) return null
    // A small step down only makes it less sharp.
    val (width, height) = if (scale > 0.85) use.width to use.height else ceil(use.width * scale).toInt() to ceil(use.height * scale).toInt()
    // PDFium can need two copies of the old one, with 4 bytes for each dot.
    if (use.width.toLong() * use.height * 8 + width.toLong() * height * 4 > memory) return null
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        if (!engine { Pdfium.picture(doc, use.page, use.number, bitmap) }) return null
        val data = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, data))
        return Jpeg(width, height, data.toByteArray())
    } finally {
        bitmap.recycle()
    }
}

/** A picture in the file, with its data from [start]. */
private class Picture(val entries: Map<String, String>, val start: Int, val length: Int) {
    /** The number of the object that says which parts are clear. */
    val mask = entries["SMask"]?.substringBefore(' ')?.toIntOrNull()
}

/** A PDF as PDFium writes it: objects in plain text, one after the other, then one table with their places. */
private class PdfFile(file: File) {
    private val data: ByteBuffer = FileChannel.open(file.toPath()).use {
        check(it.size() < Int.MAX_VALUE) // Android cannot look at more than 2 GB at once.
        it.map(FileChannel.MapMode.READ_ONLY, 0, it.size())
    }
    private val table: Int // The place of the table.
    private val places: Map<Int, Int> // Of each object, by its number.
    private val order: List<Int> // The numbers of the objects, in the order of the file.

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

    private fun end(place: Int) = order.getOrNull(place + 1)?.let(places::getValue) ?: table

    /** The picture in an object, or null for something else. */
    private fun picture(place: Int): Picture? {
        val start = places.getValue(order[place])
        val dictionary = Dictionary(data, start + line(start).length)
        val entries = dictionary.entries ?: return null
        if (entries["Subtype"] != "/Image") return null
        val from = dictionary.end + "stream\r\n".length
        val to = end(place) - "\r\nendstream\r\nendobj\r\n".length
        if (to < from || text(dictionary.end, from) != "stream\r\n" || text(to, end(place)) != "\r\nendstream\r\nendobj\r\n") return null
        return Picture(entries, from, to - from)
    }

    /** Finds the objects of the pictures that can change. */
    fun match(uses: Map<Mark, Use>): Map<Int, Pair<Picture, Use>> {
        val lengths = uses.keys.map { it.first }.toSet()
        val masks = HashSet<Int>()
        val found = order.indices.mapNotNull { place ->
            val picture = picture(place) ?: return@mapNotNull null
            picture.mask?.let(masks::add)
            if (picture.length !in lengths) return@mapNotNull null
            val sum = CRC32().apply { update(data.duplicate().apply { position(picture.start); limit(picture.start + picture.length) }) }
            uses[picture.length to sum.value]?.let { Triple(order[place], picture, it) }
        }
        return found.groupBy { it.third }.values
            // The same bytes can be two pictures, for example with other colors. Which one PDFium shows is not known then.
            .filter { same -> same.distinctBy { it.second.entries - "SMask" }.size == 1 }
            // A picture can also be the clear parts of another one, and those must be gray.
            .flatten().filter { (number, picture, use) -> number !in masks && canChange(picture, use) }.associate { it.first to (it.second to it.third) }
    }

    private fun canChange(picture: Picture, use: Use): Boolean {
        val entries = picture.entries
        fun number(key: String) = entries[key]?.toIntOrNull()
        val clear = picture.mask?.let(places::get)
        return number("Width") == use.width && number("Height") == use.height &&
            number("BitsPerComponent") != 1 && entries["ImageMask"] != "true" && // Black and white is small and sharp as it is.
            entries["Mask"]?.startsWith("[") != true && // One color is clear. A JPEG changes the colors.
            (number("SMaskInData") ?: 0) == 0 && // The clear parts are in the picture itself.
            // This kind needs the same size for the picture and its clear parts.
            (clear == null || Dictionary(data, clear + line(clear).length).entries?.containsKey("Matte") == false)
    }

    /** Writes the file to [out]. [change] gets the number of each object, and can return a new dictionary and new data for it. */
    fun copy(out: OutputStream, change: (Int) -> Pair<String, ByteArray>?) {
        val moved = HashMap<Int, Long>()
        val channel = Channels.newChannel(out)
        var written = 0L
        fun keep(from: Int, to: Int) {
            channel.write(data.duplicate().apply { position(from); limit(to) })
            written += to - from
        }
        fun put(bytes: ByteArray) {
            out.write(bytes)
            written += bytes.size
        }
        keep(0, places.getValue(order[0]))
        for ((place, number) in order.withIndex()) {
            moved[number] = written
            val start = places.getValue(number)
            val new = change(number)
            if (new == null) keep(start, end(place))
            else {
                put("${line(start)}<<${new.first}>>stream\r\n".toByteArray(Charsets.ISO_8859_1))
                put(new.second)
                put("\r\nendstream\r\nendobj\r\n".toByteArray())
            }
        }
        val start = written
        // The new table has the same length, so only the places in it change.
        val rows = StringBuilder()
        val trailer = rows({ rows.append(it) }) { number, row ->
            rows.append(moved[number]?.let { it.toString().padStart(10, '0') + row.substring(10) } ?: row)
        }
        put("${line(table)}$rows".toByteArray())
        put(text(trailer, data.limit()).replaceAfterLast("startxref", "\r\n$start\r\n%%EOF\r\n").toByteArray(Charsets.ISO_8859_1))
    }
}

/** Reads the dictionary at [start]. [entries] has the text of each value, or is null if there is no dictionary. */
private class Dictionary(private val data: ByteBuffer, start: Int) {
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
