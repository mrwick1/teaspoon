package dev.mrwick.photosize

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import dev.mrwick.photos.Photo
import dev.mrwick.photos.WHOLE
import dev.mrwick.photos.cleanJpeg
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.min

private const val MOST_DOTS = 16_000_000L // More is too much for a weak phone.
private const val FEW_DOTS = 5_000L // Below this, nobody can see what is on the photo.
private const val GOOD = 80 // The JPEG quality that we aim for. Fewer dots look better than a lower quality.
private const val ROOM = 1_500 // Bytes for the date.

/** When the photo was taken. The place, the camera and all the rest stay behind. */
private val DATES = listOf(
    "DateTime", "DateTimeOriginal", "DateTimeDigitized", "SubSecTime", "SubSecTimeOriginal", "SubSecTimeDigitized",
    "OffsetTime", "OffsetTimeOriginal", "OffsetTimeDigitized",
)

/**
 * Writes the photo [from] to [to], as a JPEG with fewer than [limit] bytes. Returns false if that is
 * not possible. Throws if [from] is not a photo. Slow.
 */
fun shrink(from: File, to: File, limit: Long): Boolean {
    val photo = Photo(from)
    val dates = datesOf(from)
    if (from.length() < limit && keepAsItIs(from, to, dates, limit)) return true

    val most = limit - ROOM
    val bytes = ByteArrayOutputStream()
    fun size(page: Bitmap, quality: Int): Int {
        bytes.reset()
        check(page.compress(Bitmap.CompressFormat.JPEG, quality, bytes))
        return bytes.size()
    }

    val all = min(photo.width.toLong() * photo.height, MOST_DOTS)
    var dots = min(all, limit * 10)
    var page = photo.flat(WHOLE, 0, dots.toInt())
    // Twice the dots need about twice the bytes. So the first try says how many dots fit.
    val fit = min(all, dots * most / size(page, GOOD))
    if (fit < dots || fit > dots * 5 / 4) {
        dots = fit.coerceAtLeast(FEW_DOTS)
        page.recycle()
        page = photo.flat(WHOLE, 0, dots.toInt())
    }
    while (true) {
        var best: ByteArray? = null
        var low = 50
        var high = 95
        while (low <= high) {
            val quality = (low + high) / 2
            if (size(page, quality) <= most) {
                best = bytes.toByteArray()
                low = quality + 1
            } else high = quality - 1
        }
        page.recycle()
        if (best != null) {
            to.writeBytes(best)
            setTags(to, dates)
            return to.length() < limit
        }
        if (dots <= FEW_DOTS) return false
        dots = (dots * 2 / 3).coerceAtLeast(FEW_DOTS)
        page = photo.flat(WHOLE, 0, dots.toInt())
    }
}

/** A JPEG that is small enough already keeps its picture, bit for bit. Only the place and the rest go away. */
private fun keepAsItIs(from: File, to: File, dates: Map<String, String>, limit: Long): Boolean {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(from.path, bounds)
    if (bounds.outMimeType != "image/jpeg") return false
    val jpeg = cleanJpeg(from.readBytes()) ?: return false
    to.outputStream().use { out ->
        out.write(jpeg.data, 0, 2)
        // The colors of the photo, in parts of at most 65,000 bytes. Without them, the colors look wrong.
        val profile = jpeg.profile ?: ByteArray(0)
        val starts = profile.indices step 65_000
        starts.forEachIndexed { i, start ->
            val part = profile.copyOfRange(start, min(profile.size, start + 65_000))
            val size = part.size + 16
            out.write(byteArrayOf(-1, 0xE2.toByte(), (size shr 8).toByte(), size.toByte()))
            out.write("ICC_PROFILE".toByteArray() + byteArrayOf(0, (i + 1).toByte(), starts.count().toByte()) + part)
        }
        out.write(jpeg.data, 2, jpeg.data.size - 2)
    }
    val turn = ExifInterface(from.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)
    setTags(to, if (turn in 2..8) dates + (ExifInterface.TAG_ORIENTATION to "$turn") else dates)
    return to.length() < limit
}

private fun datesOf(photo: File): Map<String, String> {
    val exif = try {
        ExifInterface(photo.path)
    } catch (e: Exception) { // Older phones cannot read this from each type of file.
        return emptyMap()
    }
    return DATES.mapNotNull { tag -> exif.getAttribute(tag)?.let { tag to it } }.toMap()
}

private fun setTags(photo: File, tags: Map<String, String>) {
    if (tags.isEmpty()) return
    val exif = ExifInterface(photo.path)
    tags.forEach { (tag, value) -> exif.setAttribute(tag, value) }
    exif.saveAttributes()
}

/** Such as "2026:12:23 14:05:09", or null. */
fun dateOf(photo: File) = datesOf(photo).run { get("DateTimeOriginal") ?: get("DateTime") }

/** The name for the smaller photo. Android's photo picker hides the real name behind a number, so then the [date] is the name. */
fun jpegName(name: String, date: String?): String {
    val base = name.substringBeforeLast('.')
    return when {
        base.any { !it.isDigit() } -> base
        date == null -> "Photo"
        else -> "Photo " + date.take(10).replace(':', '-') + date.drop(10).replace(':', '.')
    } + ".jpg"
}
