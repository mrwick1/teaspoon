package dev.mrwick.pdfium

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import java.io.ByteArrayOutputStream
import java.io.File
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
 * finished pictures and of all pictures. Slow, so call it on [Pdfium.thread] only for a few
 * pictures, and never on the main thread.
 */
fun shrink(from: File, to: File, dpi: Int, quality: Int, memory: Long, progress: (Int, Int) -> Unit = { _, _ -> }): Boolean {
    val file = PdfFile(from)
    val doc = engine { Pdfium.open(ParcelFileDescriptor.open(from, MODE_READ_ONLY).detachFd()) }
    check(!Pdfium.isError(doc))
    try {
        val jobs = match(file, uses(doc)).toSortedMap()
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
                    else { new ->
                        smaller = true
                        new.put("<<${jpeg.entries(picture.entries)}>>stream\r\n")
                        new.put(jpeg.data)
                        new.put("\r\nendstream")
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
private fun <T> engine(work: () -> T): T = if (Pdfium.onThread) work() else FutureTask(work).also(Pdfium.thread::execute).get()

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

/** Finds the objects of the pictures that can change. */
private fun match(file: PdfFile, uses: Map<Mark, Use>): Map<Int, Pair<Stream, Use>> {
    val lengths = uses.keys.map { it.first }.toSet()
    val masks = HashSet<Int>()
    val found = file.order.mapNotNull { number ->
        val picture = file.stream(number)?.takeIf { it.entries["Subtype"] == "/Image" } ?: return@mapNotNull null
        picture.mask?.let(masks::add)
        if (picture.length !in lengths) return@mapNotNull null
        val sum = CRC32().apply { update(file.data(picture)) }
        uses[picture.length to sum.value]?.let { Triple(number, picture, it) }
    }
    return found.groupBy { it.third }.values
        // The same bytes can be two pictures, for example with other colors. Which one PDFium shows is not known then.
        .filter { same -> same.distinctBy { it.second.entries - "SMask" }.size == 1 }
        // A picture can also be the clear parts of another one, and those must be gray.
        .flatten().filter { (number, picture, use) -> number !in masks && canChange(file, picture, use) }
        .associate { it.first to (it.second to it.third) }
}

/** The number of the object that says which parts of a picture are clear. */
private val Stream.mask get() = entries["SMask"]?.substringBefore(' ')?.toIntOrNull()

private fun canChange(file: PdfFile, picture: Stream, use: Use): Boolean {
    val entries = picture.entries
    fun number(key: String) = entries[key]?.toIntOrNull()
    val clear = picture.mask?.takeIf { it in file.order }
    return number("Width") == use.width && number("Height") == use.height &&
        number("BitsPerComponent") != 1 && entries["ImageMask"] != "true" && // Black and white is small and sharp as it is.
        entries["Mask"]?.startsWith("[") != true && // One color is clear. A JPEG changes the colors.
        (number("SMaskInData") ?: 0) == 0 && // The clear parts are in the picture itself.
        // This kind needs the same size for the picture and its clear parts.
        (clear == null || file.dictionary(clear).entries?.containsKey("Matte") == false)
}
