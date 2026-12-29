package dev.mrwick.documents

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView
import android.widget.Toast
import dev.mrwick.files.disk
import dev.mrwick.files.share
import dev.mrwick.files.sharedFile
import dev.mrwick.files.DOCX
import dev.mrwick.files.TEXT
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import java.io.File
import java.util.concurrent.Executors

/** An open document: the bar, the text, and the buttons for a change. */
@SuppressLint("ViewConstructor")
class Reader(private val activity: Activity, private val open: Open, place: Float, private val saveCopy: () -> Unit, private val reopen: () -> Unit) : LinearLayout(activity) {
    private val settings = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val store = Store(activity)
    private val keyboard = activity.getSystemService(InputMethodManager::class.java)
    private val painter = Painter(activity, open.doc, open.body)
    val doc = DocView(activity, painter)
    private val query: EditText
    private val found: TextView
    private val save: Button

    /** The text that is in the file of the person. A draft has other text from the start. */
    private var savedVersion = if (open.draft == null) open.body.version else -1
    private var keptVersion = open.body.version
    private val changed get() = open.body.version != savedVersion
    private var saving = false

    init {
        orientation = VERTICAL
        activity.layoutInflater.inflate(R.layout.reader, this)
        painter.size = settings.getFloat("text_size", 16f)
        painter.ready = doc::redraw
        painter.openLink = ::follow
        painter.openNote = ::showNote
        findViewById<FrameLayout>(R.id.place).addView(doc)
        doc.position = place
        doc.onSize = { settings.edit().putFloat("text_size", it).apply() }
        doc.onLocked = { say(R.string.locked_part) }
        doc.onChange = ::show
        doc.finds = { par -> finds.filter { it.par === par }.map { it.at } to finds.getOrNull(chosen)?.takeIf { it.par === par }?.at }

        findViewById<TextView>(Ui.id.title).run {
            text = open.name
            tooltipText = open.name
        }
        query = findViewById(Ui.id.query)
        found = findViewById(Ui.id.found)
        save = findViewById(R.id.save)
        query.setHint(R.string.search_hint)
        click(Ui.id.back) { activity.onBackPressed() }
        click(R.id.search) { openSearch() }
        click(R.id.edit) { edit() }
        click(R.id.more) { showMenu(it) }
        click(R.id.save) { save() }
        click(R.id.undo) { doc.undo() }
        click(R.id.redo) { doc.redo() }
        for ((button, flag) in FLAGS) click(button) { doc.editor()?.toggle(flag) }
        click(Ui.id.search_close) { closeSearch() }
        click(Ui.id.next) { move(1) }
        click(Ui.id.previous) { move(-1) }
        val search = Runnable { search() }
        query.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable) {
                removeCallbacks(search)
                postDelayed(search, 250) // Wait for a pause in the typing.
            }

            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = Unit
        })
        query.setOnEditorActionListener { _, _, _ -> hideKeyboard(); true }
        show()
        if (open.draft != null) doc.editing = true
        show()
    }

    private fun click(id: Int, act: (View) -> Unit) = findViewById<View>(id).setOnClickListener(act)

    private fun say(text: Int) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()

    private fun hideKeyboard() = keyboard.hideSoftInputFromWindow(windowToken, 0)

    /** Shows the buttons that fit the moment. */
    private fun show() {
        val on = doc.editing
        fun visible(id: Int, yes: Boolean) { findViewById<View>(id).visibility = if (yes) VISIBLE else GONE }
        visible(R.id.edit, !on)
        visible(R.id.search, !on)
        visible(R.id.save, on)
        visible(R.id.tools, on)
        if (!on) return
        save.isEnabled = !saving && (changed || doc.editor()?.changed == true)
        save.alpha = if (save.isEnabled) 1f else 0.4f
        fun enable(id: Int, yes: Boolean) = findViewById<View>(id).run { isEnabled = yes; alpha = if (yes) 1f else 0.4f }
        enable(R.id.undo, open.body.canUndo || doc.editor()?.changed == true)
        enable(R.id.redo, open.body.canRedo)
        val editor = doc.editor()
        for ((button, flag) in FLAGS) {
            visible(button, !open.doc.plain)
            enable(button, editor != null)
            findViewById<View>(button).isSelected = editor?.has(flag) == true
        }
        if (open.body.version != keptVersion) {
            keptVersion = open.body.version
            removeCallbacks(keep)
            postDelayed(keep, 1000)
        }
    }

    // Changes

    private fun edit() {
        closeSearch()
        doc.editing = true
        show()
        doc.focusFirst()
    }

    private val keep = Runnable { keepNow() }

    private fun keepNow() {
        val pieces = if (changed) open.body.copy() else null // You took all changes back.
        writer.execute {
            try {
                if (pieces == null) store.drop(open.uri) else store.keep(open, pieces)
            } catch (e: Exception) { // No space. Save will say so.
            }
        }
    }

    /** You leave the app, and Android may close it. */
    fun pause() {
        doc.commit()
        removeCallbacks(keep)
        if (!saving) keepNow()
    }

    private fun save(then: () -> Unit = {}) {
        doc.commit()
        if (saving) return
        if (!store.canWrite(open.uri)) return Ask(activity, R.string.copy_title, activity.getString(R.string.copy_text), R.string.copy_choose) { saveCopy() }.show()
        saving = true
        show()
        val version = open.body.version
        val pieces = open.body.copy()
        val recents = dev.mrwick.files.Recents(activity)
        removeCallbacks(keep)
        writer.execute {
            val result = store.save(open, pieces, recents)
            activity.runOnUiThread {
                saving = false
                if (result == Store.Saved.YES) {
                    savedVersion = version
                    if (!activity.isDestroyed) say(Ui.string.saved)
                    if (changed) keepNow() // You typed on while it saved.
                }
                if (activity.isDestroyed) return@runOnUiThread
                show()
                when (result) {
                    Store.Saved.YES -> then()
                    Store.Saved.NO -> Ask(activity, R.string.save_failed_title, activity.getString(R.string.save_failed_text), R.string.copy_choose) { saveCopy() }.show()
                    Store.Saved.CHANGED -> Ask(activity, R.string.changed_title, activity.getString(R.string.changed_text), R.string.copy_choose) { saveCopy() }.show()
                }
            }
        }
    }

    /** Writes a copy to [to], and calls [done] when it is there. */
    fun saveTo(to: Uri, done: (Boolean) -> Unit) {
        doc.commit()
        val pieces = open.body.copy()
        removeCallbacks(keep)
        saving = true
        stopEditing() // What you type now would not be in the copy.
        val version = open.body.version
        writer.execute {
            val worked = store.saveCopy(open, pieces, to)
            activity.runOnUiThread {
                saving = false
                if (worked) savedVersion = version
                else doc.editing = true
                if (!activity.isDestroyed) { show(); done(worked) }
            }
        }
    }

    /** Returns false if there is nothing to go back from, so the document can close. */
    fun back(): Boolean {
        if (closeSearch()) return true
        if (!doc.editing) return false
        doc.commit()
        if (!changed) { stopEditing(); return true }
        val ask = Ask(activity, R.string.leave_title, activity.getString(R.string.leave_text), R.string.save, R.string.leave_no) { save(::stopEditing) }
        ask.findViewById<View>(Ui.id.ask_no).setOnClickListener {
            ask.dismiss()
            removeCallbacks(keep)
            savedVersion = open.body.version // Nothing is left to keep.
            writer.execute {
                store.drop(open.uri)
                activity.runOnUiThread { if (!activity.isDestroyed) reopen() }
            }
        }
        ask.show()
        return true
    }

    private fun stopEditing() {
        hideKeyboard()
        doc.requestFocus()
        doc.editing = false
        show()
    }

    // Menu

    private fun showMenu(button: View) {
        doc.commit()
        val menu = PopupMenu(activity, button)
        fun add(text: Int, act: () -> Unit) = menu.menu.add(text).setOnMenuItemClickListener { act(); true }
        if (headings().isNotEmpty()) add(R.string.contents, ::showContents)
        if (doc.editing) add(Ui.string.search, ::openSearch)
        add(R.string.text_size, ::askSize)
        add(Ui.string.share, ::share)
        add(R.string.save_copy) { saveCopy() }
        if (!changed) {
            store.backup(open.uri)?.let { add(R.string.go_back) { goBack(R.string.go_back, R.string.go_back_text, it) } }
            store.original(open.uri)?.let { add(R.string.go_first) { goBack(R.string.go_first, R.string.go_first_text, it) } }
        }
        menu.show()
    }

    private fun goBack(title: Int, text: Int, old: File) = Ask(activity, title, activity.getString(text), R.string.go_back_yes) {
        writer.execute {
            val worked = try { store.goBack(open, old); true } catch (e: Exception) { false }
            activity.runOnUiThread { if (worked && !activity.isDestroyed) reopen() }
        }
    }.show()

    private fun share() {
        val pieces = open.body.copy()
        writer.execute {
            val name = try { store.share(open, pieces) } catch (e: Exception) { null }
            activity.runOnUiThread {
                if (!activity.isDestroyed && (name == null || !activity.share(listOf(activity.sharedFile(name)), if (open.doc.plain) TEXT else DOCX))) say(Ui.string.cannot_share)
            }
        }
    }

    private fun askSize() {
        val row = activity.layoutInflater.inflate(R.layout.size, null)
        val now = row.findViewById<TextView>(R.id.size)
        fun show() { now.text = activity.getString(R.string.percent, Math.round(painter.size / 16 * 100)) }
        row.findViewById<View>(R.id.smaller).setOnClickListener { doc.resize(painter.size / 1.1f); show() }
        row.findViewById<View>(R.id.larger).setOnClickListener { doc.resize(painter.size * 1.1f); show() }
        show()
        Ask(activity, R.string.text_size, "", Ui.string.done) {}.also { it.add(row); it.alone() }.show()
    }

    /** Leaves only the button that closes the card. */
    private fun Ask.alone() { findViewById<View>(Ui.id.ask_no).visibility = GONE }

    private fun headings() = open.body.pars.mapNotNull { par -> open.body.shape(par).outline?.takeIf { it < 9 }?.let { par to it } }.toList()

    private fun showContents() {
        val list = LinearLayout(activity)
        list.orientation = VERTICAL
        val ask = Ask(activity, R.string.contents, "", Ui.string.privacy_close) {}
        for ((par, level) in headings()) {
            val text = painter.read(par).text.toString().replace("\uFFFC", "").trim()
            if (text.isEmpty()) continue
            val row = activity.layoutInflater.inflate(R.layout.heading, list, false) as TextView
            row.text = listOfNotNull(par.label, text).joinToString(" ")
            row.setPaddingRelative(painter.dp(16) * level.coerceAtMost(4), 0, 0, 0)
            row.setOnClickListener { ask.dismiss(); doc.goTo(doc.itemOf(par)) }
            list.addView(row)
        }
        ask.add(list)
        ask.alone()
        ask.show()
    }

    private fun follow(link: Link) {
        val anchor = link.anchor
        if (link.id == null && anchor != null) {
            val wanted = ":name=\"${escape(anchor)}\""
            val par = open.body.pars.find { wanted in String(it.bytes, it.from, it.to - it.from) } ?: return
            return doc.goTo(doc.itemOf(par))
        }
        val address = Uri.parse(open.doc.address(link.id ?: return) ?: return)
        if (address.scheme?.lowercase() !in setOf("http", "https", "mailto", "tel")) return say(R.string.cannot_follow)
        // A document can show one address and open another one, so you see the real one first.
        Ask(activity, R.string.link_title, address.toString(), R.string.link_open) {
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, address))
            } catch (e: RuntimeException) {
                say(R.string.cannot_follow)
            }
        }.show()
    }

    private fun showNote(note: Thing.Note) = disk.execute {
        val text = try { open.doc.note(note.id, note.end) } catch (e: Exception) { "" }
        activity.runOnUiThread {
            if (!activity.isDestroyed) Ask(activity, R.string.note_title, text, Ui.string.privacy_close) {}.also { it.alone() }.show()
        }
    }

    // Search

    private class Find(val par: Par, val at: IntRange)

    private var finds = emptyList<Find>()
    private var chosen = -1
    private var run = 0

    private fun openSearch() {
        findViewById<View>(R.id.title_row).visibility = GONE
        findViewById<View>(Ui.id.search_row).visibility = VISIBLE
        query.requestFocus()
        keyboard.showSoftInput(query, 0)
    }

    private fun closeSearch(): Boolean {
        val row = findViewById<View>(Ui.id.search_row)
        if (row.visibility != VISIBLE) return false
        hideKeyboard()
        query.text.clear()
        row.visibility = GONE
        findViewById<View>(R.id.title_row).visibility = VISIBLE
        doc.requestFocus()
        return true
    }

    private fun search() {
        val id = ++run
        val wanted = query.text.toString().trim()
        if (wanted.isEmpty()) return showFinds(emptyList(), -1)
        val from = open.body.items.getOrNull(doc.position.toInt())
        val pars = open.body.pars.toList()
        disk.execute {
            val all = ArrayList<Find>()
            var start = -1
            for (par in pars) {
                if (id != run) return@execute
                if (doc.itemOf(par) === from && start < 0) start = all.size
                val text = painter.read(par).text
                var at = text.indexOf(wanted, 0, ignoreCase = true)
                while (at >= 0) {
                    all.add(Find(par, at until at + wanted.length))
                    at = text.indexOf(wanted, at + wanted.length, ignoreCase = true)
                }
            }
            activity.runOnUiThread { if (id == run && !activity.isDestroyed) showFinds(all, if (all.isEmpty()) -1 else start.coerceAtLeast(0) % all.size) }
        }
    }

    private fun showFinds(all: List<Find>, at: Int) {
        finds = all
        chosen = at
        found.text = when {
            at >= 0 -> activity.getString(R.string.place_of, at + 1, all.size)
            query.text.isBlank() -> ""
            else -> activity.getString(Ui.string.no_match)
        }
        if (at >= 0) doc.goTo(doc.itemOf(all[at].par))
        doc.showFinds()
    }

    private fun move(by: Int) {
        hideKeyboard()
        if (finds.isNotEmpty()) showFinds(finds, (chosen + by + finds.size) % finds.size)
    }

    fun close() {
        run++
        // The last draft can still need the file.
        writer.execute {
            open.doc.close()
            open.file.delete()
        }
    }

    private companion object {
        /** One after the other, so an old draft never comes after a new file. */
        val writer = Executors.newSingleThreadExecutor()!!
        val FLAGS = listOf(R.id.bold to "b", R.id.italic to "i", R.id.underline to "u")
    }
}
