package dev.mrwick.pdfium

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.media.ExifInterface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.webkit.MimeTypeMap
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream

private const val MOST_PIXELS = 16_000_000 // More is only noise on paper, and too much for a weak phone.
private const val MOST_BYTES = 24_000_000

fun Activity.isImage(uri: Uri): Boolean {
    val type = contentResolver.getType(uri) ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(uri.path?.substringAfterLast('.')?.lowercase())
    return type?.startsWith("image/") == true
}

/** Makes a PDF of one page from an image and opens that, so an image works like any other page. Calls [done] as `openPdf` does. */
fun Activity.openImage(uri: Uri, done: (Opened) -> Unit) = disk.execute {
    val copy = File.createTempFile("image", ".pdf", cacheDir)
    var result: Opened = Opened.Broken
    try {
        contentResolver.openInputStream(uri)!!.close() // Says if the file is there. The rest says if it is an image.
        try {
            imageToPdf(copy) { contentResolver.openInputStream(uri)!! }
            val file = ParcelFileDescriptor.open(copy, MODE_READ_ONLY)
            val name = nameOf(uri)
            Pdfium.thread.execute {
                val doc = Pdfium.open(file.dup().detachFd())
                val sizes = if (Pdfium.isError(doc)) FloatArray(0) else Pdfium.pageSizes(doc)
                runOnUiThread {
                    if (sizes.isNotEmpty() && !isDestroyed) done(Opened.Pdf(uri, name, "", file, doc, sizes, false))
                    else {
                        if (!Pdfium.isError(doc)) Pdfium.thread.execute { Pdfium.close(doc) }
                        file.close()
                        if (!isDestroyed) done(Opened.Broken)
                    }
                }
            }
            return@execute
        } catch (e: Exception) { // Not an image, or no space.
        } catch (e: OutOfMemoryError) {
        }
    } catch (e: Exception) { // The app that owns the file can throw anything.
        result = Opened.Missing
    } finally {
        copy.delete() // The open descriptor keeps the data until it closes.
    }
    runOnUiThread { if (!isDestroyed) done(result) }
}

/** [imagesToPdf] with one image. */
fun imageToPdf(to: File, open: () -> InputStream) = imagesToPdf(to, listOf(open))

/**
 * Writes a PDF with each image on its own page. A page has the shape of its image and fits on A4 paper.
 * A normal photo goes in as it is, so it stays as sharp as before. Only one image at a time is in memory.
 * Each function in [images] can run more than once.
 */
fun imagesToPdf(to: File, images: List<() -> InputStream>) = PdfFile(to).use { pdf ->
    // Each page uses four numbers: the page, its content, its image and the colors of the image.
    fun number(place: Int) = 3 + place * 4
    pdf.add(1, "<</Type/Catalog/Pages 2 0 R>>")
    pdf.add(2, "<</Type/Pages/Kids[${images.indices.joinToString(" ") { "${number(it)} 0 R" }}]/Count ${images.size}>>")
    images.forEachIndexed { i, open -> addPage(pdf, number(i), open) }
}

private fun addPage(pdf: PdfFile, number: Int, open: () -> InputStream) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, bounds) }
    check(bounds.outWidth > 0 && bounds.outHeight > 0)
    val photo = bounds.outMimeType == "image/jpeg"
    val pixels = bounds.outWidth.toLong() * bounds.outHeight
    val jpeg = if (photo && pixels <= MOST_PIXELS) open().use { read(it) }?.let(::cleanJpeg) else null
    // Only a JPEG needs this. Android turns the other types itself.
    val turn = if (photo) open().use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) } else 1
    val sideways = turn in 5..8
    val ratio = if (sideways) bounds.outWidth.toFloat() / bounds.outHeight else bounds.outHeight.toFloat() / bounds.outWidth
    // A long screenshot keeps the width of the paper. If not, nobody could read it.
    val width = if (ratio < 1) minOf(842f, 595 / ratio) else if (ratio > 2.5f) 595f else minOf(595f, 842 / ratio)
    val height = minOf(width * ratio, 14_400f) // The most that a PDF allows.

    pdf.add(number, "<</Type/Page/Parent 2 0 R/MediaBox[0 0 $width $height]/Resources<</XObject<</I ${number + 2} 0 R>>>>/Contents ${number + 1} 0 R>>")
    pdf.add(number + 1, "<<", "q ${place(turn, width, height)} cm /I Do Q".toByteArray())
    val image = "<</Type/XObject/Subtype/Image/BitsPerComponent 8"
    if (jpeg != null) {
        val color = if (jpeg.colors == 1) "/DeviceGray" else "/DeviceRGB"
        val space = if (jpeg.profile == null) color else "[/ICCBased ${number + 3} 0 R]"
        pdf.add(number + 2, "$image/Width ${jpeg.width}/Height ${jpeg.height}/ColorSpace$space/Filter/DCTDecode", jpeg.data)
        if (jpeg.profile != null) return pdf.add(number + 3, "<</N ${jpeg.colors}/Alternate$color", jpeg.profile)
    } else {
        val bitmap = decode(open, pixels)
        val size = "$image/Width ${bitmap.width}/Height ${bitmap.height}/ColorSpace/DeviceRGB"
        val bytes = ByteArrayOutputStream()
        if (bounds.outMimeType == "image/png" && pixels <= MOST_PIXELS) { // A screenshot. A JPEG would blur its text.
            deflate(bitmap, bytes)
            pdf.add(number + 2, "$size/Filter/FlateDecode/DecodeParms<</Predictor 15/Colors 3/Columns ${bitmap.width}>>", bytes.toByteArray())
        } else {
            bitmap.compress(Bitmap.CompressFormat.JPEG, 90, bytes)
            pdf.add(number + 2, "$size/Filter/DCTDecode", cleanJpeg(bytes.toByteArray())!!.data)
        }
        bitmap.recycle()
    }
    pdf.add(number + 3, "null")
}

/** The matrix that puts the image on the page, for each of the 8 ways to hold a camera. */
private fun place(turn: Int, w: Float, h: Float) = when (turn) {
    2 -> "${-w} 0 0 $h $w 0"
    3 -> "${-w} 0 0 ${-h} $w $h"
    4 -> "$w 0 0 ${-h} 0 $h"
    5 -> "0 ${-h} ${-w} 0 $w $h"
    6 -> "0 ${-h} $w 0 0 $h"
    7 -> "0 $h $w 0 0 0"
    8 -> "0 $h ${-w} 0 $w 0"
    else -> "$w 0 0 $h 0 0"
}

/** The whole file, or null if it is very big. */
private fun read(from: InputStream): ByteArray? {
    val bytes = ByteArrayOutputStream()
    val block = ByteArray(64 * 1024)
    while (true) {
        val count = from.read(block)
        if (count < 0) return bytes.toByteArray()
        bytes.write(block, 0, count)
        if (bytes.size() > MOST_BYTES) return null
    }
}

private fun decode(open: () -> InputStream, pixels: Long): Bitmap {
    val options = BitmapFactory.Options()
    options.inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
    options.inSampleSize = 1
    while (pixels / options.inSampleSize / options.inSampleSize > MOST_PIXELS) options.inSampleSize *= 2
    val bitmap = open().use { BitmapFactory.decodeStream(it, null, options) }!!
    if (!bitmap.hasAlpha()) return bitmap
    val flat = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
    flat.eraseColor(Color.WHITE)
    Canvas(flat).drawBitmap(bitmap, 0f, 0f, null)
    bitmap.recycle()
    return flat
}

/** The colors without loss. Each row holds the difference to the row above, which makes it much smaller. */
private fun deflate(bitmap: Bitmap, to: ByteArrayOutputStream) {
    val deflater = Deflater()
    DeflaterOutputStream(to, deflater, 64 * 1024).use { out ->
        val colors = IntArray(bitmap.width)
        val row = ByteArray(1 + bitmap.width * 3)
        val above = ByteArray(row.size)
        row[0] = 2
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(colors, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in 0 until bitmap.width) for (i in 0..2) {
                val value = (colors[x] shr (16 - 8 * i)).toByte()
                val at = 1 + x * 3 + i
                row[at] = (value - above[at]).toByte()
                above[at] = value
            }
            out.write(row)
        }
    }
    deflater.end()
}

class Jpeg(val width: Int, val height: Int, val colors: Int, val profile: ByteArray?, val data: ByteArray)

/**
 * The picture alone. A photo also holds the place and the time, and sometimes a video. You do not expect
 * those in a PDF that you share. Returns null for a file that a PDF cannot hold as it is.
 */
fun cleanJpeg(from: ByteArray): Jpeg? {
    fun byte(at: Int) = from[at].toInt() and 255
    fun short(at: Int) = byte(at) * 256 + byte(at + 1)
    val out = ByteArrayOutputStream(from.size)
    val profile = ByteArrayOutputStream()
    var width = 0
    var height = 0
    var colors = 0
    try {
        if (short(0) != 0xFFD8) return null
        out.write(from, 0, 2)
        var at = 2
        while (true) {
            if (byte(at) != 255) return null
            val kind = byte(at + 1)
            if (kind == 255) { // Extra bytes are allowed before a marker.
                at++
                continue
            }
            if (kind == 0xD9) break
            val end = at + 2 + short(at + 2)
            if (kind in 0xC0..0xCF && kind != 0xC4 && kind != 0xC8 && kind != 0xCC) {
                if (byte(at + 4) != 8) return null
                height = short(at + 5)
                width = short(at + 7)
                colors = byte(at + 9)
            }
            // The parts come in order. The text "ICC_PROFILE" and two numbers come first.
            if (kind == 0xE2 && end - at > 18 && String(from, at + 4, 11, Charsets.ISO_8859_1) == "ICC_PROFILE") profile.write(from, at + 18, end - at - 18)
            // 0xE0 and 0xEE say how to read the colors. The rest, and comments, are not part of the picture.
            if (kind == 0xE0 || kind == 0xEE || kind !in 0xE0..0xEF && kind != 0xFE) out.write(from, at, end - at)
            at = end
            if (kind != 0xDA) continue
            while (byte(at) != 255 || byte(at + 1) == 0 || byte(at + 1) in 0xD0..0xD7) at++
            out.write(from, end, at - end)
        }
    } catch (e: IndexOutOfBoundsException) { // The file stops too early.
        return null
    }
    out.write(byteArrayOf(-1, 0xD9.toByte()))
    if (width == 0 || height == 0 || colors != 1 && colors != 3) return null
    return Jpeg(width, height, colors, profile.toByteArray().takeIf { it.isNotEmpty() }, out.toByteArray())
}

/** Writes the objects of a PDF in order, and then the table that says where they are. */
private class PdfFile(file: File) : AutoCloseable {
    private val out = file.outputStream().buffered()
    private val places = ArrayList<Int>()
    private var size = 0

    init {
        write("%PDF-1.7\n".toByteArray())
    }

    private fun write(bytes: ByteArray) {
        out.write(bytes)
        size += bytes.size
    }

    fun add(number: Int, text: String) {
        places += size
        write("$number 0 obj $text\nendobj\n".toByteArray())
    }

    /** [start] is the dictionary of the stream without its end. */
    fun add(number: Int, start: String, stream: ByteArray) {
        places += size
        write("$number 0 obj $start/Length ${stream.size}>>stream\n".toByteArray())
        write(stream)
        write("\nendstream\nendobj\n".toByteArray())
    }

    override fun close() = out.use {
        val table = size
        val rows = places.joinToString("") { "%010d 00000 n \n".format(java.util.Locale.ROOT, it) }
        write("xref\n0 ${places.size + 1}\n0000000000 65535 f \n${rows}trailer<</Root 1 0 R/Size ${places.size + 1}>>\nstartxref\n$table\n%%EOF".toByteArray())
    }
}
