package dev.mrwick.pdftools

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import android.provider.DocumentsContract
import android.util.LruCache
import android.view.DragEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.BaseAdapter
import android.widget.GridView
import android.widget.TextView
import android.widget.Toast
import dev.mrwick.pdfium.Opened
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.Recents
import dev.mrwick.pdfium.disk
import dev.mrwick.pdfium.fingerprint
import dev.mrwick.pdfium.nameOf
import dev.mrwick.pdfium.openPdf
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.setScreen
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt

private const val ADD = 0
private const val SAVE = 1

/** Shows the pages of one or more PDFs and images. An image is a page. You move, turn and delete them, and save the result as a new PDF. */
class PagesActivity : Activity() {
    private val pages = Pages()
    private val sources = ArrayList<Opened.Pdf>()
    private val images = HashSet<Int>() // The places in [sources] of the images.
    private val saved by lazy { Recents(this) }
    private val waiting = ArrayDeque<Uri>() // Files to open, one after the other. Each can ask for a password.
    private var opening: Uri? = null
    private var restoring: Restoring? = null
    private var restored = false
    private var saving = false
    private var saveTo: Uri? = null // The file picker can answer before the PDFs are open again.
    private var lastSaved: List<Page>? = null

    private lateinit var grid: GridView
    private val adapter = Adapter()
    private val pictures = object : LruCache<Pair<Int, Int>, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: Pair<Int, Int>, value: Bitmap) = value.byteCount
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setScreen(layoutInflater.inflate(R.layout.pages, null))
        grid = findViewById(R.id.grid)
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, place, _ -> pages.toggle(pages.all[place].id); refresh() }
        grid.setOnItemLongClickListener { _, cell, place, _ -> startDrag(cell, pages.all[place].id) }
        grid.setOnDragListener(Dragging())
        findViewById<View>(Ui.id.back).setOnClickListener { leave() }
        click(R.id.undo) { pages.undo() }
        click(R.id.select_all) { pages.selectAll() }
        click(R.id.unselect) { pages.unselect() }
        click(R.id.rotate) { pages.turnSelected() }
        click(R.id.delete) { pages.deleteSelected() }
        findViewById<View>(R.id.add).setOnClickListener { startActivityForResult(chooseFiles, ADD) }
        findViewById<View>(R.id.save).setOnClickListener { chooseName() }
        if (state == null) waiting += intent.chosen()
        else {
            val files = state.uris("files")
            val list = state.getIntArray("pages")!!.asList().chunked(4) { (id, source, index, turns) -> Page(id, source, index, turns) }
            restoring = Restoring(files.size, list, state.getIntArray("selected")!!.toSet())
            restored = state.getBoolean("changed")
            waiting += files + state.uris("waiting")
        }
        openNext()
        refresh()
    }

    private fun click(button: Int, action: () -> Unit) = findViewById<View>(button).setOnClickListener { action(); refresh() }

    // Open

    /** The state from before Android ended the activity. A phone with little memory does that while the file picker is open. */
    private class Restoring(val files: Int, val pages: List<Page>, val selected: Set<Int>) {
        var tried = 0
    }

    @Suppress("DEPRECATION") // The new call needs Android 13.
    private fun Bundle.uris(key: String) = getParcelableArrayList<Uri>(key).orEmpty()

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        val old = restoring
        val again = if (old == null) sources.map { it.uri } else (sources.map { it.uri } + listOfNotNull(opening) + waiting).take(old.files)
        out.putParcelableArrayList("files", ArrayList(again))
        out.putParcelableArrayList("waiting", ArrayList((listOfNotNull(opening) + waiting).filter { it !in again }))
        out.putIntArray("pages", (old?.pages ?: pages.all).flatMap { listOf(it.id, it.source, it.index, it.turns) }.toIntArray())
        out.putIntArray("selected", (old?.selected ?: pages.selected).toIntArray())
        out.putBoolean("changed", changed)
    }

    /** Runs when each old file was tried. Without all of them, the old order means nothing. */
    private fun restore(old: Restoring) {
        restoring = null
        if (sources.size == old.files) pages.restore(old.pages, old.selected)
        else {
            sources.forEachIndexed { i, it -> pages.add(i, it.sizes.size / 2) }
            saveTo?.let(::giveUp)
            saveTo = null
        }
    }

    private fun openNext() {
        restoring?.let { if (it.tried++ == it.files) restore(it) }
        val uri = waiting.removeFirstOrNull()
        opening = uri
        val spinner = findViewById<View>(R.id.spinner)
        // No flash on a fast open.
        if (uri != null) spinner.postDelayed({ if (opening != null && sources.isEmpty()) spinner.visibility = View.VISIBLE }, 300)
        else spinner.visibility = View.GONE
        if (uri == null) {
            if (sources.isEmpty()) return finish()
            refresh()
            saveTo?.let { save(pages.toSave, it) }
            saveTo = null
            return
        }
        val image = isImage(uri)
        val done = { it: Opened ->
            when (it) {
                is Opened.Pdf -> {
                    if (image) images += sources.size
                    sources += it
                    if (restoring == null) pages.add(sources.size - 1, it.sizes.size / 2)
                    spinner.visibility = View.GONE
                }
                Opened.Missing -> tell(getString(R.string.cannot_find))
                Opened.Broken -> tell(getString(R.string.cannot_open_named, nameOf(uri)))
                Opened.Cancelled -> Unit
            }
            refresh()
            openNext()
        }
        if (image) openImage(uri, done) else openPdf(uri, saved, done)
    }

    private fun tell(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()

    // The screen

    private fun refresh() {
        val chosen = pages.selected.size
        findViewById<TextView>(Ui.id.title).text = when {
            chosen > 0 -> resources.getQuantityString(R.plurals.selected, chosen, chosen)
            sources.size == 1 -> sources[0].name
            sources.size > 1 -> resources.getQuantityString(R.plurals.files, sources.size, sources.size)
            else -> ""
        }
        findViewById<View>(R.id.undo).visibility = if (pages.canUndo) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.for_all).visibility = if (chosen == 0) View.VISIBLE else View.GONE
        findViewById<View>(R.id.for_selected).visibility = if (chosen == 0) View.GONE else View.VISIBLE
        findViewById<View>(R.id.no_pages).visibility = if (pages.all.isEmpty() && sources.isNotEmpty()) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.save).run {
            text = when {
                saving -> getString(R.string.saving)
                chosen in 1 until pages.all.size -> resources.getQuantityString(R.plurals.save_selected, chosen, chosen)
                else -> getString(R.string.save)
            }
            isEnabled = !saving && opening == null && pages.all.isNotEmpty()
            alpha = if (isEnabled) 1f else 0.4f
        }
        adapter.show(pages.all)
    }

    private inner class Adapter : BaseAdapter() {
        /** The order on the screen. During a drag it is not yet the order in [pages]. */
        var order = listOf<Page>()
            private set
        var dragged = setOf<Int>()

        fun show(new: List<Page>) {
            order = new
            notifyDataSetChanged()
        }

        override fun getCount() = order.size
        override fun getItem(place: Int) = order[place]
        override fun getItemId(place: Int) = order[place].id.toLong()
        override fun hasStableIds() = true

        override fun getView(place: Int, old: View?, parent: ViewGroup): View {
            val cell = old as? PageCell ?: PageCell(this@PagesActivity).apply { accessibilityDelegate = Moves() }
            val page = order[place]
            cell.show(page, place, ratio(page), page.id in pages.selected)
            cell.alpha = if (page.id in dragged) 0.3f else 1f
            cell.picture = pictures[page.source to page.index]
            if (cell.picture == null) draw(cell, page)
            return cell
        }
    }

    private fun ratio(page: Page) = ratio(sources[page.source].sizes, page.index)

    /** Height by width. A broken page can have a size of zero. */
    private fun ratio(sizes: FloatArray, index: Int): Float {
        val ratio = sizes[index * 2 + 1] / sizes[index * 2]
        return if (ratio.isFinite() && ratio > 0) ratio.coerceIn(0.05f, 20f) else 1.4f
    }

    private fun draw(cell: PageCell, page: Page) = Pdfium.thread.execute {
        // The cell can show another page by now, after a fast scroll.
        if (isDestroyed || cell.page?.id != page.id) return@execute
        val key = page.source to page.index
        val doc = sources[page.source].doc
        val picture = pictures[key] ?: render(doc, page.index, ratio(page), 120).also { pictures.put(key, it) }
        if (page.source in images) Pdfium.forget(doc) // A long list of photos would fill the memory.
        runOnUiThread { if (cell.page?.id == page.id) cell.picture = picture }
    }

    /** Draws a page into a picture that fits a square of [side] dp. */
    private fun render(doc: Long, index: Int, ratio: Float, side: Int): Bitmap {
        val most = side * resources.displayMetrics.density
        val width = min(most, most / ratio).roundToInt().coerceAtLeast(1)
        val height = min(most, most * ratio).roundToInt().coerceAtLeast(1)
        val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        picture.eraseColor(Color.WHITE) // A broken page stays white.
        Pdfium.render(doc, index, picture, 0, 0, width, height)
        return picture
    }

    // Move pages

    private fun startDrag(cell: View, id: Int): Boolean {
        val moving = if (id in pages.selected) pages.selected else setOf(id)
        if (!cell.startDragAndDrop(null, View.DragShadowBuilder(cell), moving, 0)) return false
        adapter.dragged = moving
        adapter.notifyDataSetChanged()
        return true
    }

    /** The other pages make space while you drag, so you see the new order before you let go. */
    private inner class Dragging : View.OnDragListener {
        private var x = 0f
        private var y = 0f
        private var dropped = false
        private val scroll = object : Runnable {
            override fun run() {
                val edge = 56 * resources.displayMetrics.density
                val step = when {
                    y < edge -> y - edge
                    y > grid.height - edge -> y - grid.height + edge
                    else -> return
                }
                grid.scrollListBy((step / 4).roundToInt())
                move()
                grid.postOnAnimation(this)
            }
        }

        private fun move() {
            val place = grid.pointToPosition(x.toInt(), y.toInt())
            if (place < 0 || adapter.order[place].id in adapter.dragged) return
            // Count the places without the dragged pages, or a move to the right would stop one place early.
            val first = adapter.order.indexOfFirst { it.id in adapter.dragged }
            val before = adapter.order.take(place).count { it.id !in adapter.dragged }
            adapter.show(pages.moved(adapter.dragged, if (place > first) before + 1 else before))
        }

        override fun onDrag(view: View, event: DragEvent): Boolean {
            if (event.localState !is Set<*>) return false // Something from another app.
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> dropped = false
                DragEvent.ACTION_DRAG_LOCATION -> {
                    x = event.x
                    y = event.y
                    move()
                    grid.removeCallbacks(scroll)
                    grid.postOnAnimation(scroll)
                }
                DragEvent.ACTION_DRAG_EXITED -> grid.removeCallbacks(scroll)
                DragEvent.ACTION_DROP -> dropped = true
                DragEvent.ACTION_DRAG_ENDED -> {
                    grid.removeCallbacks(scroll)
                    adapter.dragged = emptySet()
                    if (dropped) pages.change(adapter.order)
                    refresh()
                }
            }
            return true
        }
    }

    /** A screen reader cannot drag, so it gets two actions. */
    private inner class Moves : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(cell: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(cell, info)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.move_earlier, getString(R.string.move_earlier)))
            info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.move_later, getString(R.string.move_later)))
        }

        override fun performAccessibilityAction(cell: View, action: Int, extras: Bundle?): Boolean {
            val step = when (action) {
                R.id.move_earlier -> -1
                R.id.move_later -> 1
                else -> return super.performAccessibilityAction(cell, action, extras)
            }
            val id = (cell as PageCell).page?.id ?: return false
            val place = pages.all.indexOfFirst { it.id == id }
            if (place + step !in pages.all.indices) return false
            pages.change(pages.moved(setOf(id), place + step))
            refresh()
            cell.announceForAccessibility(getString(R.string.page, place + step + 1))
            return true
        }
    }

    // Save

    private fun chooseName() {
        val chosen = pages.toSave
        val used = chosen.map { it.source }.distinct()
        val name = sources[used[0]].name.run { if (used[0] in images) substringBeforeLast('.') else removeSuffix(".pdf").removeSuffix(".PDF") }
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(
                Intent.EXTRA_TITLE,
                when {
                    used.size > 1 -> getString(R.string.name_combined)
                    used[0] in images -> name
                    chosen.size < pages.all.size -> getString(R.string.name_pages, name)
                    else -> getString(R.string.name_edited, name)
                } + ".pdf"
            ), SAVE
        )
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == ADD) {
            waiting += data?.chosen().orEmpty()
            if (opening == null && waiting.isNotEmpty()) openNext()
            refresh()
            return
        }
        val to = data?.data ?: return
        if (opening == null) save(pages.toSave, to) else saveTo = to
    }

    /** The file picker made an empty file, so do not leave it there. */
    private fun giveUp(to: Uri, why: Int = R.string.cannot_save) {
        disk.execute { delete(to) }
        tell(getString(why))
    }

    /** A source that keeps all of its pages can keep its bookmarks and its form too. Takes the biggest, which saves the most memory, but an image has nothing to keep. */
    private fun base(list: List<Page>): Int {
        val kept = list.groupingBy { it.source }.eachCount()
        return sources.indices.filter { kept[it] == sources[it].sizes.size / 2 }
            .maxWithOrNull(compareBy({ it !in images }, { sources[it].file.statSize })) ?: -1
    }

    /** PDFium holds the pages that it copies between documents in memory. */
    private fun fits(list: List<Page>, base: Int): Boolean {
        val copied = list.filter { it.source != base }.groupingBy { it.source }.eachCount().entries.sumOf { (source, count) ->
            sources[source].file.statSize.toDouble() * count / (sources[source].sizes.size / 2)
        }
        val memory = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        return copied * 2 < memory.availMem - memory.threshold
    }

    private fun save(list: List<Page>, to: Uri) {
        val base = base(list)
        if (!fits(list, base)) return giveUp(to, R.string.too_big)
        saving = true
        refresh()
        val docs = LongArray(sources.size) { sources[it].doc }
        val unlocked = list.any { sources[it.source].locked }
        // Not straight into the new file: you can choose a file to replace, and it can be one that we still read.
        val part = File.createTempFile("save", ".pdf", cacheDir)
        Pdfium.thread.execute {
            var picture: Bitmap? = null
            val written = try {
                ParcelFileDescriptor.open(part, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
                    Pdfium.save(
                        it.fd, base, docs, IntArray(list.size) { i -> list[i].source }, IntArray(list.size) { i -> list[i].index },
                        IntArray(list.size) { i -> list[i].turns }
                    )
                } && check(part, list.size) { picture = it }
            } catch (e: Exception) { // No space.
                false
            }
            disk.execute { finishSave(list, part, to, written, picture, unlocked) }
        }
    }

    /** Opens the new file, so that a broken one never counts as saved. Also makes its picture for the list. */
    private fun check(part: File, count: Int, picture: (Bitmap) -> Unit): Boolean {
        val doc = Pdfium.open(ParcelFileDescriptor.open(part, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
        if (Pdfium.isError(doc)) return false
        val sizes = Pdfium.pageSizes(doc)
        if (sizes.size / 2 == count) picture(render(doc, 0, ratio(sizes, 0), 56))
        Pdfium.close(doc)
        return sizes.size / 2 == count
    }

    private fun finishSave(list: List<Page>, part: File, to: Uri, written: Boolean, picture: Bitmap?, unlocked: Boolean) {
        val done = try {
            check(written)
            contentResolver.openOutputStream(to, "wt")!!.use { out -> part.inputStream().use { it.copyTo(out) } }
            true
        } catch (e: Exception) { // No space, or the app that owns the place failed.
            delete(to) // Half a PDF is worse than none.
            false
        }
        val name = nameOf(to)
        if (done) try {
            ParcelFileDescriptor.open(part, ParcelFileDescriptor.MODE_READ_ONLY).use {
                val key = fingerprint(it)
                if (saved.all().any { old -> old.uri == to }) saved.remove(to) // You replaced it.
                saved.add(key, name, to, list.size, false, it)
                saved.setPreview(key, if (unlocked) null else picture) // Its owner did not want it to be readable in a list.
            }
        } catch (e: Exception) { // The PDF is safe. Only the list does not have it.
        }
        part.delete()
        runOnUiThread {
            saving = false
            if (done) lastSaved = list
            when {
                !done -> tell(getString(R.string.cannot_save))
                isFinishing || isDestroyed -> tell(getString(R.string.saved))
                else -> AlertDialog.Builder(this).setTitle(R.string.saved)
                    .setMessage(if (unlocked) getString(R.string.saved_unlocked, name) else name)
                    .setPositiveButton(R.string.share) { _, _ -> share(to) }
                    .setNegativeButton(R.string.done, null)
                    .show()
            }
            if (!isDestroyed) refresh()
        }
    }

    private fun delete(uri: Uri) = try {
        DocumentsContract.deleteDocument(contentResolver, uri)
    } catch (e: Exception) { // Its app cannot delete, or it is gone already.
        false
    }

    private fun share(uri: Uri) {
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, uri) // Lets the share screen itself read the name.
        try {
            // This app takes PDFs too, but you just came from it.
            startActivity(Intent.createChooser(send, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(componentName)))
        } catch (e: RuntimeException) { // No app takes a PDF, or the file is gone.
            tell(getString(R.string.cannot_share))
        }
    }

    // Leave

    // Several files in one list are a change too: you came to combine them.
    private val changed get() = restored || pages.canUndo || sources.size > 1

    private fun leave() {
        if (!changed || pages.all == lastSaved) return finish()
        AlertDialog.Builder(this).setTitle(R.string.discard_title).setMessage(R.string.discard_text)
            .setNegativeButton(Ui.string.cancel, null)
            .setPositiveButton(R.string.discard) { _, _ -> finish() }
            .show()
    }

    @Deprecated("The manifest turns off the new Back callback, so this runs on every version.")
    override fun onBackPressed() {
        if (pages.selected.isEmpty()) return leave()
        pages.unselect()
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        Pdfium.thread.execute { sources.forEach { Pdfium.close(it.doc) } }
        disk.execute { sources.forEach { it.file.close() } }
    }
}
