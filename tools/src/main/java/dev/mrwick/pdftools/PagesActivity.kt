package dev.mrwick.pdftools

import android.app.Activity
import android.app.ActivityManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import android.text.format.Formatter
import android.util.LruCache
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageButton
import android.widget.RadioButton
import android.widget.RadioGroup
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
import dev.mrwick.pdfium.Answer
import dev.mrwick.pdfium.Opened
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.fields
import dev.mrwick.pdfium.fill
import dev.mrwick.pdfium.openImage
import dev.mrwick.pdfium.openPdf
import dev.mrwick.pdfium.shrink
import dev.mrwick.photos.isImage
import dev.mrwick.ui.Ask
import dev.mrwick.ui.GridDrag
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.setScreen
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

private const val ADD = 0
private const val SAVE = 1
private const val PHOTO = 2
private const val EXPORT = 3

/** Below this, "Save" does not ask how big the PDF can be. */
private const val SMALL_FILE = 200_000

/** How big the new PDF can be. [dpi] is the most dots per inch for a picture, and [quality] is that of its JPEG. */
private enum class Size(val label: Int, val dpi: Int = 0, val quality: Int = 0) {
    FULL(R.string.size_full), SMALLER(R.string.size_smaller, 150, 75), SMALLEST(R.string.size_smallest, 100, 50)
}

/** Shows the pages of one or more PDFs and images. An image is a page. You move, turn and delete them, write and sign on them, and save the result as a new PDF. */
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
    private var progress: String? = null // Of a save that takes long.
    private var size = Size.FULL // What you chose for the new PDF.
    private var saveTo: Uri? = null // The file picker can answer before the PDFs are open again.
    private var lastSaved: List<Page>? = null
    private val filled = HashMap<Int, List<Answer>>() // What the open forms show now.

    private lateinit var grid: GridView
    private lateinit var gridScreen: View
    private lateinit var editor: EditScreen
    private val adapter = Adapter()
    private val pictures = object : LruCache<Pair<Int, Int>, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: Pair<Int, Int>, value: Bitmap) = value.byteCount
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        gridScreen = layoutInflater.inflate(R.layout.pages, null)
        editor = EditScreen(this, pages, ::size, ::picture, ::fields, ::fill, { startActivityForResult(it, PHOTO) }, { startActivityForResult(it, EXPORT) }, ::closeEditor)
        setScreen(FrameLayout(this).apply { addView(gridScreen); addView(editor.view) })
        title.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE // Says how many pages you selected.
        grid = findViewById(R.id.grid)
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, place, _ -> pages.toggle(pages.all[place].id); refresh() }
        val drag = GridDrag(
            grid,
            show = { order, dragged ->
                adapter.dragged = dragged
                adapter.show(pages.inOrder(order))
            },
            end = { order ->
                adapter.dragged = emptySet()
                if (order != null) pages.change(pages.inOrder(order))
                refresh()
            },
        )
        grid.setOnItemLongClickListener { _, cell, place, _ ->
            val id = pages.all[place].id
            drag.start(cell, pages.all.map { it.id }, if (id in pages.selected) pages.selected else setOf(id))
        }
        gridScreen.findViewById<View>(Ui.id.back).setOnClickListener { if (pages.selected.isEmpty()) leave() else unselect() }
        click(R.id.undo) { pages.undo() }
        click(R.id.select_all) { pages.selectAll() }
        click(R.id.rotate) {
            pages.turnSelected()
            @Suppress("DEPRECATION") // No text on the screen changes, so a live region has nothing to say.
            grid.announceForAccessibility(getString(Ui.string.turned))
        }
        click(R.id.delete) { pages.deleteSelected() }
        findViewById<View>(R.id.add).setOnClickListener { startActivityForResult(chooseFiles, ADD) }
        findViewById<View>(R.id.save).setOnClickListener { chooseSize() }
        findViewById<View>(R.id.edit_first).setOnClickListener { edit(pages.all.firstOrNull()) }
        findViewById<View>(R.id.edit_selected).setOnClickListener { edit(pages.toSave.firstOrNull()) }
        if (state == null) waiting += intent.chosen()
        else {
            val files = state.uris("files")
            val list = state.getIntArray("pages")!!.asList().chunked(4) { (id, source, index, turns) ->
                Page(id, source, index, turns, answers = state.getIntArray("answers $source")?.asList().orEmpty().chunked(2).zip(state.getStringArray("values $source").orEmpty()) { (page, field), it -> Answer(page, field, it) })
            }
            restoring = Restoring(files.size, marksFromBytes(state.getByteArray("marks")!!, list), state.getIntArray("selected")!!.toSet(), state.getInt("editing"))
            restored = state.getBoolean("changed")
            size = Size.entries[state.getInt("size")]
            waiting += files + state.uris("waiting")
        }
        openNext()
        refresh()
    }

    private fun click(button: Int, action: () -> Unit) = findViewById<View>(button).setOnClickListener { action(); refresh() }

    // Open

    /** The state from before Android ended the activity. A phone with little memory does that while the file picker is open. */
    private class Restoring(val files: Int, val pages: List<Page>, val selected: Set<Int>, val editing: Int) {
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
        out.putByteArray("marks", marksToBytes(old?.pages ?: pages.all))
        for (page in (old?.pages ?: pages.all).distinctBy { it.source }) {
            out.putIntArray("answers ${page.source}", page.answers.flatMap { listOf(it.page, it.field) }.toIntArray())
            out.putStringArray("values ${page.source}", page.answers.map { it.value }.toTypedArray())
        }
        out.putInt("editing", old?.editing ?: editor.id)
        out.putIntArray("selected", (old?.selected ?: pages.selected).toIntArray())
        out.putBoolean("changed", changed)
        out.putInt("size", size.ordinal)
    }

    /** Runs when each old file was tried. Without all of them, the old order means nothing. */
    private fun restore(old: Restoring) {
        restoring = null
        if (sources.size == old.files) {
            pages.restore(old.pages, old.selected)
            pages.all.find { it.id == old.editing }?.let(::edit)
        }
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
        fill()
        val chosen = pages.selected.size
        title.text = when {
            chosen > 0 -> resources.getQuantityString(R.plurals.selected, chosen, chosen)
            sources.size == 1 -> sources[0].name
            sources.size > 1 -> resources.getQuantityString(R.plurals.files, sources.size, sources.size)
            else -> ""
        }
        gridScreen.findViewById<ImageButton>(Ui.id.back).run {
            setImageResource(if (chosen == 0) Ui.drawable.back else Ui.drawable.close)
            contentDescription = getString(if (chosen == 0) Ui.string.back else R.string.unselect)
        }
        findViewById<View>(R.id.undo).visibility = if (pages.canUndo) View.VISIBLE else View.INVISIBLE
        findViewById<View>(R.id.for_all).visibility = if (chosen == 0) View.VISIBLE else View.GONE
        findViewById<View>(R.id.for_selected).visibility = if (chosen == 0) View.GONE else View.VISIBLE
        findViewById<View>(R.id.no_pages).visibility = if (pages.all.isEmpty() && sources.isNotEmpty()) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.save).run {
            text = when {
                saving -> progress ?: getString(R.string.saving)
                chosen in 1 until pages.all.size -> resources.getQuantityString(R.plurals.save_selected, chosen, chosen)
                else -> getString(R.string.save)
            }
            isEnabled = !saving && opening == null && pages.all.isNotEmpty()
            alpha = if (isEnabled) 1f else 0.4f
        }
        for (button in listOf(R.id.edit_first, R.id.edit_selected)) findViewById<View>(button).run {
            isEnabled = pages.all.isNotEmpty()
            alpha = if (isEnabled) 1f else 0.4f
        }
        adapter.show(pages.all)
    }

    private val title get() = gridScreen.findViewById<TextView>(Ui.id.title)

    private fun unselect() {
        pages.unselect()
        refresh()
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
            val cell = old as? PageCell ?: PageCell(this@PagesActivity, ::move)
            val page = order[place]
            cell.show(page, place, ratio(page), sources[page.source].sizes[page.index * 2], page.id in pages.selected)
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

    // Write on a page

    /** The size in points before the turns, or null for a broken page. */
    private fun size(page: Page): SizeF? {
        val sizes = sources[page.source].sizes
        val size = SizeF(sizes[page.index * 2], sizes[page.index * 2 + 1])
        return size.takeIf { ratio(page) == it.height / it.width && it.width >= 1 && it.height >= 1 }
    }

    private fun picture(page: Page, part: RectF, scale: Float): Bitmap {
        val picture = Bitmap.createBitmap(ceil(part.width() * scale).toInt(), ceil(part.height() * scale).toInt(), Bitmap.Config.ARGB_8888)
        picture.eraseColor(Color.WHITE)
        val size = size(page)
        if (isDestroyed || size == null) return picture
        val doc = sources[page.source].doc
        Pdfium.render(
            doc, page.index, picture, (-part.left * scale).roundToInt(), (-part.top * scale).roundToInt(), (size.width * scale).roundToInt(), (size.height * scale).roundToInt()
        )
        if (page.source in images) Pdfium.forget(doc)
        return picture
    }

    private fun fields(page: Page) = if (isDestroyed || page.source in images) emptyList() else Pdfium.fields(sources[page.source].doc, page.index)

    /** Puts the answers of [pages] into the open forms. What you draw or save after this has them. */
    private fun fill() {
        for (page in pages.all.distinctBy { it.source }) {
            if (page.answers == filled[page.source].orEmpty()) continue
            filled[page.source] = page.answers
            Pdfium.thread.execute {
                if (isDestroyed) return@execute
                Pdfium.fill(sources[page.source].doc, page.answers)
                pictures.snapshot().keys.filter { it.first == page.source }.forEach(pictures::remove)
                runOnUiThread { adapter.notifyDataSetChanged() }
            }
        }
    }

    private fun edit(page: Page?) {
        if (page == null) return
        if (!editor.open(page)) return tell(getString(R.string.cannot_edit))
        gridScreen.visibility = View.GONE
    }

    private fun closeEditor() {
        gridScreen.visibility = View.VISIBLE
        refresh()
    }

    // Move pages

    /** Moves the page of a cell by one place, for a screen reader. */
    private fun move(cell: PageCell, step: Int): Boolean {
        val id = cell.page?.id ?: return false
        val place = pages.all.indexOfFirst { it.id == id }
        if (place + step !in pages.all.indices) return false
        pages.change(pages.moved(setOf(id), place + step))
        refresh()
        cell.announceForAccessibility(getString(R.string.page, place + step + 1))
        return true
    }

    // Save

    /** The bytes of the pages in their files. A page counts as an equal part of its file. */
    private fun bytes(list: List<Page>) = list.groupingBy { it.source }.eachCount().entries.sumOf { (source, count) ->
        sources[source].file.statSize.toDouble() * count / (sources[source].sizes.size / 2)
    }

    private fun chooseSize() {
        size = Size.FULL
        if (bytes(pages.toSave) < SMALL_FILE) return chooseName()
        val list = RadioGroup(this)
        val choices = Size.entries.map { size ->
            RadioButton(this).apply {
                setText(size.label)
                setTextAppearance(Ui.style.Body)
                minHeight = (48 * resources.displayMetrics.density).toInt()
                id = View.generateViewId()
                list.addView(this, -1, -2)
            }
        }
        choices[0].isChecked = true
        Ask(this, R.string.size_title, getString(R.string.size_text), yes = R.string.size_save) {
            size = Size.entries[choices.indexOfFirst { it.isChecked }]
            chooseName()
        }.apply { add(list) }.show()
    }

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
                    size != Size.FULL && !changed -> getString(R.string.name_smaller, name)
                    else -> getString(R.string.name_edited, name)
                } + ".pdf"
            ), SAVE
        )
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == ADD) {
            return byName(data?.chosen().orEmpty()) {
                waiting += it
                if (opening == null && waiting.isNotEmpty()) openNext()
                refresh()
            }
        }
        val to = data?.data ?: return
        if (request == PHOTO) return editor.usePhoto(to)
        if (request == EXPORT) return editor.export(to)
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
        return bytes(list.filter { it.source != base }) * 2 < freeMemory()
    }

    private fun freeMemory(): Long {
        val memory = ActivityManager.MemoryInfo()
        getSystemService(ActivityManager::class.java).getMemoryInfo(memory)
        return memory.availMem - memory.threshold
    }

    private fun save(list: List<Page>, to: Uri) {
        val base = base(list)
        if (!fits(list, base)) return giveUp(to, R.string.too_big)
        saving = true
        refresh()
        val docs = LongArray(sources.size) { sources[it].doc }
        val size = size
        val unlocked = list.any { sources[it.source].locked }
        // Not straight into the new file: you can choose a file to replace, and it can be one that we still read.
        val part = File.createTempFile("save", ".pdf", cacheDir)
        val over = File.createTempFile("marks", ".pdf", cacheDir)
        val marked = list.filter { it.marks.isNotEmpty() }
        Pdfium.thread.execute {
            var picture: Bitmap? = null
            var marks = 0L
            val written = try {
                if (marked.isNotEmpty()) {
                    drawMarks(marked, over)
                    marks = Pdfium.open(ParcelFileDescriptor.open(over, MODE_READ_ONLY).detachFd())
                    check(!Pdfium.isError(marks))
                }
                ParcelFileDescriptor.open(part, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
                    Pdfium.save(
                        it.fd, base, docs, IntArray(list.size) { i -> list[i].source }, IntArray(list.size) { i -> list[i].index },
                        IntArray(list.size) { i -> list[i].turns }, marks, IntArray(list.size) { i -> marked.indexOf(list[i]) }
                    )
                } && check(part, list.size) { picture = it }
            } catch (e: Exception) { // No space.
                marks = if (Pdfium.isError(marks)) 0 else marks
                false
            }
            if (marks != 0L) Pdfium.close(marks)
            over.delete()
            if (written && size != Size.FULL) {
                // A file that you know has the size that you know. PDFium can make it a little bigger.
                val alone = sources.singleOrNull()?.takeIf { base == 0 && 0 !in images }
                val old = alone?.file?.statSize ?: part.length()
                // Not on the thread of PDFium, or the screen could not draw pages for a long time.
                thread { makeSmaller(part, size, list.size, old) { smallest, note -> disk.execute { finishSave(list, smallest, to, true, picture, unlocked, note) } } }
            } else disk.execute { finishSave(list, part, to, written, picture, unlocked) }
        }
    }

    /** Calls [done] with the PDF to save, which is [full] if it cannot get smaller, and with a text about its size. */
    private fun makeSmaller(full: File, size: Size, count: Int, old: Long, done: (File, String) -> Unit) {
        val small = File.createTempFile("small", ".pdf", cacheDir)
        val worked = try {
            val smaller = shrink(full, small, size.dpi, size.quality, freeMemory()) { ready, all ->
                runOnUiThread {
                    progress = getString(R.string.making_smaller, ready + 1, all)
                    findViewById<TextView>(R.id.save).text = progress // A full refresh would draw the grid again for each picture.
                }
            }
            check(!smaller || FutureTask { check(small, count) {} }.also(Pdfium.thread::execute).get())
            smaller
        } catch (e: Exception) { // No space, or a file that we do not understand.
            null
        }
        val (keep, drop) = if (worked == true) small to full else full to small
        drop.delete()
        val new = Formatter.formatShortFileSize(this, keep.length())
        done(
            keep, when {
                worked == null -> getString(R.string.size_failed, new)
                keep.length() > old * 0.95 -> getString(R.string.size_same, new)
                else -> getString(R.string.size_changed, new, Formatter.formatShortFileSize(this, old))
            }
        )
    }

    /** Writes a PDF with only the marks. Android puts the letters that you used in it, so the text looks the same on each device. */
    private fun drawMarks(list: List<Page>, to: File) {
        val pdf = PdfDocument()
        try {
            for (page in list) {
                val size = size(page)!!
                val sheet = pdf.startPage(PdfDocument.PageInfo.Builder(ceil(size.width).toInt(), ceil(size.height).toInt(), 1).create())
                page.marks.forEach { it.draw(sheet.canvas) }
                pdf.finishPage(sheet)
            }
            to.outputStream().use(pdf::writeTo)
        } finally {
            pdf.close()
        }
    }

    /** Opens the new file, so that a broken one never counts as saved. Also makes its picture for the list. */
    private fun check(part: File, count: Int, picture: (Bitmap) -> Unit): Boolean {
        val doc = Pdfium.open(ParcelFileDescriptor.open(part, MODE_READ_ONLY).detachFd())
        if (Pdfium.isError(doc)) return false
        val sizes = Pdfium.pageSizes(doc)
        if (sizes.size / 2 == count) picture(render(doc, 0, ratio(sizes, 0), 56))
        Pdfium.close(doc)
        return sizes.size / 2 == count
    }

    private fun finishSave(list: List<Page>, part: File, to: Uri, written: Boolean, picture: Bitmap?, unlocked: Boolean, note: String? = null) {
        // The owner of a locked file did not want it to be readable in a list.
        val done = written && deliver(part, to, list.size, saved, if (unlocked) null else picture)
        if (!written) delete(to)
        val name = nameOf(to)
        part.delete()
        runOnUiThread {
            saving = false
            progress = null
            if (done) lastSaved = list
            when {
                !done -> tell(getString(R.string.cannot_save))
                isFinishing || isDestroyed -> tell(getString(Ui.string.saved))
                else -> Ask(
                    this, Ui.string.saved, listOfNotNull(name, note, if (unlocked) getString(R.string.saved_unlocked) else null).joinToString("\n\n"),
                    yes = Ui.string.share, no = Ui.string.done,
                ) { share(to) }.show()
            }
            if (!isDestroyed) refresh()
        }
    }

    private fun share(uri: Uri) {
        if (!sharePdf(uri)) tell(getString(Ui.string.cannot_share))
    }

    // Leave

    // Several files in one list are a change too: you came to combine them.
    private val changed get() = restored || pages.canUndo || sources.size > 1

    private fun leave() {
        if (!changed || pages.all == lastSaved) return finish()
        Ask(this, R.string.discard_title, getString(R.string.discard_text), yes = R.string.discard) { finish() }.show()
    }

    @Deprecated("The manifest turns off the new Back callback, so this runs on every version.")
    override fun onBackPressed() {
        if (editor.id >= 0) editor.back() else if (pages.selected.isEmpty()) leave() else unselect()
    }

    override fun onDestroy() {
        super.onDestroy()
        Pdfium.thread.execute { sources.forEach { Pdfium.close(it.doc) } }
        disk.execute { sources.forEach { it.file.close() } }
    }
}
