package dev.mrwick.scan

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import dev.mrwick.files.Recents
import dev.mrwick.files.byName
import dev.mrwick.files.chosen
import dev.mrwick.files.delete
import dev.mrwick.files.deliver
import dev.mrwick.files.disk
import dev.mrwick.files.nameOf
import dev.mrwick.files.sharePdf
import dev.mrwick.files.sharedFile
import dev.mrwick.files.takePhoto
import dev.mrwick.photos.imagesToPdf
import dev.mrwick.ui.Ask
import dev.mrwick.ui.GridDrag
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.placeParts
import dev.mrwick.ui.setScreen
import java.io.File
import java.time.LocalDate

private const val CAMERA = 0
private const val CHOOSE = 1
private const val EDIT = 2
private const val SAVE = 3

private const val HAND_OVER = "hand over"
private const val SCAN = "scan"

/** The [ScanActivity] that does not save. Its result has the [scan], which the app can change and save. */
fun scanScreen(context: Context): Intent = Intent(context, ScanActivity::class.java).putExtra(HAND_OVER, true)

/** The PDF from [scanScreen]. The draft keeps its pages too: clear it when they are safe. */
val Intent.scan: Uri? get() = getStringExtra(SCAN)?.let { Uri.fromFile(File(it)) }

/**
 * The pages of the scan. You add photos, tap a page to change it, and make a PDF of all pages.
 * It saves the PDF itself, or it gives it to the screen that started it: see [scanScreen].
 */
class ScanActivity : Activity() {
    private val draft by lazy { Draft.of(this) }
    private val saved by lazy { Recents(this) }
    private val handOver get() = intent.getBooleanExtra(HAND_OVER, false)
    private var working = false
    private var instead: Int? = null // The page that the next photo replaces.
    private val adapter = Adapter()
    private val waiting = mutableSetOf<Int>() // The pages that this screen waits for.
    private var preview = listOf<Int>() // The order that the grid shows during a drag.
    private var dragged = setOf<Int>()
    private val pictures = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setScreen(layoutInflater.inflate(R.layout.scan_pages, null))
        placeParts(resources.configuration)
        val grid = findViewById<GridView>(R.id.grid)
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, place, _ -> edit(adapter.getItem(place).id) }
        val drag = GridDrag(
            grid,
            show = { order, moving ->
                preview = order
                dragged = moving
                adapter.notifyDataSetChanged()
            },
            end = { order ->
                val id = dragged.firstOrNull()
                dragged = emptySet()
                if (order != null && id != null) draft.move(id, order.indexOf(id))
                refresh()
            },
        )
        grid.setOnItemLongClickListener { _, cell, place, _ -> !working && draft.pages.size > 1 && drag.start(cell, draft.pages.map { it.id }, setOf(adapter.getItem(place).id)) }
        click(Ui.id.back) { finish() }
        click(R.id.take) { takePhoto() }
        click(R.id.choose) { choosePhotos() }
        click(R.id.share) { share() }
        click(R.id.save) { if (handOver) handOver() else chooseName() }
        if (handOver) findViewById<View>(R.id.share).visibility = View.GONE
        click(R.id.delete_all) {
            Ask(this, R.string.scan_delete_all_title, getString(R.string.scan_delete_all_text), Ui.string.delete) { draft.clear(); finish() }.show()
        }
        instead = state?.getInt("instead", 0)?.takeIf { it != 0 }
        if (state == null) {
            // Android can end the whole app while the camera is open. The photo is still there.
            if (draft.camera.length() > 0) addPhoto() else if (draft.pages.isEmpty()) takePhoto()
        }
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putInt("instead", instead ?: 0)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        placeParts(config)
    }

    private fun click(button: Int, action: () -> Unit) = findViewById<View>(button).setOnClickListener { action() }

    private fun tell(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()

    // The screen

    private fun refresh() {
        val count = draft.pages.size
        title = if (count == 0) getString(applicationInfo.labelRes) else resources.getQuantityString(Ui.plurals.pages, count, count)
        findViewById<TextView>(Ui.id.title).text = if (count == 0) "" else title
        findViewById<View>(R.id.no_pages).visibility = if (count == 0) View.VISIBLE else View.GONE
        findViewById<View>(R.id.help).visibility = if (count == 0) View.INVISIBLE else View.VISIBLE
        findViewById<TextView>(R.id.help).setText(if (count > 1) R.string.scan_help_drag else R.string.scan_help)
        findViewById<View>(R.id.delete_all).visibility = if (count == 0) View.INVISIBLE else View.VISIBLE
        // A PDF must not get a page before its corners are set.
        val searching = draft.pages.filter { !it.found }
        for (page in searching) if (waiting.add(page.id)) draft.search(page.id) {
            waiting.remove(page.id)
            if (!isDestroyed) refresh()
        }
        findViewById<TextView>(R.id.save).text = when {
            working -> getString(R.string.scan_working)
            searching.isNotEmpty() -> getString(R.string.scan_searching)
            handOver -> resources.getQuantityString(R.plurals.scan_use, count)
            else -> getString(R.string.scan_save)
        }
        for (id in listOf(R.id.save, R.id.share)) enable(id, count > 0 && !working && searching.isEmpty())
        enable(R.id.delete_all, count > 0 && !working)
        for (id in listOf(R.id.take, R.id.choose, R.id.grid)) enable(id, !working)
        adapter.notifyDataSetChanged()
    }

    private fun enable(id: Int, on: Boolean) = findViewById<View>(id).run {
        isEnabled = on
        alpha = if (on || id == R.id.grid) 1f else 0.4f
    }

    private inner class Adapter : BaseAdapter() {
        /** The pages in the order on the screen. During a drag it is not yet the order of the draft. */
        private val shown get() = if (dragged.isEmpty()) draft.pages else preview.mapNotNull(draft::page)

        override fun getCount() = shown.size
        override fun getItem(place: Int) = shown[place]
        override fun getItemId(place: Int) = shown[place].id.toLong()
        override fun hasStableIds() = true

        override fun getView(place: Int, old: View?, parent: ViewGroup): View {
            val page = shown[place]
            val cell = (old ?: layoutInflater.inflate(R.layout.scan_cell, parent, false)) as Cell
            cell.earlier = !working && place > 0
            cell.later = !working && place < count - 1
            cell.move = { step -> moveBy(page.id, step) }
            cell.tag = page.made
            cell.alpha = if (page.id in dragged) 0.3f else 1f
            cell.contentDescription = getString(R.string.scan_page_number, place + 1)
            cell.findViewById<TextView>(R.id.number).text = "%d".format(place + 1)
            val view = cell.findViewById<ImageView>(R.id.picture)
            val picture = pictures[page.made]
            if (picture != null) view.setImageBitmap(picture)
            else {
                view.setImageResource(Ui.drawable.page_empty)
                if (page.found) draw(cell, page) // Before that the finished page would be made twice.
            }
            return cell
        }
    }

    /** Moves page [id] by [step] places, for a screen reader. */
    private fun moveBy(id: Int, step: Int): Boolean {
        val place = draft.pages.indexOfFirst { it.id == id }
        if (working || place + step !in draft.pages.indices) return false
        draft.move(id, place + step)
        refresh()
        findViewById<GridView>(R.id.grid).announceForAccessibility(getString(R.string.scan_page_number, place + step + 1))
        return true
    }

    /** Also makes the finished page, so that saving is fast later. */
    private fun draw(cell: View, page: ScanPage) = Draft.worker.execute {
        if (isDestroyed || draft.page(page.id) !== page) return@execute
        val picture = pictures[page.made] ?: try {
            small(draft.make(page))
        } catch (e: Exception) { // No space. Saving tells you.
            return@execute
        }
        pictures.put(page.made, picture)
        runOnUiThread { if (cell.tag == page.made) cell.findViewById<ImageView>(R.id.picture).setImageBitmap(picture) }
    }

    private fun small(file: File): Bitmap {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        val side = 124 * resources.displayMetrics.density
        while (options.outHeight / options.inSampleSize > side * 2 || options.outWidth / options.inSampleSize > side * 2) options.inSampleSize *= 2
        return BitmapFactory.decodeFile(file.path, options)!!
    }

    // Add photos

    private fun takePhoto() {
        if (!takePhoto(CAMERA)) tell(getString(R.string.scan_no_camera))
    }

    private fun choosePhotos() = startActivityForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true), CHOOSE
    )

    private fun edit(id: Int) = startActivityForResult(Intent(this, EditActivity::class.java).putExtra("page", id), EDIT)

    private fun addPhoto() {
        val page = draft.add(draft.camera, instead)
        instead = null
        if (page == null) tell(getString(R.string.scan_no_photo)) else edit(page.id)
    }

    private fun addPhotos(uris: List<Uri>) {
        working = uris.isNotEmpty()
        refresh()
        disk.execute {
            for (uri in uris) {
                val copy = File.createTempFile("photo", null, cacheDir)
                val copied = runCatching { contentResolver.openInputStream(uri)!!.use { from -> copy.outputStream().use { from.copyTo(it) } } }.isSuccess
                val name = nameOf(uri)
                runOnUiThread {
                    val page = if (copied) draft.add(copy) else null
                    if (page == null) tell(getString(R.string.scan_not_a_photo, name))
                    copy.delete()
                    if (uri == uris.last()) {
                        working = false
                        if (page != null && uris.size == 1 && !isDestroyed) edit(page.id)
                    }
                    if (!isDestroyed) refresh()
                }
            }
        }
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        when (request) {
            CAMERA -> if (result == RESULT_OK) addPhoto() else { // You closed the camera. You can still choose a photo.
                draft.camera.delete()
                instead = null
            }
            CHOOSE -> byName(data?.chosen().orEmpty(), ::addPhotos)
            EDIT -> when (result) {
                EditActivity.NEXT -> takePhoto()
                EditActivity.AGAIN -> {
                    instead = data?.getIntExtra("page", 0)
                    takePhoto()
                }
            }
            SAVE -> data?.data?.let(::save)
        }
    }

    // Save

    private val name get() = getString(R.string.scan_file_name, LocalDate.now()) + ".pdf"

    private fun chooseName() = startActivityForResult(
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(Intent.EXTRA_TITLE, name), SAVE
    )

    /** Makes the PDF at [to], and calls [done] with the picture of its first page, or null if it did not work. */
    private fun makePdf(to: File, done: (Bitmap?) -> Unit) {
        val pages = draft.pages
        working = true
        refresh()
        Draft.worker.execute {
            val picture = try {
                val made = pages.map(draft::make)
                imagesToPdf(to, made.map { file -> { file.inputStream() } })
                small(made[0])
            } catch (e: Exception) { // No space.
                null
            }
            done(picture?.takeIf { opens(to, pages.size) })
        }
    }

    private fun save(to: Uri) {
        val count = draft.pages.size
        val part = File.createTempFile("save", ".pdf", cacheDir)
        makePdf(part) { picture ->
            disk.execute {
                val done = picture != null && deliver(part, to, count, saved, picture)
                if (picture == null) delete(to) // The file picker made an empty file.
                part.delete()
                val name = nameOf(to)
                runOnUiThread {
                    working = false
                    if (done) draft.clear() // The PDF has everything now.
                    if (!isDestroyed) refresh()
                    when {
                        !done -> tell(getString(R.string.scan_cannot_save))
                        isFinishing || isDestroyed -> tell(getString(Ui.string.saved))
                        else -> Ask(this, Ui.string.saved, name, R.string.scan_open, Ui.string.done) { openPdf(to) }
                            .also { it.setOnDismissListener { finish() } }.show()
                    }
                }
            }
        }
    }

    /** The draft stays until the other screen has saved the pages, so you can still come back to it. */
    private fun handOver() {
        val to = draft.newFile(name)
        makePdf(to) { picture ->
            runOnUiThread {
                working = false
                if (isDestroyed) return@runOnUiThread
                refresh()
                if (picture == null) return@runOnUiThread tell(getString(R.string.scan_cannot_save))
                setResult(RESULT_OK, Intent().putExtra(SCAN, to.path)) // Android refuses the address of a file in a result.
                finish()
            }
        }
    }

    /** Shares the PDF without a saved file. The scan stays, because the other app can fail. */
    private fun share() {
        val folder = File(cacheDir, "share")
        folder.deleteRecursively()
        folder.mkdirs()
        val name = name
        makePdf(File(folder, name)) { picture ->
            runOnUiThread {
                working = false
                if (isDestroyed) return@runOnUiThread
                refresh()
                if (picture == null) tell(getString(R.string.scan_cannot_save))
                else if (!sharePdf(sharedFile(name))) tell(getString(Ui.string.cannot_share))
            }
        }
    }
}

/**
 * Opens the new PDF [file] and counts its pages, so that a broken one never counts as saved.
 * On Android 8, after one broken file, Android refuses the good ones too until the app starts again.
 */
internal fun opens(file: File, count: Int) = try {
    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { PdfRenderer(it).use { pdf -> pdf.pageCount == count } }
} catch (e: Exception) {
    false
}

/** Opens a saved PDF in Teaspoon PDF, or in another app if you do not have it. */
fun Activity.openPdf(uri: Uri) {
    // A file from Recents can have a file address, but only for a PDF that its app gave us once. We make our own PDFs.
    val view = Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/pdf").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    for (app in listOf("com.teaspoonapps.pdf", null)) try {
        return startActivity(view.setPackage(app))
    } catch (e: RuntimeException) { // This app is not on the phone, or the file is gone.
    }
    Toast.makeText(applicationContext, R.string.scan_cannot_open, Toast.LENGTH_LONG).show()
}
