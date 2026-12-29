package dev.mrwick.pdf

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import dev.mrwick.files.Recents
import dev.mrwick.files.byName
import dev.mrwick.files.chosen
import dev.mrwick.files.disk
import dev.mrwick.pdfium.Opened
import dev.mrwick.pdfium.openPdf
import dev.mrwick.photos.isImage
import dev.mrwick.scan.Draft
import dev.mrwick.scan.R as Scan
import dev.mrwick.scan.scan
import dev.mrwick.scan.scanScreen
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.Row
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.addChoice
import dev.mrwick.ui.choiceList
import dev.mrwick.ui.setScreen
import java.io.IOException

private const val OPEN = 0
const val EDIT = 1
private const val SCAN = 2

private const val PAGE = "page"
private const val PASSWORD = "password"

/** Shows the start screen, or a document if the intent has one. */
class MainActivity : Activity() {
    private var start: StartScreen? = null // Null if a document is on the screen.
    private var reader: Reader? = null
    private var key = "" // The fingerprint of the document in [reader].
    private val recents by lazy { Recents(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uri = intent.data ?: return showStart()
        if (state != null) intent.removeExtra(PAGE) // Android ended the activity. Go back to where you stopped.
        val spinner = ProgressBar(this)
        spinner.visibility = View.INVISIBLE
        spinner.postDelayed({ spinner.visibility = View.VISIBLE }, 300) // No flash on a fast open.
        setScreen(spinner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        openPdf(uri, recents, intent.getStringExtra(PASSWORD)) {
            when (it) {
                is Opened.Pdf -> show(it)
                Opened.Missing -> { recents.remove(uri); showStart(Ui.string.cannot_find) }
                Opened.Broken -> showStart(R.string.cannot_open)
                Opened.Cancelled -> finish()
            }
        }
    }

    private fun show(from: Opened.Pdf) {
        val pages = PagesView(this, from.doc, from.sizes, intent.takeIf { it.hasExtra(PAGE) }?.getIntExtra(PAGE, 0)?.toFloat() ?: recents.position(from.key))
        val copy = from.file.dup() // The reader can close its file before the list has its copy.
        val view = Reader(this, from.name, from.uri, from.key, from.file, from.password, pages)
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
        val screen = StartScreen(this, title = R.string.title, heading = Ui.string.recent, empty = R.string.empty, button = R.string.open_pdf)
        if (message != null) screen.showMessage(message)
        screen.button.setOnClickListener {
            startActivityForResult(chooseFiles, OPEN)
        }
        screen.second.visibility = View.VISIBLE
        screen.second.setText(R.string.new_pdf)
        screen.second.setOnClickListener { askNew() }
        screen.clear.setOnClickListener {
            Ask(this, R.string.clear_title, getString(R.string.clear_text), yes = Ui.string.clear) {
                recents.clear()
                showRecents()
            }.show()
        }
        start = screen
        setScreen(screen)
        showRecents()
    }

    private fun askNew() {
        val ask = Ask(this, R.string.new_pdf, "", yes = Ui.string.done) {}
        ask.yes.visibility = View.GONE // A tap on a row is the answer.
        val list = choiceList()
        val waiting = Draft.of(this).pages.size
        val scan = if (waiting == 0) getString(R.string.scan) else resources.getQuantityString(Scan.plurals.scan_go_on, waiting, waiting)
        addChoice(list, scan, getString(R.string.scan_about)) { ask.dismiss(); startActivityForResult(scanScreen(this), SCAN) }
        addChoice(list, getString(R.string.blank), getString(R.string.blank_about)) { ask.dismiss(); newPage() }
        ask.add(list)
        ask.show()
    }

    /** Opens an empty page to write on. */
    private fun newPage() = disk.execute {
        val page = try { Blanks(this).make(paper()) } catch (e: IOException) { null }
        runOnUiThread {
            if (page == null) start?.showMessage(R.string.cannot_save) else startActivityForResult(pagesScreen(this, listOf(page), first = 0), EDIT)
        }
    }

    private fun showRecents() {
        start?.show(recents.all().map { item ->
            val page = recents.page(item.key) + 1
            Row(
                item.name, item.withSize(this, getString(R.string.page, page, item.pages)),
                recents.preview(item.key), item.locked,
                page.toFloat() / item.pages,
                open = { openScreen(item.uri) },
                remove = { recents.remove(item.uri); showRecents() },
                short = item.withSize(this, getString(R.string.page_short, page, item.pages)),
            )
        })
    }

    /** A document gets its own screen, so Back returns to the start screen. */
    private fun openScreen(uri: Uri) =
        startActivity(readerScreen(this, uri))

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == EDIT) { // You saved a new PDF, so show that one and not the old one.
            startActivity(data ?: return)
            if (reader != null) finish()
            return
        }
        if (request == SCAN) return startActivityForResult(pagesScreen(this, listOf(data?.scan ?: return)), EDIT)
        val uris = data?.chosen().orEmpty()
        val one = uris.singleOrNull()
        if (one != null && !isImage(one)) openScreen(one)
        else if (uris.isNotEmpty()) byName(uris) { startActivityForResult(pagesScreen(this, it), EDIT) }
    }

    override fun onResume() {
        super.onResume()
        showRecents()
        start?.showNewest()
    }

    override fun onPause() {
        super.onPause()
        reader?.let {
            it.pause()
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
        if (reader?.back() != true) super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        reader?.close()
    }
}

/** Opens a PDF to read. Without a [page], it opens where you stopped. */
fun readerScreen(context: Context, uri: Uri, page: Int? = null, password: String? = null): Intent =
    Intent(context, MainActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra(PASSWORD, password)
        .apply { if (page != null) putExtra(PAGE, page) }
