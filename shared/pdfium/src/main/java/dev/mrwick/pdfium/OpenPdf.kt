package dev.mrwick.pdfium

import android.app.Activity
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import dev.mrwick.ui.Ask

/** What [openPdf] found. */
sealed interface Opened {
    /**
     * An open document. The caller must close [doc] on [Pdfium.thread], and [file]. [key] is the
     * fingerprint, [sizes] comes from [Pdfium.pageSizes], and [locked] means that it needed a password.
     */
    class Pdf(
        val uri: Uri, val name: String, val key: String, val file: ParcelFileDescriptor, val doc: Long, val sizes: FloatArray, val locked: Boolean
    ) : Opened

    /** The file was moved or deleted, or its app does not let us read it. */
    object Missing : Opened

    /** The file is damaged, or it is not a PDF. */
    object Broken : Opened

    /** You closed the password dialog. */
    object Cancelled : Opened
}

/** Opens a PDF and asks for the password if it needs one. Calls [done] on the main thread, but not after the activity ends. */
fun Activity.openPdf(uri: Uri, recents: Recents, done: (Opened) -> Unit) = disk.execute {
    try {
        val file = seekable(contentResolver.openFileDescriptor(uri, "r")!!, cacheDir)
        val key = fingerprint(file)
        Opening(this, uri, recents.all().find { it.key == key }?.name ?: nameOf(uri), key, file, done).open(null)
    } catch (e: Exception) { // The app that owns the file can throw anything.
        runOnUiThread { if (!isDestroyed) done(Opened.Missing) }
    }
}

/** The name that a person knows for [uri]. */
fun Activity.nameOf(uri: Uri): String {
    val name = try {
        contentResolver.query(uri, null, null, null, null)?.use {
            fun text(column: String) = it.getColumnIndex(column).let { i -> if (i < 0) null else it.getString(i) }
            // Older phones have no name for a PDF in their own file list, only its path.
            if (it.moveToFirst()) text(OpenableColumns.DISPLAY_NAME) ?: text("_data")?.substringAfterLast('/') else null
        }
    } catch (e: Exception) { // As above. A name is not worth a failed open.
        null
    }
    return name ?: uri.lastPathSegment ?: getString(applicationInfo.labelRes)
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
        val fd = file.dup().detachFd() // Here, because Cancel can close the file before the thread runs.
        Pdfium.thread.execute {
            val doc = Pdfium.open(fd, password?.toByteArray())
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
                        done(Opened.Pdf(uri, name, key, file, doc, sizes, password != null))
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
