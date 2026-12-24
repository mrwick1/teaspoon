package dev.mrwick.pdf

import android.content.Context
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.util.SizeF
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/** The countries that use Letter paper. The others use A4. The list is from the Unicode CLDR. */
private val letter = setOf("BZ", "CA", "CL", "CO", "CR", "GT", "MX", "NI", "PA", "PH", "PR", "SV", "US", "VE")

/** The paper of the country that the phone is set to, in points. */
fun paper(country: String = Locale.getDefault().country) = if (country in letter) SizeF(612f, 792f) else SizeF(595f, 842f)

/** Empty pages. Each one is a PDF in the storage of the app until the screen that uses it closes. */
class Blanks(private val context: Context) {
    private val folder = File(context.filesDir, "blank")

    /** Writes a PDF with one empty page. */
    fun make(size: SizeF): Uri {
        val now = System.currentTimeMillis()
        // Android can end the app before the screen closes. After a week nobody comes back to it.
        folder.listFiles().orEmpty().filter { now - it.lastModified() > 7 * 24 * 3_600_000L }.forEach { it.deleteRecursively() }
        folder.mkdirs()
        val file = File(File.createTempFile("page", "", folder).also { it.delete(); it.mkdir() }, context.getString(R.string.new_pdf) + ".pdf")
        val pdf = PdfDocument()
        try {
            pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(size.width.roundToInt(), size.height.roundToInt(), 1).create()))
            file.outputStream().use(pdf::writeTo)
        } finally {
            pdf.close()
        }
        return Uri.fromFile(file)
    }

    /** True if [uri] is from [make]. */
    fun made(uri: Uri) = folderOf(uri) != null

    /** Deletes a page from [make], and nothing else. */
    fun delete(uri: Uri) {
        folderOf(uri)?.deleteRecursively()
    }

    private fun folderOf(uri: Uri) = uri.takeIf { it.scheme == "file" }?.let { File(it.path!!).parentFile }?.takeIf { it.parentFile == folder }
}
