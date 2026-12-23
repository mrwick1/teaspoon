package dev.mrwick.pdf

import android.graphics.Bitmap

/** The PDF engine. PDFium is not thread safe: make every call from one thread at a time. */
object Pdfium {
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

    /** Draws page [index] over the whole of [bitmap], which must be ARGB_8888. */
    external fun render(doc: Long, index: Int, bitmap: Bitmap): Boolean

    /** Android tags pointers in the top byte, so a valid handle can be negative. Errors are small. */
    fun isError(doc: Long) = doc in -100..0
}
