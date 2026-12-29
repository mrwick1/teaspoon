package dev.mrwick.documents

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import dev.mrwick.files.DOCX
import dev.mrwick.files.disk
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.setScreen
import java.util.ArrayDeque

/** All Word and text files in one folder of yours, and in the folders in it. The newest one is first. */
class FolderActivity : Activity() {
    private class Found(val name: String, val folder: String, val uri: Uri, val time: Long, val size: Long)

    private val settings by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }
    private var all = emptyList<Found>()
    private var shown = emptyList<Found>()
    private var run = 0
    private lateinit var query: EditText
    private lateinit var message: TextView

    private val rows = object : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(at: Int) = shown[at]
        override fun getItemId(at: Int) = at.toLong()

        override fun getView(at: Int, old: View?, parent: ViewGroup): View {
            val view = old ?: layoutInflater.inflate(R.layout.file, parent, false)
            val file = shown[at]
            view.findViewById<TextView>(R.id.file_name).text = file.name
            view.findViewById<TextView>(R.id.file_detail).text = listOfNotNull(
                file.folder.ifEmpty { null },
                if (file.time > 0) DateUtils.formatDateTime(this@FolderActivity, file.time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH) else null,
                if (file.size > 0) Formatter.formatShortFileSize(this@FolderActivity, file.size) else null,
            ).joinToString(" · ")
            return view
        }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        setScreen(layoutInflater.inflate(R.layout.folder, null))
        query = findViewById(R.id.filter)
        message = findViewById(R.id.folder_message)
        findViewById<ListView>(R.id.files).run {
            adapter = rows
            setOnItemClickListener { _, _, at, _ -> startActivity(documentScreen(shown[at].uri)) }
        }
        findViewById<View>(Ui.id.back).setOnClickListener { finish() }
        findViewById<View>(R.id.choose).setOnClickListener { choose() }
        query.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(text: Editable) = show()
            override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = Unit
        })
    }

    override fun onStart() {
        super.onStart()
        load() // You can have new files since the last time.
    }

    private fun choose() = try {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), 0)
    } catch (e: android.content.ActivityNotFoundException) {
        message.setText(R.string.no_picker)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val folder = data?.data ?: return
        val both = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        settings.getString("folder", null)?.let(Uri::parse)?.takeIf { it != folder }?.let {
            try { contentResolver.releasePersistableUriPermission(it, both) } catch (e: SecurityException) { } // It is gone already.
        }
        try {
            contentResolver.takePersistableUriPermission(folder, both)
        } catch (e: SecurityException) {
            return message.setText(R.string.folder_gone)
        }
        settings.edit().putString("folder", folder.toString()).apply()
        load()
    }

    private fun load() {
        val folder = settings.getString("folder", null)?.let(Uri::parse)
        findViewById<TextView>(Ui.id.title).setText(R.string.my_folder)
        query.visibility = if (folder == null) View.GONE else View.VISIBLE
        findViewById<TextView>(R.id.choose).setText(if (folder == null) R.string.choose_folder else R.string.other_folder)
        if (folder == null) {
            message.text = getString(R.string.folder_why) + if (Build.VERSION.SDK_INT >= 30) "\n\n" + getString(R.string.folder_download) else ""
            return
        }
        val id = ++run
        if (all.isEmpty()) message.setText(R.string.folder_reading)
        disk.execute {
            var name: String? = null
            val files = try {
                name = name(folder)
                search(folder) { id == run }
            } catch (e: Exception) { // The folder was moved or deleted, or its app is gone.
                null
            }
            runOnUiThread {
                if (id != run || isDestroyed) return@runOnUiThread
                if (name != null) findViewById<TextView>(Ui.id.title).text = name
                all = files.orEmpty()
                show()
                if (files == null) message.setText(R.string.folder_gone)
            }
        }
    }

    private fun name(folder: Uri): String? =
        contentResolver.query(DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder)), arrayOf(Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }

    private fun search(tree: Uri, wanted: () -> Boolean): List<Found> {
        val found = ArrayList<Found>()
        val folders = ArrayDeque<Pair<String, String>>()
        folders.add(DocumentsContract.getTreeDocumentId(tree) to "")
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_SIZE)
        var looked = 0
        while (folders.isNotEmpty() && looked++ < 2000 && wanted()) {
            val (id, path) = folders.poll()!!
            val rows = contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, id), columns, null, null, null) ?: if (path.isEmpty()) throw SecurityException() else continue
            rows.use {
                while (it.moveToNext()) {
                    val name = it.getString(1) ?: continue
                    val type = it.getString(2)
                    if (type == Document.MIME_TYPE_DIR) { if (!name.startsWith(".")) folders.add(it.getString(0) to if (path.isEmpty()) name else "$path/$name") }
                    // Word keeps a small file with "~$" while a document is open on a computer.
                    else if ((type == DOCX || name.endsWith(".docx", true) || TextFile.isText(name)) && !name.startsWith("~$")) {
                        found.add(Found(name, path, DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)), it.getLong(3), it.getLong(4)))
                    }
                }
            }
        }
        return found.sortedByDescending { it.time }
    }

    /** Shows the files with every word of the search in their name or folder. */
    private fun show() {
        val words = query.text.toString().trim().split(' ').filter(String::isNotEmpty)
        shown = all.filter { file -> words.all { it.let { word -> file.name.contains(word, true) || file.folder.contains(word, true) } } }
        rows.notifyDataSetChanged()
        message.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        message.setText(if (all.isEmpty()) R.string.folder_empty else R.string.folder_none)
    }
}
