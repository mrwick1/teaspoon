package dev.mrwick.scanner

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import dev.mrwick.pdfium.Recents
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.Row
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.setScreen

/** The start screen: the PDFs that you saved, and the button to scan. */
class MainActivity : Activity() {
    private lateinit var start: StartScreen
    private val saved by lazy { Recents(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        start = StartScreen(this, heading = R.string.saved_heading, empty = R.string.empty, button = R.string.scan)
        start.button.setOnClickListener { startActivity(Intent(this, ScanActivity::class.java)) }
        start.clear.setOnClickListener {
            AlertDialog.Builder(this).setTitle(R.string.clear_title).setMessage(R.string.clear_text)
                .setNegativeButton(Ui.string.cancel, null)
                .setPositiveButton(Ui.string.clear) { _, _ -> saved.clear(); showSaved() }
                .show()
        }
        setScreen(start)
    }

    private fun showSaved(): Unit = start.show(saved.all().map { item ->
        Row(
            item.name, resources.getQuantityString(R.plurals.pages, item.pages, item.pages),
            BitmapFactory.decodeFile(saved.preview(item.key).path), locked = false, progress = 1f,
            open = { openPdf(item.uri) },
            remove = { saved.remove(item.uri); showSaved() },
        )
    })

    override fun onResume() {
        super.onResume()
        showSaved()
        start.showNewest()
        val pages = Draft.of(this).pages.size
        start.button.text = if (pages == 0) getString(R.string.scan) else resources.getQuantityString(R.plurals.go_on, pages, pages)
    }
}

/** Opens a saved PDF in Teaspoon PDF, or in another app if you do not have it. */
fun Activity.openPdf(uri: Uri) {
    // A file from Recents can have a file address, but only for a PDF that its app gave us once. We make our own PDFs.
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    for (app in listOf("dev.mrwick.pdf", null)) try {
        return startActivity(view.setPackage(app))
    } catch (e: RuntimeException) { // This app is not on the phone, or the file is gone.
    }
    Toast.makeText(applicationContext, R.string.cannot_open, Toast.LENGTH_LONG).show()
}
