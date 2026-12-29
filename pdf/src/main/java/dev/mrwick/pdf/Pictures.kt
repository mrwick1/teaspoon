package dev.mrwick.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import dev.mrwick.photos.Photo
import dev.mrwick.photos.WHOLE
import java.io.File

/** Photos and stamps that you put on a page. Each one is a file in the storage of the app until the screen that uses it closes. */
class Pictures(private val context: Context) {
    private val folder = File(context.filesDir, "pictures")
    private val made = ArrayList<File>()

    /** Makes a copy of a photo that is not too big for a weak phone. The clear parts of a stamp stay clear. Slow. */
    fun add(uri: Uri): Picture {
        val now = System.currentTimeMillis()
        // Android can end the app before the screen closes. After a week nobody comes back to it.
        folder.listFiles().orEmpty().filter { now - it.lastModified() > 7 * 24 * 3_600_000L }.forEach { it.delete() }
        folder.mkdirs()
        val copy = File.createTempFile("photo", null, context.cacheDir)
        val file = File.createTempFile("picture", null, folder)
        synchronized(made) { made += file }
        try {
            context.contentResolver.openInputStream(uri)!!.use { from -> copy.outputStream().use(from::copyTo) }
            val picture = Photo(copy).flat(WHOLE, 0, most = 2_000_000, paper = Color.TRANSPARENT)
            // A JPEG is much smaller, but it has no clear parts.
            val type = if (picture.isClear()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
            file.outputStream().use { check(picture.compress(type, 92, it)) }
            picture.recycle()
            return Picture(file)
        } catch (e: Throwable) {
            file.delete()
            throw e
        } finally {
            copy.delete()
        }
    }

    /** Deletes the files from [add] and the ones on [pages]. */
    fun delete(pages: List<Page>) {
        val all = synchronized(made) { made.toList() } + pages.flatMap { it.marks }.mapNotNull { (it.thing as? Picture)?.file }
        all.forEach { it.delete() }
    }
}

/** Many pictures of a screen say that they can have clear parts, but have none. */
private fun Bitmap.isClear(): Boolean {
    val line = IntArray(width)
    return hasAlpha() && (0 until height).any { y ->
        getPixels(line, 0, width, 0, y, width, 1)
        line.any { Color.alpha(it) < 255 }
    }
}
