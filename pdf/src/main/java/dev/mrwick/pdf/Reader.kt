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
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import dev.mrwick.files.Recents
import dev.mrwick.files.disk
import dev.mrwick.ui.R as Ui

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
        pages.finder = finder
        pages.onTap = { showBar(!barShown) }
        pages.onReadOn = { showBar(false) }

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
        query.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable) {
                removeCallbacks(search)
                postDelayed(search, 250) // Wait for a pause in the typing.
            }

            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = Unit
        })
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
        menu.menu.add(R.string.change_pages).setOnMenuItemClickListener { edit(null); true }
        menu.menu.add(R.string.dark_pages).setCheckable(true).setChecked(pages.dark).setOnMenuItemClickListener {
            pages.dark = !pages.dark
            settings.edit().putBoolean("dark_pages", pages.dark).apply()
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
            Toast.makeText(activity, Ui.string.cannot_share, Toast.LENGTH_LONG).show()
        }
    }

    // Search

    private fun openSearch() {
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
            Toast.makeText(activity, R.string.no_text, Toast.LENGTH_LONG).show()
        }
        pages.invalidate()
    }

    fun close() {
        finder.stop()
        pages.close()
        disk.execute { file.close() }
    }
}
