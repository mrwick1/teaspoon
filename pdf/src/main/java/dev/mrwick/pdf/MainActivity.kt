package dev.mrwick.pdf

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView

/** Shows the start screen, or a document if the intent has one. */
class MainActivity : Activity() {
    private var reader: Reader? = null
    private var key = "" // The fingerprint of the document in [reader].
    private var removed: Uri? = null // Off the list, but Undo still works until you leave the screen.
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
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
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
        setScreen(view, FrameLayout.LayoutParams(-1, -1))
        pages.requestFocus()
        disk.execute {
            try {
                copy.use { recents.add(from.key, from.name, from.uri, pages.count, it) }
            } catch (e: Exception) { // No space, or the file went away. The document is open, so carry on.
            }
        }
    }

    private fun askPassword(from: Document) {
        val field = EditText(this)
        field.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        field.setHint(R.string.password)
        val box = FrameLayout(this)
        val side = (20 * resources.displayMetrics.density).toInt()
        box.setPadding(side, side / 2, side, 0)
        box.addView(field)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.password_title)
            .setMessage(from.name)
            .setView(box)
            .setPositiveButton(R.string.unlock, null)
            .setNegativeButton(R.string.cancel) { it, _ -> it.cancel() }
            .setOnCancelListener {
                from.file.close()
                finish()
            }
            .create()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.show()
        dialog.findViewById<View>(android.R.id.message).accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        field.requestFocus()
        // Set here, because a listener in the builder closes the dialog on a wrong password.
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        button.setOnClickListener {
            button.isEnabled = false // One try at a time.
            open(from, field.text.toString(), onWrongPassword = {
                button.isEnabled = true
                dialog.setMessage(getString(R.string.password_wrong)) // An error on the field would cover the buttons.
                field.selectAll()
            }, onOpen = dialog::dismiss)
        }
        field.setOnEditorActionListener { _, _, _ -> button.performClick() }
    }

    // Start screen

    private fun showStart(message: Int? = null) {
        if (isDestroyed) return
        val screen = layoutInflater.inflate(R.layout.start, null)
        if (message != null) screen.findViewById<TextView>(R.id.message).run {
            setText(message)
            visibility = View.VISIBLE
        }
        screen.findViewById<View>(R.id.open).setOnClickListener {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf"), 0
            )
        }
        screen.findViewById<View>(R.id.clear).setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.clear_title).setMessage(R.string.clear_text)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.clear) { _, _ -> recents.clear(); showRecents() }
                .show()
        }
        screen.findViewById<View>(R.id.scroll).addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) showNewest()
        }
        setScreen(screen, FrameLayout.LayoutParams(-1, -1))
        showRecents()
    }

    /** The newest file is at the bottom, near the thumb. */
    private fun showNewest() {
        val scroll = findViewById<ViewGroup>(R.id.scroll) ?: return
        scroll.post { scroll.scrollTo(0, scroll.getChildAt(0).height) }
    }

    private fun showRecents() {
        val rows = findViewById<ViewGroup>(R.id.recents) ?: return // A document is on the screen.
        val items = recents.all()
        findViewById<View>(R.id.recent_header).visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.empty).visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        rows.removeAllViews()
        for (item in items.asReversed()) {
            val row = layoutInflater.inflate(R.layout.recent, rows, false)
            row.findViewById<TextView>(R.id.name).text = item.name
            row.tooltipText = item.name // A long press shows a name that is too long for the row.
            val page = recents.position(item.key).toInt() + 1
            row.findViewById<TextView>(R.id.place).text = getString(R.string.page, page, item.pages)
            row.findViewById<ImageView>(R.id.spoon).setImageLevel(4700 + 5300 * page / item.pages)
            row.setOnClickListener { openScreen(item.uri) }
            rows.addView(row)
            val remove = row.findViewById<View>(R.id.remove)
            remove.contentDescription = getString(R.string.remove, item.name)
            remove.setOnClickListener {
                forgetRemoved()
                removed = item.uri
                showRecents()
            }
            if (item.uri == removed) showUndo(row)
        }
    }

    private fun showUndo(row: View) {
        row.isEnabled = false
        row.findViewById<View>(R.id.spoon).alpha = 0.4f
        row.findViewById<View>(R.id.remove).visibility = View.GONE
        row.findViewById<TextView>(R.id.name).setTextColor(getColor(R.color.text_quiet))
        row.findViewById<TextView>(R.id.place).setText(R.string.removed)
        val undo = row.findViewById<View>(R.id.undo)
        undo.visibility = View.VISIBLE
        undo.setOnClickListener {
            removed = null
            showRecents()
        }
        // The button that a screen reader was on is gone, so move it to Undo.
        undo.post { undo.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    }

    private fun forgetRemoved() {
        recents.remove(removed ?: return)
        removed = null
    }

    private fun setScreen(view: View, params: FrameLayout.LayoutParams) {
        val root = FrameLayout(this)
        root.fitsSystemWindows = true
        root.addView(view, params)
        setContentView(root)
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
        showNewest()
    }

    override fun onPause() {
        super.onPause()
        forgetRemoved()
        reader?.let { recents.setPosition(key, it.pages.position) }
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
