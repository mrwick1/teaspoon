package dev.mrwick.pdftools

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import dev.mrwick.pdfium.Recents
import dev.mrwick.pdfium.disk
import dev.mrwick.pdfium.nameOf
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.Row
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.setScreen

/** The start screen: the PDFs that you saved, and the button to choose files. */
class MainActivity : Activity() {
    private lateinit var start: StartScreen
    private val saved by lazy { Recents(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        start = StartScreen(this, heading = R.string.saved_heading, empty = R.string.empty, button = R.string.choose)
        start.button.setOnClickListener { startActivityForResult(chooseFiles, 0) }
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
            open = { startActivity(pagesScreen(this, listOf(item.uri))) },
            remove = { saved.remove(item.uri); showSaved() },
        )
    })

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uris = data?.chosen().orEmpty()
        if (uris.isNotEmpty()) byName(uris) { startActivity(pagesScreen(this, it)) }
    }

    override fun onResume() {
        super.onResume()
        showSaved()
        start.showNewest()
    }
}

/** Android's file picker, for one or more PDFs and images. */
val chooseFiles: Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/*")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)

/** The files in the answer of [chooseFiles], or in what another app sends. */
fun Intent.chosen(): List<Uri> {
    val several = clipData?.let { clip -> List(clip.itemCount) { clip.getItemAt(it).uri } }.orEmpty().filterNotNull()
    return several.ifEmpty { listOfNotNull(data) }
}

/** The file picker gives the files in a random order. By name is what you see in most lists, and it puts photos in the order that you took them. */
fun Activity.byName(uris: List<Uri>, done: (List<Uri>) -> Unit) = disk.execute {
    val sorted = uris.map { nameOf(it) to it }.sortedBy { sortKey(it.first) }.map { it.second }
    runOnUiThread { if (!isDestroyed) done(sorted) }
}

/** Puts "Page 2" before "Page 10". */
fun sortKey(name: String) = name.lowercase().replace(Regex("[0-9]+")) { it.value.padStart(20, '0') }

private fun pagesScreen(context: Context, uris: List<Uri>): Intent {
    val intent = Intent(context, PagesActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    intent.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
    return intent
}
