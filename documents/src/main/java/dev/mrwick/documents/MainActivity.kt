package dev.mrwick.documents

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.Toast
import dev.mrwick.files.DOCX
import dev.mrwick.files.TEXT
import dev.mrwick.files.Recents
import dev.mrwick.files.delete
import dev.mrwick.files.disk
import dev.mrwick.ui.Ask
import dev.mrwick.ui.addChoice
import dev.mrwick.ui.choiceList
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.Row as Line
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.setScreen
import java.io.FileNotFoundException

/** Shows the start screen, or a document if the intent has one. */
class MainActivity : Activity() {
    private var start: StartScreen? = null // Null if a document is on the screen.
    private var reader: Reader? = null
    private var open: Open? = null
    private val recents by lazy { Recents(this) }
    private val store by lazy { Store(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uri = intent.data ?: return showStart()
        // Android closed the app while you were away. Then your changes come back without a question.
        load(uri, again = state != null || intent.getBooleanExtra(AGAIN, false))
    }

    // A document

    private fun load(uri: Uri, again: Boolean) {
        showSpinner()
        disk.execute {
            val draft = store.draft(uri)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (draft == null || again) return@runOnUiThread open(uri, draft)
                val ask = Ask(this, R.string.draft_title, getString(R.string.draft_text), R.string.draft_yes, R.string.draft_no) { open(uri, draft) }
                ask.findViewById<View>(Ui.id.ask_no).setOnClickListener {
                    ask.dismiss()
                    disk.execute { store.drop(draft.uri); runOnUiThread { open(uri, null) } }
                }
                ask.setOnCancelListener { finish() }
                ask.show()
            }
        }
    }

    private fun showSpinner() {
        val spinner = ProgressBar(this)
        spinner.visibility = View.INVISIBLE
        spinner.postDelayed({ spinner.visibility = View.VISIBLE }, 300) // No flash on a fast open.
        setScreen(spinner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
    }

    private fun open(uri: Uri, draft: Draft?) = disk.execute {
        var message = 0
        val new = try {
            store.open(uri, draft, recents)
        } catch (e: OldFile) {
            message = if (e.locked) R.string.has_password else R.string.old_file
            null
        } catch (e: FileNotFoundException) {
            recents.remove(uri)
            message = R.string.cannot_find
            null
        } catch (e: OutOfMemoryError) {
            message = R.string.too_big
            null
        } catch (e: Exception) { // Damaged, or the app that owns the file does not let us read it.
            message = R.string.cannot_open
            null
        }
        runOnUiThread {
            if (isDestroyed) new?.run { doc.close(); file.delete() }
            else if (new == null) showStart(message)
            else show(new)
        }
    }

    private fun show(new: Open) {
        open = new
        val view = Reader(this, new, recents.position(new.key), ::askCopy) { reopen(new.uri) }
        reader = view
        setScreen(view)
        view.doc.requestFocus()
        if (intent.getBooleanExtra(WRITE, false)) view.edit() // A new document.
    }

    /** Opens the document again, with another version of its text. */
    private fun reopen(uri: Uri) {
        savePlace()
        intent = documentScreen(uri).putExtra(AGAIN, true)
        reader?.close()
        reader = null
        open = null
        load(uri, again = true)
    }

    private fun askCopy() {
        val current = open!!
        val (base, ending) = if (current.doc.plain) TextFile.split(current.name) else current.name.removeSuffix(".docx") to ".docx"
        pick(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(if (current.doc.plain) TEXT else DOCX).putExtra(Intent.EXTRA_TITLE, base + getString(R.string.copy_name) + ending), COPY)
    }

    private fun pick(intent: Intent, request: Int) = try {
        startActivityForResult(intent, request)
    } catch (e: android.content.ActivityNotFoundException) {
        Toast.makeText(this, R.string.no_picker, Toast.LENGTH_LONG).show()
    }

    // Start screen

    private fun showStart(message: Int? = null) {
        if (isDestroyed) return
        val screen = StartScreen(this, title = R.string.title, heading = R.string.recent, empty = R.string.empty, button = R.string.open_file)
        if (message != null) screen.showMessage(message)
        screen.button.setOnClickListener {
            choose(R.string.open_file, Triple(R.string.choose_file, R.string.choose_file_about) { pickFile() }, Triple(R.string.my_folder, R.string.my_folder_about) { startActivity(Intent(this, FolderActivity::class.java)) })
        }
        screen.second.setText(R.string.new_document)
        screen.second.visibility = View.VISIBLE
        screen.second.setOnClickListener {
            choose(R.string.new_document, Triple(R.string.new_word, R.string.new_word_about) { create(NEW_WORD) }, Triple(R.string.new_text, R.string.new_text_about) { create(NEW_TEXT) })
        }
        screen.clear.setOnClickListener {
            Ask(this, R.string.clear_title, getString(R.string.clear_text), yes = Ui.string.clear) {
                recents.clear()
                store.forgetAll()
                showRecents()
            }.show()
        }
        start = screen
        setScreen(screen)
        showRecents()
    }

    /** A card with a row for each way. A tap on a row is the answer. */
    private fun choose(title: Int, vararg rows: Triple<Int, Int, () -> Unit>) {
        val ask = Ask(this, title, "", yes = Ui.string.done) {}
        ask.yes.visibility = View.GONE
        val list = choiceList()
        for ((name, about, act) in rows) addChoice(list, getString(name), getString(about)) { ask.dismiss(); act() }
        ask.add(list)
        ask.show()
    }

    private fun pickFile() {
        // Some apps do not know the type of their Word files, so those with an unknown type are in the list too.
        pick(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(DOCX, "application/octet-stream", "text/*")), OPEN)
    }

    /** Asks for a place for the new file. The request says which kind it is, so the answer is clear also if Android closed the app meanwhile. */
    private fun create(request: Int) {
        val word = request == NEW_WORD
        pick(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType(if (word) DOCX else TEXT).putExtra(Intent.EXTRA_TITLE, getString(if (word) R.string.new_word_name else R.string.new_text_name)), request)
    }

    private fun showRecents() {
        val screen = start ?: return
        val drafts = store.drafts().map { it.uri }
        screen.show(recents.all().map { item ->
            val part = if (item.pages == 0) 0f else ((recents.page(item.key) + 1f) / item.pages).coerceIn(0f, 1f)
            val draft = item.uri in drafts
            val percent = getString(R.string.percent, Math.round(part * 100))
            Line(
                item.name, if (draft) getString(R.string.not_saved) else item.withSize(this, percent),
                recents.preview(item.key), false, part,
                open = { startActivity(documentScreen(item.uri)) },
                remove = {
                    if (!draft) remove(item.uri)
                    else Ask(this, R.string.throw_title, getString(R.string.throw_text), R.string.draft_no) { remove(item.uri) }.show()
                },
            )
        })
    }

    private fun remove(uri: Uri) {
        store.forget(uri)
        recents.remove(uri)
        showRecents()
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (request == OPEN) return startActivity(documentScreen(uri))
        if (request == NEW_WORD || request == NEW_TEXT) return disk.execute {
            val worked = store.create(uri, request == NEW_WORD)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (worked) startActivity(documentScreen(uri).putExtra(WRITE, true))
                else Ask(this, R.string.save_failed_title, getString(R.string.save_failed_text), R.string.copy_choose) { create(request) }.show()
            }
        }
        val reader = reader ?: return delete(uri).let { }
        reader.saveTo(uri) { worked ->
            if (worked) {
                Toast.makeText(this, Ui.string.saved, Toast.LENGTH_SHORT).show()
                reopen(uri) // From now on, you work in the copy.
            } else {
                delete(uri)
                Ask(this, R.string.save_failed_title, getString(R.string.save_failed_text), R.string.copy_choose) { askCopy() }.show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        showRecents()
        start?.showNewest()
    }

    override fun onPause() {
        super.onPause()
        reader?.pause()
        savePlace()
    }

    private fun savePlace() {
        val view = reader?.doc ?: return
        val key = open!!.key
        try {
            recents.setPreview(key, view.picture(resources.getDimensionPixelSize(Ui.dimen.picture_width), resources.getDimensionPixelSize(Ui.dimen.picture_height)))
        } catch (e: java.io.IOException) { // No space. The list shows an empty page.
        }
        recents.setPosition(key, view.position, view.end)
    }

    @Deprecated("The manifest turns off the new Back callback, so this runs on every version.")
    override fun onBackPressed() {
        if (reader?.back() != true) super.onBackPressed()
    }

    override fun onDestroy() {
        super.onDestroy()
        reader?.close()
    }

    private companion object {
        const val OPEN = 0
        const val COPY = 1
        const val NEW_WORD = 2
        const val NEW_TEXT = 3
        const val AGAIN = "again"
        const val WRITE = "write"
    }
}
