package dev.mrwick.pdf

import android.graphics.Bitmap
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** The PDF engine. PDFium is not thread safe, so make every call on [thread]. */
object Pdfium {
    /** One thread for the whole app. Two open documents must not enter PDFium together. */
    val thread: Executor = Executors.newSingleThreadExecutor()

    init {
        System.loadLibrary("teaspoon")
        init()
    }

    private external fun init()

    /** Takes ownership of [fd]. Returns a document handle, or an error code if [isError]. */
    external fun open(fd: Int): Long

    external fun close(doc: Long)

    /** Width and height of each page in turn, in points. */
    external fun pageSizes(doc: Long): FloatArray

    /**
     * Draws page [index] into an ARGB_8888 [bitmap], scaled to [width] by [height] with its corner
     * at [left], [top]. The page can be larger than the bitmap. Only the overlap is drawn.
     */
    external fun render(doc: Long, index: Int, bitmap: Bitmap, left: Int, top: Int, width: Int, height: Int): Boolean

    /** Android tags pointers in the top byte, so a valid handle can be negative. Errors are small. */
    fun isError(doc: Long) = doc in -100..0
}
