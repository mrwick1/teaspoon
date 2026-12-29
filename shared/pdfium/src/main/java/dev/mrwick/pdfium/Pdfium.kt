package dev.mrwick.pdfium

import android.graphics.Bitmap
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** The PDF engine. PDFium is not thread safe, so make every call on [thread]. */
object Pdfium {
    /** One thread for the whole app. Two open documents must not enter PDFium together. */
    val thread: Executor = Executors.newSingleThreadExecutor { Thread(it).also { new -> own = new } }
    @Volatile private var own: Thread? = null

    /** True on [thread]. Do not wait there for other work on it. */
    val onThread get() = Thread.currentThread() === own

    init {
        System.loadLibrary("teaspoon")
        init()
    }

    private external fun init()

    /** The error from [open] when the password is missing or wrong. */
    const val LOCKED = -4L

    /** Takes ownership of [fd]. Returns a document handle, or an error code if [isError]. */
    external fun open(fd: Int, password: ByteArray? = null): Long

    external fun close(doc: Long)

    /** Frees what PDFium read from the file so far. The document stays open. For an app with many open documents. */
    external fun forget(doc: Long)

    /** Width and height of each page in turn, in points. */
    external fun pageSizes(doc: Long): FloatArray

    /**
     * Draws page [index] into an ARGB_8888 [bitmap], scaled to [width] by [height] with its corner
     * at [left], [top]. The page can be larger than the bitmap. Only the overlap is drawn, and nothing above the row
     * [from] or below the row [to]. Returns false if the page is broken or if [stop] ended the drawing.
     */
    external fun render(doc: Long, index: Int, bitmap: Bitmap, left: Int, top: Int, width: Int, height: Int, from: Int = 0, to: Int = Int.MAX_VALUE): Boolean

    /** While [stop] is true, each [render] ends as soon as it can. The only call that is allowed on another thread. */
    external fun stop(doc: Long, stop: Boolean)

    /**
     * Finds [query] on page [index]. Returns null if the page has no text. If not, returns 5 numbers
     * for each box to mark: the number of the match on the page, then left, top, right and bottom
     * from 0 to 1 across the page.
     */
    external fun find(doc: Long, index: Int, query: String): FloatArray?

    /** Use [fields]. */
    external fun fieldTexts(doc: Long, index: Int): Array<String?>

    /** Use [fill]. */
    external fun fill(doc: Long, pages: IntArray, fields: IntArray, values: Array<String>): Boolean

    /**
     * The text of page [index], in the order of the file. Returns null if the page has no text. If not, returns a
     * String with one line for each line on the page, and a FloatArray with 4 numbers for each line: left, top,
     * right and bottom from 0 to 1 across the page. See [paragraphs].
     */
    external fun text(doc: Long, index: Int): Array<Any>?

    /**
     * The words of page [index], in the order of the file, with 4 numbers for each: left, top, right and bottom from 0 to 1
     * across the page. Returns null if the page has no text.
     */
    external fun words(doc: Long, index: Int): FloatArray?

    /**
     * The text of page [index] as it is in the file, with a new line after each line. Returns null if there is none. If not,
     * returns a String, and a FloatArray with 4 numbers for each of its places: left, top, right and bottom from 0 to 1
     * across the page. All 4 are 0 for a space or a new line that is not in the file.
     */
    external fun letters(doc: Long, index: Int): Array<Any>?

    /** Use [links]. */
    external fun linksOf(doc: Long, index: Int): Array<Any>?

    /** Use [contents]. */
    external fun contentsOf(doc: Long): Array<Any>?

    /** Writes the document to [fd] with no password. Does not close [fd]. */
    external fun saveUnlocked(doc: Long, fd: Int): Boolean

    /**
     * Writes a new PDF to [fd]. Its page number i is page [pages]\[i] of the document [docs]\[[sources]\[i]],
     * with [turns]\[i] quarter turns to the right. No page can be in it twice.
     *
     * [base] is the place in [docs] of a document that keeps its bookmarks and its form. All of its pages
     * must be in the new PDF. With -1, the new PDF gets nothing but the pages. This also happens for a base
     * that PDFium cannot change without damage to the pages.
     *
     * [marks] is a document with things to draw on top, or 0. Its page [marked]\[i] goes on page number i before
     * the turn, with the same top left corner. -1 means nothing.
     *
     * [lights] are highlights, as other PDF apps make them. Each one is the page number i, 0 for a highlight, 1 for a line
     * under the text or 2 for a line through it, red, green and blue from 0 to
     * 255, the count of its boxes, and then left, top, right and bottom of each box from 0 to 1 across the page before the turn.
     *
     * The answers from [fill] are in the new PDF. Without a [base] they are only a picture.
     *
     * [fd] must be open to read and write, and empty. It can hold half a PDF if this returns false.
     */
    external fun save(
        fd: Int, base: Int, docs: LongArray, sources: IntArray, pages: IntArray, turns: IntArray,
        marks: Long = 0, marked: IntArray = IntArray(pages.size) { -1 }, lights: FloatArray = FloatArray(0),
    ): Boolean

    /**
     * The pictures on page [index] that have at least [least] bytes in the file. 7 numbers for each: its number on the
     * page, width and height in dots, width and height on the page in points, and the length and the CRC-32 of its bytes
     * in the file.
     */
    external fun pictures(doc: Long, index: Int, least: Int): DoubleArray

    /**
     * Where the pictures on page [index] are, in the order in which the page draws them. 4 numbers for the part of each
     * one that you can see: left, top, right and bottom from 0 to 1 across the page.
     */
    external fun pictureBoxes(doc: Long, index: Int): FloatArray

    /** Draws picture [number] of page [index] so that it fills the ARGB_8888 [bitmap], which must not be larger. Use [shrink]. */
    external fun picture(doc: Long, index: Int, number: Int, bitmap: Bitmap): Boolean

    /**
     * The text of page [index] in pieces, as the file has it. Use [ChangedPage]. Returns null if there is none. If not:
     * - an IntArray with 3 numbers for each letter: its Unicode, the number of its piece, and 1 if there is a gap before it,
     * - a DoubleArray with x and y of each letter, in points from the top left corner of the page as you see it,
     * - a DoubleArray with 13 numbers for each piece: its matrix (6), the size of the font, the number of the font, the
     *   height above and below the line, the flags of the font, the color, and the way to draw it,
     * - an array with the name of each font.
     */
    external fun pieces(doc: Long, index: Int): Array<Any>?

    /** The width of each letter in the font of the piece with the same place in [pieces], for a font of size 1000. [letters] are Unicode. */
    external fun widths(doc: Long, index: Int, pieces: IntArray, letters: IntArray): FloatArray

    /** Android tags pointers in the top byte, so a valid handle can be negative. Errors are small. */
    fun isError(doc: Long) = doc in -100..0
}
