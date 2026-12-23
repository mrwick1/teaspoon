package dev.mrwick.pdf

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView

/** Shows the start screen, or a document if the intent has one. */
class MainActivity : Activity() {
    private var pages: PagesView? = null
    private var key = "" // The fingerprint of the document in [pages].
    private val positions by lazy { getSharedPreferences("positions", MODE_PRIVATE) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uri = intent.data ?: return showStart()
        val spinner = ProgressBar(this)
        spinner.visibility = View.INVISIBLE
        spinner.postDelayed({ spinner.visibility = View.VISIBLE }, 300) // No flash on a fast open.
        setScreen(spinner, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        Pdfium.thread.execute { load(uri) }
    }

    private fun load(uri: Uri) {
        var key = ""
        val doc = try {
            contentResolver.openFileDescriptor(uri, "r")?.let {
                val file = seekable(it, cacheDir)
                key = fingerprint(file)
                Pdfium.open(file.detachFd())
            } ?: 0L
        } catch (e: Exception) { // The app that owns the file can throw anything.
            0L
        }
        if (Pdfium.isError(doc)) return runOnUiThread { showStart(R.string.cannot_open) }
        val sizes = Pdfium.pageSizes(doc)
        val start = positions.getFloat(key, 0f)
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread Pdfium.thread.execute { Pdfium.close(doc) }
            val view = PagesView(this, doc, sizes, start)
            pages = view
            this.key = key
            setScreen(view, FrameLayout.LayoutParams(-1, -1))
            view.requestFocus()
        }
    }

    private fun showStart(message: Int? = null) {
        val column = LinearLayout(this)
        column.orientation = LinearLayout.VERTICAL
        column.gravity = Gravity.CENTER
        val space = (24 * resources.displayMetrics.density).toInt()
        column.setPadding(space, space, space, space)
        if (message != null) {
            val text = TextView(this)
            text.setText(message)
            text.textSize = 16f
            text.gravity = Gravity.CENTER
            text.setPadding(0, 0, 0, space)
            column.addView(text)
        }
        val button = Button(this)
        button.setText(R.string.open_pdf)
        button.setOnClickListener {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf"), 0
            )
        }
        column.addView(button, LinearLayout.LayoutParams(-2, -2))
        setScreen(column, FrameLayout.LayoutParams(-1, -1))
    }

    private fun setScreen(view: View, params: FrameLayout.LayoutParams) {
        val root = FrameLayout(this)
        root.fitsSystemWindows = true
        root.addView(view, params)
        setContentView(root)
    }

    /** A document gets its own screen, so Back returns to the start screen. */
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.data ?: return
        startActivity(Intent(this, javaClass).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    override fun onPause() {
        super.onPause()
        pages?.let { positions.edit().putFloat(key, it.position).apply() }
    }

    override fun onDestroy() {
        super.onDestroy()
        pages?.close()
    }
}
