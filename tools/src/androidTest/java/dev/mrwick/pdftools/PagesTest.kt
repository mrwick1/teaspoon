package dev.mrwick.pdftools

import android.graphics.RectF
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mrwick.files.sortKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PagesTest {
    private val pages = Pages().apply { add(0, 4) }
    private val order get() = pages.all.map { it.id }

    @Test
    fun movesPagesTogether() {
        assertEquals(listOf(1, 2, 0, 3), pages.moved(setOf(0), 2).map { it.id })
        assertEquals(listOf(1, 0, 3, 2), pages.moved(setOf(0, 3), 1).map { it.id })
        assertEquals(listOf(1, 2, 3, 0), pages.moved(setOf(0), 9).map { it.id })
    }

    @Test
    fun sortsFilesAsAPersonDoes() {
        assertEquals(listOf("Page 2.jpg", "page 10.jpg", "Scan.pdf"), listOf("page 10.jpg", "Scan.pdf", "Page 2.jpg").sortedBy(::sortKey))
    }

    @Test
    fun undoGoesBackOneStepAtATime() {
        pages.toggle(1)
        pages.turnSelected()
        pages.deleteSelected()
        pages.change(pages.moved(setOf(3), 0))
        pages.change(pages.all) // You put it back where it was. That is not a step.
        assertEquals(listOf(3, 0, 2), order)
        pages.undo()
        assertEquals(listOf(0, 2, 3), order)
        pages.undo()
        assertEquals(1, pages.all[1].turns)
        pages.undo()
        assertEquals(0, pages.all[1].turns)
        assertFalse(pages.canUndo)
    }

    @Test
    fun undoKeepsAFileThatYouAdded() {
        pages.toggle(0)
        pages.deleteSelected()
        pages.add(1, 2)
        pages.undo()
        assertEquals(listOf(0, 1, 2, 3, 4, 5), order)
    }

    @Test
    fun savesTheSelectedPagesInTheOrderOnTheScreen() {
        assertEquals(4, pages.toSave.size)
        pages.change(pages.moved(setOf(3), 0))
        pages.toggle(1)
        pages.toggle(3)
        assertEquals(listOf(3, 1), pages.toSave.map { it.id })
    }

    @Test
    fun joinsTheWordsOfALine() {
        val words = listOf(RectF(10f, 10f, 40f, 22f), RectF(43f, 11f, 80f, 22f), RectF(10f, 20f, 30f, 32f), RectF(200f, 20f, 230f, 32f))
        // The two lines meet at 21, and the word in the other column stays on its own.
        assertEquals(listOf(RectF(10f, 10f, 80f, 21f), RectF(10f, 21f, 30f, 32f), RectF(200f, 20f, 230f, 32f)), joined(words))
    }
}
