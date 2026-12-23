package dev.mrwick.pdf

import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Pdfium
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The text of a page, for search and for a screen reader. */
@RunWith(AndroidJUnit4::class)
class TextTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "test.pdf")

    private fun open() = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd())

    /** Each page gets its own line of text, or none. */
    private fun write(vararg pages: String) {
        val pdf = PdfDocument()
        pages.forEachIndexed { i, text ->
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(400, 200, i + 1).create())
            if (text.isNotEmpty()) page.canvas.drawText(text, 40f, 100f, Paint().apply { textSize = 20f })
            pdf.finishPage(page)
        }
        file.outputStream().use(pdf::writeTo)
    }

    @Test
    fun givesTheTextOfAPageInParagraphs() {
        val lines = listOf(
            100 to "The history of tea", 140 to "Tea came to the west in", 160 to "ships. It was expensive.", 200 to "Then came coffee."
        )
        val pdf = PdfDocument()
        for (i in 1..2) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(400, 400, i).create())
            if (i == 1) for ((y, line) in lines) {
                page.canvas.drawText(line, 40f, y.toFloat(), Paint().apply { textSize = if (y == 100) 24f else 16f })
            }
            pdf.finishPage(page)
        }
        file.outputStream().use(pdf::writeTo)
        val doc = open()
        val found = paragraphs(Pdfium.text(doc, 0))
        assertEquals(
            listOf("The history of tea", "Tea came to the west in ships. It was expensive.", "Then came coffee."), found.map { it.text }
        )
        assertEquals(0.1f, found[1].left, 0.02f) // 40 of 400.
        assertTrue(found[1].top in 0.29f..0.33f && found[1].bottom in 0.4f..0.43f) // Baselines at 140 and 160 of 400.
        assertNull(Pdfium.text(doc, 1))
        Pdfium.close(doc)
    }

    @Test
    fun aWordThatIsCutAtTheEndOfALineStaysOneWord() {
        val lines = arrayOf<Any>("A tea\nspoon is \nsmall. \n", floatArrayOf(.1f, .1f, .9f, .12f, .1f, .13f, .9f, .15f, .1f, .16f, .3f, .18f))
        assertEquals(listOf("A teaspoon is small."), paragraphs(lines).map { it.text })
    }

    @Test
    fun finderStartsAtThePageYouReadAndGoesAround() {
        write("tea", "cup", "tea tea", "")
        val doc = open()
        val done = CountDownLatch(1)
        lateinit var finder: Finder
        val main = InstrumentationRegistry.getInstrumentation()
        main.runOnMainSync {
            finder = Finder(doc, 4) { if (!finder.running) done.countDown() }
            finder.start("tea", 1)
        }
        assertTrue(done.await(10, TimeUnit.SECONDS))
        main.runOnMainSync {
            val places = List(4) { Triple(finder.page, finder.place, finder.total).also { finder.move(true) } }
            assertEquals(listOf(Triple(2, 2, 3), Triple(2, 3, 3), Triple(0, 1, 3), Triple(2, 2, 3)), places)
            finder.move(false)
            finder.move(false)
            assertEquals(0 to 1, finder.page to finder.place)
            finder.stop()
        }
        Pdfium.close(doc)
    }
}
