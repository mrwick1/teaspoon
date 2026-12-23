package dev.mrwick.pdf

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import dev.mrwick.pdfium.PagesView
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.R as Pages
import dev.mrwick.pdfium.disk
import dev.mrwick.pdfium.fingerprint
import dev.mrwick.pdfium.seekable
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.Row
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.setScreen
import java.io.IOException

/** Shows the start screen, or a document if the intent has one. */
class MainActivity : Activity() {
    private var start: StartScreen? = null // Null if a document is on the screen.
    private var reader: Reader? = null
    private var key = "" // The fingerprint of the document in [reader].
    private val recents by lazy { Recents(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uri = intent.data ?: return showStart()
        val spinner = ProgressBar(this)
        spinner.visibility = View.INVISIBLE
        spinner.postDelayed({ spinner.visibility = View.VISIBLE }, 300) // No flash on a fast open.
        setScreen(spinner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        disk.execute { fetch(uri) }
    }

    // Open a document

    private fun fetch(uri: Uri) {
        try {
            val file = seekable(contentResolver.openFileDescriptor(uri, "r")!!, cacheDir)
            val key = fingerprint(file)
            open(Document(uri, recents.all().find { it.key == key }?.name ?: nameOf(uri), key, file), null)
        } catch (e: Exception) { // The app that owns the file can throw anything.
            recents.remove(uri)
            runOnUiThread { showStart(R.string.cannot_find) }
        }
    }

    private class Document(val uri: Uri, val name: String, val key: String, val file: ParcelFileDescriptor)

    private fun nameOf(uri: Uri): String {
        val name = try {
            contentResolver.query(uri, null, null, null, null)?.use {
                fun text(column: String) = it.getColumnIndex(column).let { i -> if (i < 0) null else it.getString(i) }
                // Older phones have no name for a PDF in their own file list, only its path.
                if (it.moveToFirst()) text(OpenableColumns.DISPLAY_NAME) ?: text("_data")?.substringAfterLast('/') else null
            }
        } catch (e: Exception) { // As above. A name is not worth a failed open.
            null
        }
        return name ?: uri.lastPathSegment ?: getString(R.string.app_name)
    }

    /** [onWrongPassword] is null on the first try. */
    private fun open(from: Document, password: String?, onWrongPassword: (() -> Unit)? = null, onOpen: () -> Unit = {}) {
        val fd = from.file.dup().detachFd() // Here, because Cancel can close the file before the thread runs.
        Pdfium.thread.execute {
            val doc = Pdfium.open(fd, password?.toByteArray())
            val sizes = if (Pdfium.isError(doc)) FloatArray(0) else Pdfium.pageSizes(doc)
            val start = recents.position(from.key)
            runOnUiThread {
                when {
                    isFinishing || isDestroyed -> {
                        if (!Pdfium.isError(doc)) Pdfium.thread.execute { Pdfium.close(doc) }
                        from.file.close()
                    }
                    doc == Pdfium.LOCKED -> onWrongPassword?.invoke() ?: askPassword(from)
                    sizes.isEmpty() -> {
                        if (!Pdfium.isError(doc)) Pdfium.thread.execute { Pdfium.close(doc) }
                        from.file.close()
                        onOpen()
                        showStart(R.string.cannot_open)
                    }
                    else -> {
                        onOpen()
                        show(from, PagesView(this, doc, sizes, start), password != null)
                    }
                }
            }
        }
    }

    private fun show(from: Document, pages: PagesView, locked: Boolean) {
        val copy = from.file.dup() // The reader can close its file before the list has its copy.
        val view = Reader(this, from.name, from.uri, from.key, from.file, locked, pages)
        reader = view
        key = from.key
        setScreen(view)
        pages.requestFocus()
        disk.execute {
            try {
                copy.use { recents.add(from.key, from.name, from.uri, pages.count, locked, it) }
            } catch (e: Exception) { // No space, or the file went away. The document is open, so carry on.
            }
        }
    }

    private fun askPassword(from: Document) {
        val field = EditText(this)
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        field.setHint(R.string.password)
        field.typeface = Typeface.DEFAULT // Android gives a password field another font.
        // The message part of the dialog is taller, and then the keyboard covers the buttons on a small screen.
        val message = TextView(this)
        message.setTextAppearance(android.R.style.TextAppearance_Material_Subhead)
        message.setSingleLine()
        message.ellipsize = TextUtils.TruncateAt.END
        message.text = from.name
        message.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        val box = LinearLayout(this)
        box.orientation = LinearLayout.VERTICAL
        val side = (24 * resources.displayMetrics.density).toInt()
        box.setPadding(side, 0, side, 0)
        box.addView(message)
        box.addView(field)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.password_title)
            .setView(box)
            .setPositiveButton(R.string.unlock, null)
            .setNegativeButton(Ui.string.cancel) { it, _ -> it.cancel() }
            .setOnCancelListener {
                from.file.close()
                finish()
            }
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        field.requestFocus()
        // Set here, because a listener in the builder closes the dialog on a wrong password.
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.setOnClickListener {
            button.isEnabled = false // One try at a time.
            open(from, field.text.toString(), onWrongPassword = {
                button.isEnabled = true
                message.setText(R.string.password_wrong) // An error on the field would cover the buttons.
                field.selectAll()
            }, onOpen = dialog::dismiss)
        }
        field.setOnEditorActionListener { _, _, _ -> button.performClick() }
    }

    // Start screen

    private fun showStart(message: Int? = null) {
        if (isDestroyed) return
        val screen = StartScreen(this, heading = R.string.recent, empty = R.string.empty, button = R.string.open_pdf)
        if (message != null) screen.showMessage(message)
        screen.button.setOnClickListener {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf"), 0
            )
        }
        screen.clear.setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.clear_title).setMessage(R.string.clear_text)
                .setNegativeButton(Ui.string.cancel, null)
                .setPositiveButton(Ui.string.clear) { _, _ -> recents.clear(); showRecents() }
                .show()
        }
        start = screen
        setScreen(screen)
        showRecents()
    }

    private fun showRecents() {
        start?.show(recents.all().map { item ->
            val page = recents.page(item.key) + 1
            Row(
                item.name, getString(Pages.string.page, page, item.pages),
                if (item.locked) null else BitmapFactory.decodeFile(recents.preview(item.key).path), item.locked,
                page.toFloat() / item.pages,
                open = { openScreen(item.uri) },
                remove = { recents.remove(item.uri); showRecents() },
            )
        })
    }

    /** A document gets its own screen, so Back returns to the start screen. */
    private fun openScreen(uri: Uri) =
        startActivity(Intent(this, javaClass).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        openScreen(data?.data ?: return)
    }

    override fun onResume() {
        super.onResume()
        showRecents()
        start?.showNewest()
    }

    override fun onPause() {
        super.onPause()
        reader?.let {
            val page = it.pages.currentPage()
            if (!it.locked) savePreview(it.pages, page != recents.page(key))
            recents.setPosition(key, it.pages.position, page)
        }
    }

    private fun savePreview(pages: PagesView, moved: Boolean) {
        val picture = pages.preview(
            resources.getDimensionPixelSize(Ui.dimen.preview_width), resources.getDimensionPixelSize(Ui.dimen.preview_height)
        )
        if (picture == null && !moved) return // You left before the page was drawn. The old picture is still right.
        try {
            recents.setPreview(key, picture)
        } catch (e: IOException) { // No space. The list shows an empty page.
        }
    }

    @Deprecated("The manifest turns off the new Back callback, so this runs on every version.")
    override fun onBackPressed() {
        if (reader?.closeSearch() != true) super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        reader?.close()
    }
}
