package dev.mrwick.pdf

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.print.PrintManager
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView
import dev.mrwick.files.Recents
import dev.mrwick.files.disk
import dev.mrwick.pdfium.Chapter
import dev.mrwick.pdfium.Link
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.contents
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.addChoice
import dev.mrwick.ui.askLink
import dev.mrwick.ui.choiceList
import dev.mrwick.ui.enable
import dev.mrwick.ui.onChange
import dev.mrwick.ui.tell
import kotlin.math.abs

/** An open document: the pages, and the bar that you show and hide with a tap. */
@SuppressLint("ViewConstructor")
class Reader(
    private val activity: Activity,
    private val name: String,
    private val uri: Uri,
    private val key: String,
    private val file: ParcelFileDescriptor,
    private val password: String?,
    val pages: PagesView,
) : FrameLayout(activity) {
    val locked get() = password != null

    private val settings = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val finder = Finder(pages.doc, pages.count, ::showFound)
    private val keyboard = activity.getSystemService(InputMethodManager::class.java)
    private val touchReader = activity.getSystemService(AccessibilityManager::class.java)
    private val bar: View
    private val titleRow: View
    private val searchRow: View
    private val query: EditText
    private val found: TextView
    private var barShown = true
    private var jumped = false // True after the first match of this search is on the screen.

    init {
        addView(pages, LayoutParams(-1, -1))
        activity.layoutInflater.inflate(R.layout.bar, this)
        bar = getChildAt(1)
        pages.id = generateViewId()
        bar.accessibilityTraversalBefore = pages.id // A screen reader would only get to the bar after the last page.
        titleRow = findViewById(R.id.title_row)
        searchRow = findViewById(Ui.id.search_row)
        query = findViewById(Ui.id.query)
        found = findViewById(Ui.id.found)
        query.setHint(R.string.search_hint)

        pages.dark = settings.getBoolean("dark_pages", false)
        pages.cut = settings.getBoolean("cut_edges", false)
        pages.finder = finder
        pages.onTap = { showBar(!barShown) }
        pages.onReadOn = { showBar(false) }
        pages.onLink = ::follow
        pages.onLinks = ::askLink
        pages.onNumber = ::askPage
        pages.onFirstPage = {
            Pdfium.thread.execute {
                val found = Pdfium.contents(pages.doc)
                post { chapters = found }
            }
        }

        findViewById<TextView>(Ui.id.title).run {
            text = name
            tooltipText = name // A long press shows a name that is too long for the bar.
        }
        findViewById<View>(Ui.id.back).setOnClickListener { activity.finish() }
        findViewById<View>(R.id.write).setOnClickListener { edit(pages.currentPage()) }
        findViewById<View>(R.id.search).setOnClickListener { openSearch() }
        findViewById<View>(R.id.more).setOnClickListener(::showMenu)
        findViewById<View>(Ui.id.search_close).setOnClickListener { closeSearch() }
        findViewById<View>(Ui.id.next).setOnClickListener { move(true) }
        findViewById<View>(Ui.id.previous).setOnClickListener { move(false) }

        val search = Runnable {
            jumped = false
            finder.start(query.text.toString().trim(), pages.currentPage())
        }
        query.onChange {
            removeCallbacks(search)
            postDelayed(search, 250) // Wait for a pause in the typing.
        }
        query.setOnEditorActionListener { _, _, _ ->
            keyboard.hideSoftInputFromWindow(windowToken, 0)
            true
        }
    }

    // The bar

    private fun showBar(show: Boolean) {
        // A search needs its bar. A screen reader user cannot tap the page to get the bar back.
        val wanted = show || searchRow.visibility == VISIBLE || touchReader.isTouchExplorationEnabled
        if (wanted == barShown) return
        barShown = wanted
        bar.animate().cancel()
        if (wanted) bar.visibility = VISIBLE
        bar.animate().setDuration(160).setInterpolator(DecelerateInterpolator()).translationY(if (wanted) 0f else -bar.height - bar.elevation)
            .withEndAction { if (!barShown) bar.visibility = INVISIBLE } // Hidden buttons must not take focus.
    }

    private fun showMenu(button: View) {
        val menu = PopupMenu(activity, button)
        menu.menu.add(Ui.string.share).setOnMenuItemClickListener { share(); true }
        val printer = activity.getSystemService(PrintManager::class.java)
        if (printer != null) menu.menu.add(R.string.print).setOnMenuItemClickListener {
            printer.print(name, Printing(name, pages, file, locked), null)
            true
        }
        if (aloud == null) menu.menu.add(R.string.aloud).setOnMenuItemClickListener { readAloud(); true }
        if (chapters.isNotEmpty()) menu.menu.add(R.string.contents).setOnMenuItemClickListener { showContents(); true }
        if (pages.count > 1) menu.menu.add(R.string.go_to_page).setOnMenuItemClickListener { askPage(); true }
        menu.menu.add(R.string.change_pages).setOnMenuItemClickListener { edit(null); true }
        menu.menu.add(R.string.dark_pages).setCheckable(true).setChecked(pages.dark).setOnMenuItemClickListener {
            pages.dark = !pages.dark
            settings.edit().putBoolean("dark_pages", pages.dark).apply()
            true
        }
        menu.menu.add(R.string.cut_edges).setCheckable(true).setChecked(pages.cut).setOnMenuItemClickListener {
            pages.selection.clear()
            pages.cut = !pages.cut
            settings.edit().putBoolean("cut_edges", pages.cut).apply()
            true
        }
        menu.show()
    }

    /** The private copy of a file that another app let us read only once, or null. */
    private fun copy() = Recents(activity).all().find { it.key == key && it.uri.scheme == "file" }

    /** Opens the editor on [page], or on the list of pages. */
    private fun edit(page: Int?) = activity.startActivityForResult(pagesScreen(activity, listOf(copy()?.uri ?: uri), page, password), EDIT)

    private fun share() {
        val copy = copy()
        val address = if (copy == null) uri else Uri.parse("content://com.teaspoonapps.pdf.copies/$key/${Uri.encode(name)}")
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, address)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        send.clipData = ClipData.newRawUri(null, address) // Lets the share screen itself read the name.
        try {
            activity.startActivity(Intent.createChooser(send, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(ComponentName(activity, PagesActivity::class.java))))
        } catch (e: RuntimeException) { // The app that sent the file does not let us pass it on, or the copy is gone.
            activity.tell(Ui.string.cannot_share)
        }
    }

    // Read aloud

    private var aloud: Aloud? = null

    private fun readAloud() {
        closeSearch()
        pages.selection.clear()
        activity.layoutInflater.inflate(R.layout.aloud, this)
        val panel = getChildAt(childCount - 1)
        fun room(high: Int) {
            val space = pages.layoutParams as LayoutParams
            if (space.bottomMargin == high) return
            space.bottomMargin = high
            pages.post { pages.requestLayout() } // Android skips a request during a layout.
        }
        panel.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ -> if (aloud != null) room(bottom - top) }
        aloud = Aloud(activity, pages, panel) {
            aloud = null
            removeView(panel)
            room(0)
        }
    }

    /** You left the screen. */
    fun pause() {
        aloud?.pause()
    }

    // Go to another place

    private var chapters = emptyList<Chapter>()
    private var list: View? = null // The table of contents, if it is on the screen.
    private val jumps = ArrayList<Pair<Float, Int>>() // Where you were before each jump, and the page that you went to.

    private fun jump(place: Float) {
        jumps += pages.position to place.toInt()
        pages.goTo(place)
    }

    /** Goes back to where you were before the last jump. If you read on somewhere else since then, Back closes the document as usual. */
    private fun jumpBack(): Boolean {
        val (from, to) = jumps.removeLastOrNull() ?: return false
        if (abs(pages.currentPage() - to) > 2) {
            jumps.clear()
            return false
        }
        pages.goTo(from, below = false)
        return true
    }

    /** Returns false if there is nothing to go back from, so the document can close. */
    fun back(): Boolean = when {
        list != null -> { closeContents(); true }
        aloud != null -> { aloud!!.close(); true }
        pages.selection.active -> { pages.selection.clear(); true }
        else -> closeSearch() || jumpBack()
    }

    private fun askPage() {
        val ask = Ask(activity, R.string.go_to_page, resources.getString(R.string.page_range, pages.count), R.string.go) {}
        val input = ask.input(R.string.page_hint, InputType.TYPE_CLASS_NUMBER)
        fun wanted() = input.text.toString().toIntOrNull()?.takeIf { it in 1..pages.count }
        fun check() = ask.yes.enable(wanted() != null)
        input.onChange { check() }
        ask.yes.setOnClickListener {
            val page = wanted() ?: return@setOnClickListener
            ask.dismiss()
            jump(page - 1f)
        }
        check()
        ask.show()
    }

    private fun follow(link: Link) {
        val text = link.address ?: return jump(link.place)
        activity.askLink(text)
    }

    private fun askLink(links: List<Link>) {
        links.singleOrNull()?.let { return follow(it) }
        val ask = Ask(activity, R.string.follow_link, "", Ui.string.done) {}
        ask.yes.visibility = GONE // A tap on a row is the answer.
        val rows = activity.choiceList()
        for (link in links) activity.addChoice(rows, link.address ?: resources.getString(R.string.page_number, link.place.toInt() + 1), "") { ask.dismiss(); follow(link) }
        ask.add(rows)
        ask.show()
    }


    private fun showContents() {
        val view = activity.layoutInflater.inflate(R.layout.contents, this, false)
        val now = chapters.indexOfLast { it.place < pages.currentPage() + 1 } // The chapter that you read.
        view.findViewById<TextView>(Ui.id.title).setText(R.string.contents)
        view.findViewById<View>(Ui.id.back).setOnClickListener { closeContents() }
        view.findViewById<ListView>(R.id.chapters).run {
            adapter = object : BaseAdapter() {
                override fun getCount() = chapters.size
                override fun getItem(at: Int) = chapters[at]
                override fun getItemId(at: Int) = at.toLong()
                override fun getView(at: Int, old: View?, parent: ViewGroup) = (old ?: activity.layoutInflater.inflate(R.layout.chapter, parent, false)).also {
                    val chapter = chapters[at]
                    it.setPaddingRelative(((16 + 16 * chapter.level.coerceAtMost(4)) * resources.displayMetrics.density).toInt(), 0, it.paddingEnd, 0)
                    it.findViewById<TextView>(R.id.chapter).text = chapter.title
                    it.findViewById<TextView>(R.id.chapter_page).run {
                        text = "${chapter.place.toInt() + 1}"
                        contentDescription = resources.getString(R.string.page_number, chapter.place.toInt() + 1)
                    }
                    it.isActivated = at == now
                }
            }
            setOnItemClickListener { _, _, at, _ -> closeContents(); jump(chapters[at].place) }
            setSelection((now - 2).coerceAtLeast(0))
        }
        list = view
        addView(view, LayoutParams(-1, -1))
        // A screen reader must not find what is behind the list.
        for (behind in listOf(pages, bar)) behind.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }

    private fun closeContents() {
        removeView(list ?: return)
        list = null
        for (behind in listOf(pages, bar)) behind.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_AUTO
        pages.requestFocus()
    }

    // Search

    private fun openSearch() {
        pages.selection.clear()
        titleRow.visibility = GONE
        searchRow.visibility = VISIBLE
        showBar(true)
        query.requestFocus()
        keyboard.showSoftInput(query, 0)
    }

    /** Returns false if there was no search to close. */
    fun closeSearch(): Boolean {
        if (searchRow.visibility != VISIBLE) return false
        keyboard.hideSoftInputFromWindow(windowToken, 0)
        query.text.clear()
        finder.stop()
        searchRow.visibility = GONE
        titleRow.visibility = VISIBLE
        pages.requestFocus()
        pages.invalidate()
        return true
    }

    private fun move(forward: Boolean) {
        keyboard.hideSoftInputFromWindow(windowToken, 0)
        finder.move(forward)
        pages.showMatch()
    }

    private fun showFound() {
        found.text = when {
            finder.total > 0 -> resources.getString(R.string.page_short, finder.place, finder.total)
            finder.running || query.text.isBlank() -> ""
            else -> resources.getString(Ui.string.no_match)
        }
        if (finder.total > 0 && !jumped) {
            jumped = true
            pages.showMatch()
        }
        if (!finder.running && !finder.sawText && query.text.isNotBlank()) {
            activity.tell(R.string.no_text)
        }
        pages.invalidate()
    }

    fun close() {
        aloud?.close()
        finder.stop()
        pages.close()
        disk.execute { file.close() }
    }
}
