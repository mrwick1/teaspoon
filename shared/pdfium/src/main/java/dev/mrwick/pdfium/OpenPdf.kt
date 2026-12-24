package dev.mrwick.pdfium

import android.app.Activity
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.text.InputType
import android.text.TextUtils
import dev.mrwick.files.disk
import dev.mrwick.files.fingerprint
import dev.mrwick.files.nameOf
import dev.mrwick.files.Recents
import dev.mrwick.files.seekable
import dev.mrwick.photos.imageToPdf
import dev.mrwick.ui.Ask
import java.io.File

/** What [openPdf] found. */
sealed interface Opened {
    /**
     * An open document. The caller must close [doc] on [Pdfium.thread], and [file]. [key] is the
     * fingerprint, [sizes] comes from [Pdfium.pageSizes], and [password] is null if it needed none.
     */
    class Pdf(
        val uri: Uri, val name: String, val key: String, val file: ParcelFileDescriptor, val doc: Long, val sizes: FloatArray, val password: String?
    ) : Opened {
        val locked get() = password != null
    }

    /** The file was moved or deleted, or its app does not let us read it. */
    object Missing : Opened

    /** The file is damaged, or it is not a PDF. */
    object Broken : Opened

    /** You closed the password dialog. */
    object Cancelled : Opened
}

/** Opens a PDF and asks for the password if it needs one and [password] is not right. Calls [done] on the main thread, but not after the activity ends. */
fun Activity.openPdf(uri: Uri, recents: Recents, password: String? = null, done: (Opened) -> Unit) = disk.execute {
    try {
        val file = seekable(contentResolver.openFileDescriptor(uri, "r")!!, cacheDir)
        val key = fingerprint(file)
        Opening(this, uri, recents.all().find { it.key == key }?.name ?: nameOf(uri), key, file, done).open(password)
    } catch (e: Exception) { // The app that owns the file can throw anything.
        runOnUiThread { if (!isDestroyed) done(Opened.Missing) }
    }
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
                    if (sizes.isNotEmpty() && !isDestroyed) done(Opened.Pdf(uri, name, "", file, doc, sizes, null))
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

private class Opening(
    private val activity: Activity,
    private val uri: Uri,
    private val name: String,
    private val key: String,
    private val file: ParcelFileDescriptor,
    private val done: (Opened) -> Unit,
) {
    private var cancelled = false // You can cancel while a password is being checked.

    /** [onWrongPassword] is null on the first try. */
    fun open(password: String?, onWrongPassword: (() -> Unit)? = null, onOpen: () -> Unit = {}) {
        val other = password?.let(::normal)?.takeIf { it != password }
        // Here, because Cancel can close the file before the thread runs.
        val fd = file.dup().detachFd()
        val again = if (other == null) null else file.dup()
        Pdfium.thread.execute {
            var doc = Pdfium.open(fd, password?.toByteArray())
            if (doc == Pdfium.LOCKED && again != null) doc = Pdfium.open(again.detachFd(), other!!.toByteArray()) else again?.close()
            val sizes = if (Pdfium.isError(doc)) FloatArray(0) else Pdfium.pageSizes(doc)
            activity.runOnUiThread {
                when {
                    cancelled || activity.isFinishing || activity.isDestroyed -> close(doc)
                    doc == Pdfium.LOCKED -> onWrongPassword?.invoke() ?: askPassword()
                    sizes.isEmpty() -> {
                        close(doc)
                        onOpen()
                        done(Opened.Broken)
                    }
                    else -> {
                        onOpen()
                        done(Opened.Pdf(uri, name, key, file, doc, sizes, password))
                    }
                }
            }
        }
    }

    private fun close(doc: Long) {
        if (!Pdfium.isError(doc)) Pdfium.thread.execute { Pdfium.close(doc) }
        file.close()
    }

    private fun askPassword() {
        val ask = Ask(activity, R.string.password_title, name, yes = R.string.unlock) {}
        // One line, so that the keyboard does not cover the buttons on a small screen.
        ask.text.setSingleLine()
        ask.text.ellipsize = TextUtils.TruncateAt.END
        val field = ask.input(R.string.password, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        ask.setOnCancelListener {
            cancelled = true
            file.close()
            done(Opened.Cancelled)
        }
        ask.yes.setOnClickListener { // The card stays open on a wrong password.
            ask.yes.isEnabled = false // One try at a time.
            open(field.text.toString(), onWrongPassword = {
                ask.yes.isEnabled = true
                ask.text.setText(R.string.password_wrong) // An error on the field would cover the buttons.
                field.selectAll()
            }, onOpen = ask::dismiss)
        }
        ask.show()
    }
}
