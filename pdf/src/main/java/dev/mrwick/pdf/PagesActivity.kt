package dev.mrwick.pdf

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import android.provider.DocumentsContract
import android.text.InputFilter
import android.text.InputType
import android.text.format.Formatter
import android.util.LruCache
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageButton
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import dev.mrwick.files.Recents
import dev.mrwick.files.byName
import dev.mrwick.files.chooseFolder
import dev.mrwick.files.chosen
import dev.mrwick.files.clipOf
import dev.mrwick.files.delete
import dev.mrwick.files.deliver
import dev.mrwick.files.disk
import dev.mrwick.files.folder
import dev.mrwick.files.nameOf
import dev.mrwick.files.needsFolder
import dev.mrwick.files.savePhoto
import dev.mrwick.files.savedIn
import dev.mrwick.files.sharePdf
import dev.mrwick.pdfium.Answer
import dev.mrwick.pdfium.Changed
import dev.mrwick.pdfium.ChangedPage
import dev.mrwick.pdfium.Opened
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.TextEdit
import dev.mrwick.pdfium.changeText
import dev.mrwick.pdfium.dropUnused
import dev.mrwick.pdfium.fields
import dev.mrwick.pdfium.fill
import dev.mrwick.pdfium.forgetPassword
import dev.mrwick.pdfium.lock
import dev.mrwick.pdfium.normal
import dev.mrwick.pdfium.openImage
import dev.mrwick.pdfium.openPdf
import dev.mrwick.pdfium.shrink
import dev.mrwick.photos.imagesToPdf
import dev.mrwick.photos.isImage
import dev.mrwick.scan.Draft
import dev.mrwick.scan.scan
import dev.mrwick.scan.scanScreen
import dev.mrwick.ui.Ask
import dev.mrwick.ui.GridDrag
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.addChoice
import dev.mrwick.ui.choiceList
import dev.mrwick.ui.enable
import dev.mrwick.ui.onChange
import dev.mrwick.ui.setScreen
import dev.mrwick.ui.tell
import java.io.File
import java.io.IOException
import java.util.concurrent.FutureTask
import kotlin.concurrent.thread
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val ADD = 0
private const val SAVE = 1
private const val PHOTO = 2
private const val EXPORT = 3
private const val SCAN = 4
private const val PICTURE = 5
private const val SPLIT = 6
private const val PHOTOS = 7

/** A page as a photo has at most this many dots. More is too much for a weak phone. */
private const val MOST_DOTS = 4_000_000f

private const val FIRST = "first"
private const val PASSWORD = "password"

/** Android's file picker, for one or more PDFs and images. */
val chooseFiles: Intent = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
    .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/*")).putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)

/** Opens the pages of [uris], or the editor on page [first]. [password] is the one of a single PDF. After a save, the result is the intent that opens the new PDF. */
fun pagesScreen(context: Context, uris: List<Uri>, first: Int? = null, password: String? = null): Intent {
    val intent = Intent(context, PagesActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).putExtra(PASSWORD, password)
    if (first != null) intent.putExtra(FIRST, first)
    intent.clipData = clipOf(uris)
    return intent
}

/** Below this, "Save" does not ask how big the PDF can be. */
private const val SMALL_FILE = 200_000

/** How big the new PDF can be. [dpi] is the most dots per inch for a picture, and [quality] is that of its JPEG. */
private enum class Size(val label: Int, val dpi: Int = 0, val quality: Int = 0) {
    FULL(R.string.size_full), SMALLER(R.string.size_smaller, 150, 75), SMALLEST(R.string.size_smallest, 100, 50)
}

/** Shows the pages of one or more PDFs and images. An image is a page. You move, turn and delete them, write, sign and highlight on them, and save the result as a new PDF. */
class PagesActivity : Activity() {
    private val pages = Pages()
    private val sources = ArrayList<Opened.Pdf>()
    private val images = HashSet<Int>() // The places in [sources] of the images.
    private val scan by lazy { Draft.of(this) }
    private val blanks by lazy { Blanks(this) }
    private val saved by lazy { Recents(this) }
    private val waiting = ArrayDeque<Uri>() // Files to open, one after the other. Each can ask for a password.
    private var opening: Uri? = null
    private var restoring: Restoring? = null
    private var restored = false
    private var saving = false
    private var progress: String? = null // Of a save that takes long.
    private var size = Size.FULL // What you chose for the new PDF.
    private var password: String? = null // For the new PDF.
    private var saveTo: Uri? = null // The file picker can answer before the PDFs are open again.
    private var each = 1 // The pages in each PDF of a split.
    private var later: (() -> Unit)? = null // Runs when the PDFs are open again, as for [saveTo].
    private var lastSaved: List<Page>? = null
    private var newest: Intent? = null // Opens the PDF that you saved last.
    private var lastEdited = -1 // The id of a page.
    private var editFirst = false // Open the editor when the file is open.
    private val fromReader get() = intent.hasExtra(FIRST) // You came for one page, not for the grid.
    private val filled = HashMap<Int, List<Answer>>() // What the open forms show now.

    private lateinit var grid: GridView
    private lateinit var gridScreen: View
    private lateinit var editor: EditScreen
    private val adapter = Adapter()
    private val pictures = object : LruCache<Shot, Bitmap>(12 * 1024 * 1024) {
        override fun sizeOf(key: Shot, value: Bitmap) = value.byteCount
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        gridScreen = layoutInflater.inflate(R.layout.pages, null)
        editor = EditScreen(this, pages, ::size, ::picture, ::fields, ::readText, ::lines, ::changeLine, ::fill, { startActivityForResult(it, PHOTO) }, { startActivityForResult(it, PICTURE) }, { startActivityForResult(it, EXPORT) }, ::closeEditor)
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
        findViewById<View>(R.id.add).setOnClickListener { askAdd() }
        findViewById<View>(R.id.save).setOnClickListener { chooseKind() }
        for (button in listOf(R.id.more_all, R.id.more_selected)) findViewById<View>(button).setOnClickListener { askMore() }
        findViewById<View>(R.id.edit_first).setOnClickListener { edit(pages.all.firstOrNull()) }
        findViewById<View>(R.id.edit_selected).setOnClickListener { edit(pages.toSave.firstOrNull()) }
        if (state == null) {
            waiting += intent.chosen()
            editFirst = fromReader
            if (editFirst) gridScreen.visibility = View.INVISIBLE // No flash of the grid before the editor.
        } else {
            @Suppress("DEPRECATION") // The new call needs Android 13.
            newest = state.getParcelable("newest")
            if (newest != null) setResult(RESULT_OK, newest)
            val files = state.uris("files")
            val list = state.getIntArray("pages")!!.asList().chunked(4) { (id, source, index, turns) ->
                Page(id, source, index, turns, answers = state.getIntArray("answers $source")?.asList().orEmpty().chunked(2).zip(state.getStringArray("values $source").orEmpty()) { (page, field), it -> Answer(page, field, it) })
            }
            restoring = Restoring(files.size, marksFromBytes(state.getByteArray("marks")!!, list), state.getIntArray("selected")!!.toSet(), state.getInt("editing"))
            restored = state.getBoolean("changed")
            size = Size.entries[state.getInt("size")]
            password = state.getString("password")
            each = state.getInt("each")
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
        out.putParcelable("newest", newest)
        out.putInt("size", size.ordinal)
        out.putInt("each", each)
        out.putString("password", password) // Without it, a save after a new start would not lock the PDF. Android keeps this in memory only.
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
            later = null
        }
    }

    private fun openNext() {
        restoring?.let { if (it.tried++ == it.files) restore(it) }
        val uri = waiting.removeFirstOrNull()
        opening = uri
        val spinner = findViewById<View>(R.id.spinner)
        // No flash on a fast open.
        if (uri != null) spinner.postDelayed({ if (opening != null && sources.isEmpty()) { spinner.visibility = View.VISIBLE; gridScreen.visibility = View.VISIBLE } }, 300)
        else spinner.visibility = View.GONE
        if (uri == null) {
            if (sources.isEmpty()) return finish()
            refresh()
            if (editFirst) {
                editFirst = false
                gridScreen.visibility = View.VISIBLE
                edit(pages.all.getOrNull(intent.getIntExtra(FIRST, 0)))
            }
            saveTo?.let { save(pages.toSave, it) }
            saveTo = null
            later?.invoke()
            later = null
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
                Opened.Missing -> tell(Ui.string.cannot_find)
                Opened.Broken -> tell(getString(R.string.cannot_open_named, nameOf(uri)))
                Opened.Cancelled -> Unit
            }
            refresh()
            openNext()
        }
        if (image) openImage(uri, done) else openPdf(uri, saved, if (sources.isEmpty()) intent.getStringExtra(PASSWORD) else null, done)
    }


    private fun askAdd() {
        val ask = Ask(this, R.string.add, "", yes = Ui.string.done) {}
        ask.yes.visibility = View.GONE // A tap on a row is the answer.
        val list = choiceList()
        fun choice(name: Int, about: Int, action: () -> Unit) = addChoice(list, getString(name), getString(about)) { ask.dismiss(); action() }
        choice(R.string.choose, R.string.choose_about) { startActivityForResult(chooseFiles, ADD) }
        choice(R.string.scan, R.string.scan_about) {
            forgetScan()
            startActivityForResult(scanScreen(this), SCAN)
        }
        choice(R.string.blank, R.string.blank_about, ::addBlank)
        ask.add(list)
        ask.show()
    }

    /** Adds an empty page. It has the size of the last page as you see it, so the new PDF looks like one document. */
    private fun addBlank() {
        val last = pages.all.lastOrNull()
        val size = last?.let(::size)?.let { if (last.turns % 2 == 0) it else SizeF(it.height, it.width) } ?: paper()
        disk.execute {
            val page = try { blanks.make(size) } catch (e: IOException) { null }
            runOnUiThread { if (page == null) tell(R.string.cannot_save) else add(listOf(page)) }
        }
    }

    /** Clears the draft if this screen has its pages. If not, it is a scan that you did not finish. */
    private fun forgetScan() {
        if (sources.any { scan.isIn(it.uri) }) scan.clear()
    }

    private fun add(uris: List<Uri>) {
        waiting += uris
        if (opening == null && waiting.isNotEmpty()) openNext()
        refresh()
    }

    // The screen

    private fun refresh() {
        fill()
        val chosen = pages.selected.size
        title.text = when {
            chosen > 0 -> resources.getQuantityString(R.plurals.selected, chosen, chosen)
            sources.isEmpty() -> ""
            named.size == 1 -> named[0].name
            else -> resources.getQuantityString(R.plurals.files, named.size, named.size)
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
                saving -> progress ?: getString(Ui.string.saving)
                chosen in 1 until pages.all.size -> resources.getQuantityString(R.plurals.save_selected, chosen, chosen)
                else -> getString(R.string.save)
            }
            enable(!saving && opening == null && pages.all.isNotEmpty())
        }
        for (button in listOf(R.id.edit_first, R.id.edit_selected, R.id.more_all, R.id.more_selected)) findViewById<View>(button).run {
            enable(pages.all.isNotEmpty() && (!saving || id == R.id.edit_first || id == R.id.edit_selected))
        }
        adapter.show(pages.all)
    }

    /** The files with a name of their own. An empty page that you added is not one, but it can be all that you have. */
    private val named get() = sources.filter { !blanks.made(it.uri) }.ifEmpty { sources.take(1) }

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
            cell.picture = pictures[Shot(page)]
            if (cell.picture == null) draw(cell, page)
            return cell
        }
    }

    private fun onlyPictures(page: Page) = page.source in images || scan.made(sources[page.source].uri)

    private fun ratio(page: Page) = ratio(sources[page.source].sizes, page.index)

    /** Height by width. A broken page can have a size of zero. */
    private fun ratio(sizes: FloatArray, index: Int): Float {
        val ratio = sizes[index * 2 + 1] / sizes[index * 2]
        return if (ratio.isFinite() && ratio > 0) ratio.coerceIn(0.05f, 20f) else 1.4f
    }

    private fun draw(cell: PageCell, page: Page) = Pdfium.thread.execute {
        // The cell can show another page by now, after a fast scroll.
        if (isDestroyed || cell.page?.id != page.id) return@execute
        val key = Shot(page)
        val (doc, index) = doc(page)
        val picture = pictures[key] ?: render(doc, index, ratio(page), 120).also { pictures.put(key, it) }
        if (onlyPictures(page)) Pdfium.forget(doc) // A long list of photos would fill the memory.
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

    /** What a picture of a page shows. The answers can change below it, see [fill]. */
    private data class Shot(val source: Int, val index: Int, val edits: List<TextEdit>) {
        constructor(page: Page) : this(page.source, page.index, page.edits)
    }

    /** Pages in a PDF of their own, with the changes of their text. The last one is the newest. Only for the thread of PDFium. */
    private val copies = LinkedHashMap<Page, ChangedPage>()

    private fun copy(page: Page): ChangedPage {
        val key = Page(0, page.source, page.index, answers = page.answers, edits = page.edits)
        val copy = copies.remove(key) ?: ChangedPage(sources[page.source].doc, page.index, cacheDir, page.edits)
        copies[key] = copy
        if (copies.size > 2) copies.remove(copies.keys.first())!!.close()
        return copy
    }

    /** The document that shows [page] with its changes, and the place of the page in it. */
    private fun doc(page: Page): Pair<Long, Int> {
        if (page.edits.isNotEmpty()) try {
            return copy(page).doc to 0
        } catch (e: Exception) { // No space on the phone. The old text is better than nothing, and a save says that it cannot work.
        }
        return sources[page.source].doc to page.index
    }

    /** The lines of text that you can change. */
    private fun lines(page: Page): List<Pair<String, RectF>> {
        if (isDestroyed || size(page) == null || onlyPictures(page) || Pdfium.words(sources[page.source].doc, page.index) == null) return emptyList()
        return try { copy(page).lines.map { it.text to it.box } } catch (e: Exception) { emptyList() }
    }

    /** Gives line number [place] of [lines] a new text. */
    private fun changeLine(page: Page, place: Int, text: String, done: (Changed) -> Unit) = Pdfium.thread.execute {
        if (isDestroyed) return@execute
        val changed = try { copy(page).run { change(lines[place], text) } } catch (e: Exception) { Changed.Failed }
        runOnUiThread { if (!isDestroyed) done(changed) }
    }

    private fun picture(page: Page, part: RectF, scale: Float): Bitmap {
        val picture = Bitmap.createBitmap(ceil(part.width() * scale).toInt(), ceil(part.height() * scale).toInt(), Bitmap.Config.ARGB_8888)
        picture.eraseColor(Color.WHITE)
        val size = size(page)
        if (isDestroyed || size == null) return picture
        val (doc, index) = doc(page)
        Pdfium.render(
            doc, index, picture, (-part.left * scale).roundToInt(), (-part.top * scale).roundToInt(), (size.width * scale).roundToInt(), (size.height * scale).roundToInt()
        )
        if (onlyPictures(page)) Pdfium.forget(doc)
        return picture
    }

    private fun fields(page: Page) = if (isDestroyed || page.source in images) emptyList() else Pdfium.fields(sources[page.source].doc, page.index)

    private fun readText(page: Page): PageText {
        val size = size(page)
        if (isDestroyed || size == null || page.source in images) return PageText(emptyList(), emptyList())
        val (doc, index) = doc(page)
        fun boxes(numbers: FloatArray) = List(numbers.size / 4) { i ->
            RectF(numbers[i * 4] * size.width, numbers[i * 4 + 1] * size.height, numbers[i * 4 + 2] * size.width, numbers[i * 4 + 3] * size.height)
        }
        fun seen(box: RectF) = box.intersects(0f, 0f, size.width, size.height) // Some files have text next to the page.
        val words = Pdfium.words(doc, index)?.let(::boxes).orEmpty().filter(::seen)
        val lines = Pdfium.text(doc, index)?.let { (text, numbers) -> (text as String).split('\n').map(String::trim).zip(boxes(numbers as FloatArray)) }
        return PageText(words, lines.orEmpty().filter { seen(it.second) })
    }

    /** Puts the answers of [pages] into the open forms. What you draw or save after this has them. */
    private fun fill() {
        for (page in pages.all.distinctBy { it.source }) {
            if (page.answers == filled[page.source].orEmpty()) continue
            filled[page.source] = page.answers
            Pdfium.thread.execute {
                if (isDestroyed) return@execute
                Pdfium.fill(sources[page.source].doc, page.answers)
                pictures.snapshot().keys.filter { it.source == page.source }.forEach(pictures::remove)
                runOnUiThread { adapter.notifyDataSetChanged() }
            }
        }
    }

    private fun edit(page: Page?) {
        if (page == null) return
        if (!editor.open(page)) return tell(R.string.cannot_edit)
        lastEdited = page.id
        gridScreen.visibility = View.GONE
    }

    private fun closeEditor() {
        if (fromReader && !changed) return finish()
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
        cell.announceForAccessibility(getString(R.string.page_number, place + step + 1))
        return true
    }

    // Save

    /** The bytes of the pages in their files. A page counts as an equal part of its file. */
    private fun bytes(list: List<Page>) = list.groupingBy { it.source }.eachCount().entries.sumOf { (source, count) ->
        sources[source].file.statSize.toDouble() * count / (sources[source].sizes.size / 2)
    }

    /** Asks how big the new PDF can be and if it gets a password. */
    private fun chooseKind() {
        size = Size.FULL
        password = null
        fun choice(button: CompoundButton, label: Int) = button.apply {
            setText(label)
            setTextAppearance(Ui.style.Body)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            id = View.generateViewId()
        }
        val list = RadioGroup(this)
        val big = bytes(pages.toSave) >= SMALL_FILE
        val sizes = if (big) Size.entries.map { choice(RadioButton(this), it.label).also { list.addView(it, -1, -2) } } else emptyList()
        sizes.firstOrNull()?.isChecked = true
        val lock = choice(CheckBox(this), R.string.lock)
        val text = listOfNotNull(if (big) getString(R.string.size_text) else null, if (unlocked(pages.toSave)) getString(R.string.lock_gone) else null)
        Ask(this, R.string.save, text.joinToString("\n\n"), yes = R.string.size_save) {
            size = Size.entries[sizes.indexOfFirst { it.isChecked }.coerceAtLeast(0)]
            if (lock.isChecked) choosePassword() else chooseName()
        }.apply {
            add(list)
            add(lock)
        }.show()
    }

    private fun choosePassword() {
        val ask = Ask(this, R.string.lock_title, getString(R.string.lock_text), yes = R.string.size_save) {}
        // You see what you type. With a hidden mistake, nobody could ever open the PDF.
        val field = ask.input(R.string.lock_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)
        field.filters = arrayOf(InputFilter.LengthFilter(40)) // Far below 127 bytes in every language. Readers do not agree on more.
        ask.yes.setOnClickListener {
            ask.dismiss()
            password = field.text.toString()
            chooseName()
        }
        fun update() = ask.yes.enable(field.length() > 0)
        update()
        field.onChange { update() }
        ask.show()
    }

    private fun unlocked(list: List<Page>) = list.any { sources[it.source].locked }

    /** The files of these pages. An empty page counts only if there is nothing else. */
    private fun used(list: List<Page>): List<Int> {
        val all = list.map { it.source }.distinct()
        return all.filter { !blanks.made(sources[it].uri) }.ifEmpty { all.take(1) }
    }

    /** The name of a file without its ending. */
    private fun name(source: Int) = sources[source].name.run { if (source in images) substringBeforeLast('.') else removeSuffix(".pdf").removeSuffix(".PDF") }

    private fun chooseName() {
        val chosen = pages.toSave
        val used = used(chosen)
        val name = name(used[0])
        startActivityForResult(
            Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf").putExtra(
                Intent.EXTRA_TITLE,
                when {
                    used.size > 1 -> getString(R.string.name_combined)
                    used[0] in images || scan.made(sources[used[0]].uri) || blanks.made(sources[used[0]].uri) -> name
                    chosen.size < pages.all.size -> getString(R.string.name_pages, name)
                    changed -> getString(R.string.name_edited, name)
                    password != null -> getString(R.string.name_locked, name)
                    unlocked(chosen) -> getString(R.string.name_unlocked, name.removeSuffix(getString(R.string.name_locked, "")))
                    size != Size.FULL -> getString(R.string.name_smaller, name)
                    else -> getString(R.string.name_edited, name)
                } + ".pdf"
            ), SAVE
        )
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        if (request == ADD) return byName(data?.chosen().orEmpty(), ::add)
        if (request == SCAN) return add(listOfNotNull(data?.scan))
        val to = data?.data ?: return
        if (request == PHOTO) return editor.usePhoto(to)
        if (request == PICTURE) return editor.usePicture(to)
        if (request == EXPORT) return editor.export(to)
        if (request == SPLIT) return whenOpen { split(pages.toSave, to) }
        if (request == PHOTOS) {
            folder = to
            return whenOpen { savePhotos(pages.toSave) }
        }
        if (opening == null) save(pages.toSave, to) else saveTo = to
    }

    /** The file picker made an empty file, so do not leave it there. */
    private fun giveUp(to: Uri, why: Int = R.string.cannot_save) {
        disk.execute { delete(to) }
        tell(why)
    }

    /**
     * A source that keeps all of its pages can keep its bookmarks and its form too. Takes the biggest, which saves the most
     * memory, but an image has nothing to keep. A source with a blacked out page would also keep the old page.
     */
    private fun base(list: List<Page>): Int {
        val kept = list.filter { !it.hides }.groupingBy { it.source }.eachCount()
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
        val size = size
        val password = password
        val unlocked = unlocked(list)
        // Not straight into the new file: you can choose a file to replace, and it can be one that we still read.
        val part = File.createTempFile("save", ".pdf", cacheDir)
        Pdfium.thread.execute {
            var picture: Bitmap? = null
            val written = write(list, base, part) { picture = it }
            // A file that you know has the size that you know. PDFium can make it a little bigger.
            val alone = sources.singleOrNull()?.takeIf { base == 0 && 0 !in images }
            val old = alone?.file?.statSize ?: part.length()
            // Not on the thread of PDFium, or the screen could not draw pages for a long time.
            thread {
                if (!written) part.delete()
                val (smallest, note) = if (written && size != Size.FULL) makeSmaller(part, size, list.size, old) else part to null
                val ready = when {
                    !written -> null
                    password != null -> rewrite(smallest, list.size, password) { from, to -> lock(from, to, password) }
                    unlocked -> rewrite(smallest, list.size, null, ::forgetPassword)
                    else -> smallest
                }
                disk.execute { finishSave(list, ready, to, picture, unlocked, password, note) }
            }
        }
    }

    /** Writes the pages to [part]. Returns false if it did not work. Only for the thread of PDFium. */
    private fun write(list: List<Page>, base: Int, part: File, picture: (Bitmap) -> Unit): Boolean {
        val hidden = list.filter { it.hides }
        var docs = LongArray(sources.size) { sources[it].doc }
        val over = File.createTempFile("marks", ".pdf", cacheDir)
        val edits = list.filter { it.edits.isNotEmpty() && !it.hides }.groupBy { it.source }
        val marked = list.filter { page -> !page.hides && page.marks.any { it.thing !is Highlight } }
        var marks = 0L
        val changed = ArrayList<Pair<Long, File>>()
        try {
            for ((source, pages) in edits) changed += withChanges(docs[source], pages).also { docs[source] = it.first }
            if (hidden.isNotEmpty()) changed += pictures(hidden).also { docs += it.first }
            if (marked.isNotEmpty()) {
                drawMarks(marked, over)
                if (marked.any { page -> page.marks.any { it.thing is Picture } }) pack(over)
                marks = Pdfium.open(ParcelFileDescriptor.open(over, MODE_READ_ONLY).detachFd())
                check(!Pdfium.isError(marks))
            }
            val written = ParcelFileDescriptor.open(part, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
                Pdfium.save(
                    it.fd, base, docs, IntArray(list.size) { i -> if (list[i].hides) sources.size else list[i].source },
                    IntArray(list.size) { i -> if (list[i].hides) hidden.indexOf(list[i]) else list[i].index },
                    IntArray(list.size) { i -> list[i].turns }, marks, IntArray(list.size) { i -> marked.indexOf(list[i]) }, lights(list)
                )
            }
            if (written && hidden.isNotEmpty()) {
                part.copyTo(over, overwrite = true)
                dropUnused(over, part)
            }
            return written && check(part, list.size, picture = picture)
        } catch (e: Exception) { // No space.
            return false
        } finally {
            if (marks != 0L && !Pdfium.isError(marks)) Pdfium.close(marks)
            for ((doc, file) in changed) {
                Pdfium.close(doc)
                file.delete()
            }
            over.delete()
        }
    }

    /** A PDF with a picture of each page and the marks on it, and its file. What is below a black box is not in it. */
    private fun pictures(list: List<Page>): Pair<Long, File> {
        val shots = ArrayList<File>()
        val new = File.createTempFile("pictures", ".pdf", cacheDir)
        try {
            for (page in list) {
                if (page.edits.isNotEmpty()) copy(page) // Without space for the changes, the picture would show the old text.
                val shot = File.createTempFile("page", ".jpg", cacheDir).also { shots += it }
                val photo = photo(page.copy(turns = 0))
                shot.outputStream().use { check(photo.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                photo.recycle()
            }
            imagesToPdf(new, shots.map { shot -> { shot.inputStream() } }, list.map { size(it)!! })
            val open = Pdfium.open(ParcelFileDescriptor.open(new, MODE_READ_ONLY).detachFd())
            check(!Pdfium.isError(open))
            return open to new
        } catch (e: Exception) {
            new.delete()
            throw e
        } finally {
            shots.forEach { it.delete() }
        }
    }

    /** A copy of [doc] with the text changes of [pages], and its file. */
    private fun withChanges(doc: Long, pages: List<Page>): Pair<Long, File> {
        val whole = File.createTempFile("whole", ".pdf", cacheDir)
        val new = File.createTempFile("changed", ".pdf", cacheDir)
        try {
            ParcelFileDescriptor.open(whole, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use { check(Pdfium.saveUnlocked(doc, it.fd)) }
            changeText(whole, new, pages.associate { it.index to it.edits })
            val open = Pdfium.open(ParcelFileDescriptor.open(new, MODE_READ_ONLY).detachFd())
            check(!Pdfium.isError(open))
            // The form knows what you filled in only if you fill it in again.
            Pdfium.fill(open, pages[0].answers)
            return open to new
        } catch (e: Exception) {
            new.delete()
            throw e
        } finally {
            whole.delete()
        }
    }

    /** Changes the lock of [old] with [work], and deletes [old]. Returns null if it did not work, because an open PDF must never look like a locked one. */
    private fun rewrite(old: File, count: Int, password: String?, work: (File, File) -> Unit): File? {
        val new = File.createTempFile("lock", ".pdf", cacheDir)
        val worked = try {
            work(old, new)
            FutureTask { check(new, count, password) {} }.also(Pdfium.thread::execute).get()
        } catch (e: Exception) { // No space, or a file that we do not understand.
            false
        }
        old.delete()
        if (!worked) new.delete()
        return new.takeIf { worked }
    }

    /** Returns the PDF to save, which is [full] if it cannot get smaller, and a text about its size. */
    private fun makeSmaller(full: File, size: Size, count: Int, old: Long): Pair<File, String> {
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
        return keep to when {
            worked == null -> getString(R.string.size_failed, new)
            keep.length() > old * 0.95 -> getString(R.string.size_same, new)
            else -> getString(R.string.size_changed, new, Formatter.formatShortFileSize(this, old))
        }
    }

    /** The highlights, as [Pdfium.save] wants them. */
    private fun lights(list: List<Page>) = list.flatMapIndexed { i, page ->
        if (page.hides) emptyList() else page.marks.flatMap { mark ->
            val thing = mark.thing as? Highlight ?: return@flatMap emptyList()
            val size = size(page)!!
            val all = mark.box
            listOf(i, thing.style, Color.red(mark.color), Color.green(mark.color), Color.blue(mark.color), thing.boxes.size).map(Int::toFloat) + thing.boxes.flatMap {
                listOf((all.left + it.left) / size.width, (all.top + it.top) / size.height, (all.left + it.right) / size.width, (all.top + it.bottom) / size.height)
            }
        }
    }.toFloatArray()

    /** Writes a PDF with only the other marks. Android puts the letters that you used in it, so the text looks the same on each device. */
    private fun drawMarks(list: List<Page>, to: File) {
        val pdf = PdfDocument()
        try {
            for (page in list) {
                val size = size(page)!!
                val sheet = pdf.startPage(PdfDocument.PageInfo.Builder(ceil(size.width).toInt(), ceil(size.height).toInt(), 1).create())
                page.marks.filter { it.thing !is Highlight }.forEach { it.draw(sheet.canvas) }
                pdf.finishPage(sheet)
            }
            to.outputStream().use(pdf::writeTo)
        } finally {
            pdf.close()
        }
    }

    /** Makes each photo in the PDF [over] a JPEG. Android writes them without any loss, and that is many times as big. */
    private fun pack(over: File) {
        val plain = File.createTempFile("plain", ".pdf", cacheDir)
        val small = File.createTempFile("small", ".pdf", cacheDir)
        try {
            val doc = Pdfium.open(ParcelFileDescriptor.open(over, MODE_READ_ONLY).detachFd())
            check(!Pdfium.isError(doc))
            try {
                ParcelFileDescriptor.open(plain, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use { check(Pdfium.saveUnlocked(doc, it.fd)) }
            } finally {
                Pdfium.close(doc)
            }
            if (shrink(plain, small, 300, 88, freeMemory())) small.copyTo(over, overwrite = true)
        } finally {
            plain.delete()
            small.delete()
        }
    }

    /** Opens the new file, so that a broken one never counts as saved. Also makes its picture for the list. */
    private fun check(part: File, count: Int, password: String? = null, picture: (Bitmap) -> Unit): Boolean {
        val doc = Pdfium.open(ParcelFileDescriptor.open(part, MODE_READ_ONLY).detachFd(), password?.let(::normal)?.toByteArray())
        if (Pdfium.isError(doc)) return false
        val sizes = Pdfium.pageSizes(doc)
        if (sizes.size / 2 == count) picture(render(doc, 0, ratio(sizes, 0), 56))
        Pdfium.close(doc)
        return sizes.size / 2 == count
    }

    /** [part] is null if something went wrong. */
    private fun finishSave(list: List<Page>, part: File?, to: Uri, picture: Bitmap?, unlocked: Boolean, password: String?, note: String?) {
        val locked = password != null
        // The owner of a locked file did not want it to be readable in a list.
        val done = part != null && deliver(part, to, list.size, saved, if (unlocked || locked) null else picture, locked)
        if (part == null) delete(to)
        val name = nameOf(to)
        part?.delete()
        runOnUiThread {
            saving = false
            progress = null
            if (done) {
                lastSaved = list
                if (list == pages.all) forgetScan()
                newest = readerScreen(this, to, list.indexOfFirst { it.id == lastEdited }.takeIf { it >= 0 }, password)
                setResult(RESULT_OK, newest)
            }
            when {
                !done -> tell(R.string.cannot_save)
                isFinishing || isDestroyed -> tell(Ui.string.saved)
                else -> Ask(
                    this, Ui.string.saved, listOfNotNull(name, note, if (locked) getString(R.string.saved_locked) else if (unlocked) getString(R.string.saved_unlocked) else null, if (list.any { it.hides }) getString(R.string.saved_hidden) else null).joinToString("\n\n"),
                    yes = Ui.string.share, no = Ui.string.done,
                ) { share(to) }.apply {
                    add(TextView(this@PagesActivity, null, 0, Ui.style.TextButton).apply {
                        setText(R.string.open_saved)
                        setOnClickListener { dismiss(); openSaved() }
                    })
                }.show()
            }
            if (!isDestroyed) refresh()
        }
    }

    /** The screen that started this one opens the new PDF. If you came from another app, this one does it. */
    private fun openSaved() {
        if (callingActivity?.packageName != packageName) startActivity(newest)
        finish()
    }

    private fun share(uri: Uri) {
        if (!sharePdf(uri)) tell(Ui.string.cannot_share)
    }

    // More

    /** What you can do with the selected pages, or with all of them. */
    private fun askMore() {
        val chosen = pages.selected.size
        val text = if (chosen == 0) getString(R.string.more_all) else resources.getQuantityString(R.plurals.more_selected, chosen, chosen)
        val ask = Ask(this, Ui.string.more, text, yes = Ui.string.done) {}
        ask.yes.visibility = View.GONE // A tap on a row is the answer.
        val list = choiceList()
        fun choice(name: Int, about: Int, action: () -> Unit) = addChoice(list, getString(name), getString(about)) { ask.dismiss(); action() }
        if (pages.toSave.size > 1) choice(R.string.split, R.string.split_about, ::askSplit)
        choice(R.string.as_photos, R.string.as_photos_about) { if (needsFolder) startActivityForResult(chooseFolder, PHOTOS) else savePhotos(pages.toSave) }
        choice(R.string.numbers, R.string.numbers_about, ::askNumbers)
        choice(R.string.watermark, R.string.watermark_about, ::askWatermark)
        ask.add(list)
        ask.show()
    }

    /** An input for a number of at most [digits] digits, and what to do with each new one. It is null if there is none. */
    private fun Ask.number(hint: Int, digits: Int, first: Int, changed: (Int?) -> Unit) {
        val field = input(hint, InputType.TYPE_CLASS_NUMBER)
        field.filters = arrayOf(InputFilter.LengthFilter(digits))
        field.onChange { changed(field.text.toString().toIntOrNull()) }
        field.setText(first.toString())
        field.selectAll()
    }

    private fun askSplit() {
        val all = pages.toSave.size
        val note = if (unlocked(pages.toSave)) getString(R.string.split_unlocked) else null
        val ask = Ask(this, R.string.split_title, " ", yes = Ui.string.folder_choose) { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), SPLIT) }
        ask.number(R.string.split_hint, 4, 1) {
            each = it ?: 0
            val parts = if (each == 0) 0 else (all + each - 1) / each
            ask.yes.enable(parts > 1)
            ask.text.text = listOfNotNull(getString(R.string.split_ask), if (parts > 0) resources.getQuantityString(R.plurals.split_makes, parts, parts) else null, note).joinToString(" ")
        }
        ask.show()
    }

    /** The answer of the file picker can come before the PDFs are open again. */
    private fun whenOpen(action: () -> Unit) {
        if (opening == null) action() else later = action
    }

    /** The name for part number [place] of [all]. The numbers have the same length, so that each list has them in order. */
    private fun partName(list: List<Page>, name: Int, place: Int, all: Int): String {
        val used = used(list)
        return getString(name, if (used.size > 1) getString(R.string.name_combined) else name(used[0]), (place + 1).toString().padStart(all.toString().length, '0'))
    }

    /** Runs [work] for each thing and shows how far it is. At the end, [done] gets the count, unless something went wrong. */
    private fun <T> saveEach(things: List<T>, work: (Int, T) -> Unit, done: (Int) -> Unit) {
        saving = true
        refresh()
        thread {
            var count = 0
            try {
                for ((i, thing) in things.withIndex()) {
                    runOnUiThread {
                        progress = getString(R.string.saving_part, i + 1, things.size)
                        findViewById<TextView>(R.id.save).text = progress
                    }
                    work(i, thing)
                    count++
                }
            } catch (e: Exception) { // No space, or you left the screen.
            } catch (e: OutOfMemoryError) {
            }
            runOnUiThread {
                saving = false
                progress = null
                if (count == things.size) done(count) else tell(getString(R.string.each_failed, count, things.size))
                if (!isDestroyed) refresh()
            }
        }
    }

    /** Runs [work] on the thread of PDFium and waits for it. The screen can draw between two of these. */
    private fun <T> onPdfium(work: () -> T): T = FutureTask {
        check(!isDestroyed) // The PDFs are closed.
        work()
    }.also(Pdfium.thread::execute).get()

    private fun split(list: List<Page>, to: Uri) {
        val parts = list.chunked(each.coerceAtLeast(1))
        if (parts.any { !fits(it, base(it)) }) return tell(R.string.too_big)
        val names = parts.indices.map { partName(list, R.string.name_part, it, parts.size) + ".pdf" }
        val unlocked = parts.map(::unlocked)
        saveEach(parts, { i, part ->
            var file = File.createTempFile("part", ".pdf", cacheDir)
            try {
                check(onPdfium { write(part, base(part), file) {} })
                if (unlocked[i]) file = rewrite(file, part.size, null, ::forgetPassword)!!
                val parent = DocumentsContract.buildDocumentUriUsingTree(to, DocumentsContract.getTreeDocumentId(to))
                val new = DocumentsContract.createDocument(contentResolver, parent, "application/pdf", names[i])!!
                try {
                    contentResolver.openOutputStream(new)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
                } catch (e: Exception) {
                    delete(new) // Half a PDF is worse than none.
                    throw e
                }
            } finally {
                file.delete()
            }
        }) { count ->
            lastSaved = list
            tell(resources.getQuantityString(R.plurals.split_done, count, count))
        }
    }

    private fun savePhotos(list: List<Page>) {
        val names = list.indices.map { partName(list, R.string.name_page, it, list.size) + ".jpg" }
        saveEach(list, { i, page ->
            val file = File.createTempFile("page", ".jpg", cacheDir)
            try {
                val photo = onPdfium { photo(page) }
                file.outputStream().use { check(photo.compress(Bitmap.CompressFormat.JPEG, 90, it)) }
                photo.recycle()
                savePhoto(file, names[i])
            } finally {
                file.delete()
            }
        }) { count -> tell(resources.getQuantityString(R.plurals.photos_done, count, count, savedIn ?: getString(R.string.your_folder))) }
    }

    /** The page as you see it, with your marks, at 200 dots per inch. */
    private fun photo(page: Page): Bitmap {
        val size = size(page) ?: SizeF(595f, 842f) // A broken page is white.
        val scale = min(200f / 72, sqrt(MOST_DOTS / (size.width * size.height)))
        val flat = picture(page, RectF(0f, 0f, size.width, size.height), scale)
        val canvas = Canvas(flat).apply { scale(scale, scale) }
        page.marks.forEach { it.draw(canvas) }
        if (page.turns == 0) return flat
        return Bitmap.createBitmap(flat, 0, 0, flat.width, flat.height, Matrix().apply { postRotate(90f * page.turns) }, false).also { flat.recycle() }
    }

    /** Gives each of the pages other marks, as one step to undo. A broken page has no size, so it stays as it is. */
    private fun mark(list: List<Page>, new: (Int, Page, SizeF) -> List<Mark>) {
        val places = list.withIndex().associate { (i, page) -> page.id to i }
        pages.change(pages.all.map { page ->
            val place = places[page.id]
            val size = size(page)
            if (place == null || size == null) page else page.copy(marks = new(place, page, size))
        })
        refresh()
    }

    private fun askNumbers() {
        val list = pages.toSave
        val corners = RadioGroup(this)
        val choices = Corner.entries.map { corner ->
            RadioButton(this).also {
                it.setText(corner.label)
                it.setTextAppearance(Ui.style.Body)
                it.minHeight = (48 * resources.displayMetrics.density).toInt()
                it.id = View.generateViewId()
                corners.addView(it, -1, -2)
            }
        }
        choices[0].isChecked = true
        var first = 1
        val ask = Ask(this, R.string.numbers, getString(R.string.numbers_ask), yes = R.string.put) {
            val corner = Corner.entries[choices.indexOfFirst { it.isChecked }]
            mark(list) { i, page, size -> page.marks + numberOn(size, page.turns, first + i, corner) }
        }
        ask.number(R.string.numbers_hint, 5, 1) {
            first = it ?: 0
            ask.yes.enable(it != null)
        }
        ask.add(corners)
        ask.show()
    }

    /** A page has at most one, so a new one takes the place of the old one. */
    private fun askWatermark() {
        val list = pages.toSave
        val old = list.flatMap { it.marks }.firstNotNullOfOrNull { it.thing as? Watermark }
        fun put(text: String?) = mark(list) { _, page, size -> listOfNotNull(text?.let { Watermark.on(size, page.turns, it) }) + page.marks.filter { it.thing !is Watermark } }
        lateinit var field: EditText
        val ask = Ask(this, R.string.watermark, getString(R.string.watermark_ask), yes = R.string.put) { field.text.toString().trim().takeIf { it.isNotEmpty() }?.let(::put) }
        field = ask.input(R.string.text_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        field.filters = arrayOf(InputFilter.LengthFilter(60))
        field.setText(old?.text.orEmpty())
        field.setSelection(field.length())
        if (old != null) ask.add(TextView(this, null, 0, Ui.style.TextButton).apply {
            setText(R.string.watermark_remove)
            setOnClickListener {
                ask.dismiss()
                put(null)
            }
        })
        ask.show()
    }

    // Leave

    // Several files in one list are a change too: you came to combine them. A scan is in no file of yours yet.
    private val changed get() = restored || pages.canUndo || sources.size > 1 || sources.any { scan.made(it.uri) }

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
        Pdfium.thread.execute {
            copies.values.forEach { it.close() }
            sources.forEach { Pdfium.close(it.doc) }
        }
        val own = if (isFinishing) sources.map { it.uri } else emptyList()
        disk.execute {
            sources.forEach { it.file.close() }
            own.forEach { scan.delete(it); blanks.delete(it) }
            if (isFinishing) editor.deletePictures()
        }
    }
}
