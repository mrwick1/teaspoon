package dev.mrwick.pdfium

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import dev.mrwick.ui.R as Ui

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
        val field = EditText(activity)
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        field.setHint(R.string.password)
        field.typeface = Typeface.DEFAULT // Android gives a password field another font.
        // The message part of the dialog is taller, and then the keyboard covers the buttons on a small screen.
        val message = TextView(activity)
        message.setTextAppearance(android.R.style.TextAppearance_Material_Subhead)
        message.setSingleLine()
        message.ellipsize = TextUtils.TruncateAt.END
        message.text = name
        message.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val box = LinearLayout(activity)
        box.orientation = LinearLayout.VERTICAL
        val side = (24 * activity.resources.displayMetrics.density).toInt()
        box.setPadding(side, 0, side, 0)
        box.addView(message)
        box.addView(field)
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.password_title)
            .setView(box)
            .setPositiveButton(R.string.unlock, null)
            .setNegativeButton(Ui.string.cancel) { it, _ -> it.cancel() }
            .setOnCancelListener {
                cancelled = true
                file.close()
                done(Opened.Cancelled)
            }
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
        // Set here, because a listener in the builder closes the dialog on a wrong password.
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.setOnClickListener {
            button.isEnabled = false // One try at a time.
            open(field.text.toString(), onWrongPassword = {
                button.isEnabled = true
                message.setText(R.string.password_wrong) // An error on the field would cover the buttons.
                field.selectAll()
            }, onOpen = dialog::dismiss)
        }
        field.setOnEditorActionListener { _, _, _ -> button.performClick() }
    }
}
