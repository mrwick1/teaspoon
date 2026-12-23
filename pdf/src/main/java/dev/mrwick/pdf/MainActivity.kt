package dev.mrwick.pdf

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import dev.mrwick.pdfium.Opened
import dev.mrwick.pdfium.PagesView
import dev.mrwick.pdfium.R as Pages
import dev.mrwick.pdfium.Recents
import dev.mrwick.pdfium.disk
import dev.mrwick.pdfium.openPdf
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
        openPdf(uri, recents) {
            when (it) {
                is Opened.Pdf -> show(it)
                Opened.Missing -> { recents.remove(uri); showStart(R.string.cannot_find) }
                Opened.Broken -> showStart(R.string.cannot_open)
                Opened.Cancelled -> finish()
            }
        }
    }

    private fun show(from: Opened.Pdf) {
        val pages = PagesView(this, from.doc, from.sizes, recents.position(from.key))
        val copy = from.file.dup() // The reader can close its file before the list has its copy.
        val view = Reader(this, from.name, from.uri, from.key, from.file, from.locked, pages)
        reader = view
        key = from.key
        setScreen(view)
        pages.requestFocus()
        disk.execute {
            try {
                copy.use { recents.add(from.key, from.name, from.uri, pages.count, from.locked, it) }
            } catch (e: Exception) { // No space, or the file went away. The document is open, so carry on.
            }
        }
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
                short = getString(Pages.string.page_short, page, item.pages),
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
            resources.getDimensionPixelSize(Ui.dimen.picture_width), resources.getDimensionPixelSize(Ui.dimen.picture_height)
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
