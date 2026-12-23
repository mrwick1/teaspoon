package dev.mrwick.pdf

import android.os.Handler
import android.os.Looper
import dev.mrwick.pdfium.Pdfium
import java.util.TreeMap

/** Searches the pages of [doc] one by one, so pages can still be drawn between two steps. */
class Finder(private val doc: Long, private val pageCount: Int, private val changed: () -> Unit) {
    /** The boxes that [Pdfium.find] returned, for each page that has a match. */
    val found = TreeMap<Int, FloatArray>()

    /** The selected match: its page, and its number on that page. */
    var page = -1
        private set
    var match = 0
        private set

    var total = 0
        private set
    var running = false
        private set

    /** False if no page had any text. The document is probably a scan. */
    var sawText = false
        private set

    private val main = Handler(Looper.getMainLooper())
    private var run = 0 // A new search or a stop makes the old steps end.

    /** The place of the selected match among all matches so far, from 1. */
    val place get() = found.headMap(page).values.sumOf(::matches) + match + 1

    fun start(query: String, from: Int) {
        stop()
        running = query.isNotBlank()
        if (running) step(run, query, from, 0)
        changed()
    }

    fun stop() {
        run++
        found.clear()
        page = -1
        match = 0
        total = 0
        running = false
        sawText = false
    }

    private fun step(id: Int, query: String, from: Int, done: Int) {
        val index = (from + done) % pageCount
        Pdfium.thread.execute {
            val boxes = Pdfium.find(doc, index, query)
            main.post {
                if (id != run) return@post
                if (boxes != null) sawText = true
                if (boxes != null && boxes.isNotEmpty()) {
                    found[index] = boxes
                    total += matches(boxes)
                    if (page < 0) page = index
                }
                running = done + 1 < pageCount
                if (running) step(id, query, from, done + 1)
                changed()
            }
        }
    }

    /** Selects the next match, or the one before. Goes around at the ends. */
    fun move(forward: Boolean) {
        if (page < 0) return
        match += if (forward) 1 else -1
        if (match !in 0 until matches(found.getValue(page))) {
            page = if (forward) found.higherKey(page) ?: found.firstKey() else found.lowerKey(page) ?: found.lastKey()
            match = if (forward) 0 else matches(found.getValue(page)) - 1
        }
        changed()
    }

    private fun matches(boxes: FloatArray) = boxes[boxes.size - 5].toInt() + 1
}
