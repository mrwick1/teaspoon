package dev.mrwick.scanner

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.mrwick.files.Recents
import dev.mrwick.scan.Draft
import dev.mrwick.scan.R as Scan
import dev.mrwick.scan.ScanActivity
import dev.mrwick.scan.openPdf
import dev.mrwick.ui.Ask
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
        start = StartScreen(this, title = R.string.title, heading = R.string.saved_heading, empty = R.string.empty, button = R.string.scan)
        start.button.setOnClickListener { startActivity(Intent(this, ScanActivity::class.java)) }
        start.clear.setOnClickListener {
            Ask(this, R.string.clear_title, getString(R.string.clear_text), Ui.string.clear) { saved.clear(); showSaved() }.show()
        }
        setScreen(start)
    }

    private fun showSaved(): Unit = start.show(saved.all().map { item ->
        Row(
            item.name, item.withSize(this, resources.getQuantityString(Ui.plurals.pages, item.pages, item.pages)),
            saved.preview(item.key), locked = false, progress = null,
            open = { openPdf(item.uri) },
            remove = { saved.remove(item.uri); showSaved() },
        )
    })

    override fun onResume() {
        super.onResume()
        showSaved()
        start.showNewest()
        val pages = Draft.of(this).pages.size
        start.button.text = if (pages == 0) getString(R.string.scan) else resources.getQuantityString(Scan.plurals.scan_go_on, pages, pages)
    }
}
