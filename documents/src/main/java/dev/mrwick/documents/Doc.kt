package dev.mrwick.documents

import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream

/** What the screens need from a file with a document: a Word file or a text file. */
interface Doc : Closeable {
    /** True for plain text, which cannot keep bold, italic or underline. */
    val plain: Boolean

    /** Reads the text of the document. [changed] is the text with changes that are not in the file yet. Slow. */
    fun body(changed: File? = null): Body

    /** Writes the document with the text in [pieces] to [to]. What you did not change stays the same. Slow. */
    fun write(pieces: List<Piece>, to: File)

    /** Writes the changes that are not in the file yet, in the form that [body] reads. */
    fun draft(pieces: List<Piece>, out: OutputStream)

    /** The name in the file of the picture with the number [id]. */
    fun picture(id: String): String?

    /** The address of a link to a page or a mail address. */
    fun address(id: String): String?

    fun stream(part: String): InputStream?

    /** The text of the note with the number [id]. */
    fun note(id: String, end: Boolean): String

    companion object {
        /** Opens [file]. Its content decides if it is a Word file, and not its [name], except for an empty file. */
        fun open(file: File, name: String): Doc {
            val start = ByteArray(4)
            val count = file.inputStream().use { it.read(start) }
            val zip = count == 4 && start[0] == 'P'.code.toByte() && start[1] == 'K'.code.toByte() && start[2] == 3.toByte() && start[3] == 4.toByte()
            val old = count >= 2 && start[0] == 0xD0.toByte() && start[1] == 0xCF.toByte()
            if (zip || old) return Docx(file)
            if (count <= 0 && name.endsWith(".docx", true)) throw BadFile() // A Word file that is empty is damaged, and a text in it would not open in Word.
            // A file with other bytes at its start, but a zip behind them, is still a Word file. Text has no NUL bytes.
            return try { TextFile(file) } catch (e: BadFile) { Docx(file) }
        }
    }
}
