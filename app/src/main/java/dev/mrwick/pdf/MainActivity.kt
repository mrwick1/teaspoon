package dev.mrwick.pdf

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ListView
import android.widget.Toast
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private var doc = 0L // Only the worker thread touches this.

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uri = intent.data
        if (uri != null) return show(uri)
        val button = Button(this)
        button.setText(R.string.open_pdf)
        button.setOnClickListener {
            startActivityForResult(
                Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/pdf"), 0
            )
        }
        val root = FrameLayout(this)
        root.fitsSystemWindows = true
        root.addView(button, FrameLayout.LayoutParams(-2, -2, android.view.Gravity.CENTER))
        setContentView(root)
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        data?.data?.let(::show)
    }

    private fun show(uri: Uri) = worker.execute {
        val opened = try {
            contentResolver.openFileDescriptor(uri, "r")?.let { Pdfium.open(it.detachFd()) } ?: 0L
        } catch (e: Exception) { // The app that owns the file can throw anything.
            0L
        }
        if (Pdfium.isError(opened)) {
            runOnUiThread { Toast.makeText(this, R.string.cannot_open, Toast.LENGTH_LONG).show() }
            return@execute
        }
        if (doc != 0L) Pdfium.close(doc)
        doc = opened
        val sizes = Pdfium.pageSizes(opened)
        runOnUiThread {
            val list = ListView(this)
            list.fitsSystemWindows = true
            list.adapter = Pages(sizes)
            setContentView(list)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.execute { if (doc != 0L) Pdfium.close(doc) }
        worker.shutdown()
    }

    private inner class Pages(val sizes: FloatArray) : BaseAdapter() {
        override fun getCount() = sizes.size / 2
        override fun getItem(index: Int) = index
        override fun getItemId(index: Int) = index.toLong()

        override fun getView(index: Int, old: View?, parent: ViewGroup): View {
            val view = old as ImageView? ?: ImageView(this@MainActivity)
            val width = parent.width - parent.paddingLeft - parent.paddingRight
            val height = (width * sizes[index * 2 + 1] / sizes[index * 2]).roundToInt().coerceAtLeast(1)
            view.layoutParams = AbsListView.LayoutParams(width, height)
            view.setImageBitmap(null)
            view.contentDescription = getString(R.string.page, index + 1, count)
            view.tag = index
            worker.execute {
                if (view.tag != index) return@execute // Scrolled away before its turn.
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                Pdfium.render(doc, index, bitmap)
                runOnUiThread {
                    if (view.tag == index) view.setImageBitmap(bitmap)
                    reportFullyDrawn() // Android logs the time to the first page once.
                }
            }
            return view
        }
    }
}
