package dev.mrwick.pdf

import dev.mrwick.pdfium.Answer
import dev.mrwick.pdfium.TextEdit
import dev.mrwick.ui.GridDrag

/**
 * One page of the new PDF: page [index] of the file [source], with [turns] quarter turns to the right. [marks] are the things
 * you put on it. [answers] are what you filled in on the whole form [source]. All its pages have the same ones, because a
 * box can show up on more than one page. [edits] are the changes of the text that is in the file.
 */
data class Page(
    val id: Int, val source: Int, val index: Int, val turns: Int = 0, val marks: List<Mark> = emptyList(), val answers: List<Answer> = emptyList(),
    val edits: List<TextEdit> = emptyList(),
) {
    /** True if something on the page is blacked out. */
    val hides get() = marks.any { (it.thing as? Highlight)?.style == Highlight.HIDES }
}

/** The pages of the new PDF in order, the selected ones, and each state before. */
class Pages {
    var all = listOf<Page>()
        private set
    var selected = setOf<Int>()
        private set
    private val before = ArrayDeque<List<Page>>()
    private var nextId = 0

    /** How many times you can undo. */
    val steps get() = before.size
    val canUndo get() = steps > 0

    /** The pages to save: the selected ones, or all if none is selected. */
    val toSave get() = if (selected.isEmpty()) all else all.filter { it.id in selected }

    fun add(source: Int, count: Int) {
        val new = List(count) { Page(nextId++, source, it) }
        // Undo must not remove a file that you added, so older states get the pages too.
        before.indices.forEach { before[it] += new }
        all += new
    }

    /** Goes back to a state from before the activity ended. */
    fun restore(old: List<Page>, chosen: Set<Int>) {
        all = old
        selected = chosen
        nextId = (old.maxOfOrNull { it.id } ?: -1) + 1
    }

    fun toggle(id: Int) {
        selected = if (id in selected) selected - id else selected + id
    }

    fun selectAll() {
        selected = all.mapTo(HashSet()) { it.id }
    }

    fun unselect() {
        selected = emptySet()
    }

    fun turnSelected() = change(all.map { if (it.id in selected) it.copy(turns = (it.turns + 1) % 4) else it })

    fun deleteSelected() {
        change(all.filter { it.id !in selected })
        unselect()
    }

    /** The order after you move the pages [ids] together to the place [to]. */
    fun moved(ids: Set<Int>, to: Int) = inOrder(GridDrag.moved(all.map { it.id }, ids, to))

    /** The pages in the order of [ids]. */
    fun inOrder(ids: List<Int>): List<Page> {
        val known = all.associateBy { it.id }
        return ids.mapNotNull(known::get)
    }

    fun change(new: List<Page>) {
        if (new == all) return
        before.addLast(all)
        all = new
    }

    fun undo() {
        all = before.removeLastOrNull() ?: return
        selected = selected.intersect(all.mapTo(HashSet()) { it.id })
    }
}
