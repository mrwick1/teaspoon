package dev.mrwick.pdf

import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseOutputStream
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import dev.mrwick.pdfium.PagesView
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.disk
import java.io.FileInputStream

/** Hands the PDF to Android's print screen, which does the rest. */
class Printing(
    private val name: String,
    private val pages: PagesView,
    private val file: ParcelFileDescriptor,
    private val locked: Boolean,
) : PrintDocumentAdapter() {

    override fun onLayout(
        old: PrintAttributes?, new: PrintAttributes, cancel: CancellationSignal, callback: LayoutResultCallback, extras: Bundle?
    ) {
        if (cancel.isCanceled) return callback.onLayoutCancelled()
        val info = PrintDocumentInfo.Builder(name)
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(pages.count)
            .build()
        callback.onLayoutFinished(info, false) // The PDF is the same for every paper size.
    }

    override fun onWrite(
        ranges: Array<PageRange>, to: ParcelFileDescriptor, cancel: CancellationSignal, callback: WriteResultCallback
    ) {
        // The print screen cannot ask for a password, so it gets an unlocked copy.
        (if (locked) Pdfium.thread else disk).execute {
            val done = try {
                if (pages.closed) false
                else if (locked) Pdfium.saveUnlocked(pages.doc, to.fd)
                else {
                    val from = FileInputStream(file.fileDescriptor).channel
                    AutoCloseOutputStream(to.dup()).channel.use { out ->
                        var at = 0L
                        while (at < from.size() && !cancel.isCanceled) at += from.transferTo(at, from.size() - at, out).also { check(it > 0) }
                    }
                    true
                }
            } catch (e: Exception) { // The file or the print screen went away.
                false
            }
            if (cancel.isCanceled) callback.onWriteCancelled()
            else if (done) callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
            else callback.onWriteFailed(null)
        }
    }
}
