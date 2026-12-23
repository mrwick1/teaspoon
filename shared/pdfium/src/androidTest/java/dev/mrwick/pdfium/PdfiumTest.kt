package dev.mrwick.pdfium

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfiumTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "test.pdf")

    private fun open(password: String? = null) =
        Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd(), password?.toByteArray())

    @Test
    fun drawsPageInTheRightColours() {
        val pdf = PdfDocument()
        for (i in 1..2) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(200, 100, i).create())
            if (i == 2) page.canvas.drawRect(0f, 0f, 100f, 100f, Paint().apply { color = Color.RED })
            pdf.finishPage(page)
        }
        file.outputStream().use(pdf::writeTo)

        val doc = open()
        assertFalse(Pdfium.isError(doc))
        assertArrayEquals(floatArrayOf(200f, 100f, 200f, 100f), Pdfium.pageSizes(doc), 0f)
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        assertTrue(Pdfium.render(doc, 1, bitmap, 0, 0, 200, 100))
        assertEquals(Color.RED, bitmap.getPixel(50, 50))
        assertEquals(Color.WHITE, bitmap.getPixel(150, 50))
        // Zoomed in twice, with the screen over the middle of the page.
        assertTrue(Pdfium.render(doc, 1, bitmap, -100, -50, 400, 200))
        assertEquals(Color.RED, bitmap.getPixel(98, 50))
        assertEquals(Color.WHITE, bitmap.getPixel(102, 50))
        Pdfium.close(doc)
    }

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
    fun findsTextAndItsPlace() {
        write("Tea and more tea", "")
        val doc = open()
        val boxes = Pdfium.find(doc, 0, "tea")!!
        assertEquals(10, boxes.size)
        assertEquals(listOf(0f, 1f), listOf(boxes[0], boxes[5]))
        assertEquals(0.1f, boxes[1], 0.02f) // 40 of 400.
        assertTrue(boxes[2] in 0.4f..0.45f && boxes[4] in 0.49f..0.55f) // The baseline is at 100 of 200.
        assertTrue(boxes[6] > boxes[3])
        assertEquals(0, Pdfium.find(doc, 0, "coffee")!!.size)
        assertNull(Pdfium.find(doc, 1, "tea"))
        Pdfium.close(doc)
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

    @Test
    fun opensALockedPdfOnlyWithThePassword() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets // locked.pdf, password "spoon".
        file.outputStream().use { assets.open("locked.pdf").copyTo(it) }
        assertEquals(Pdfium.LOCKED, open())
        assertEquals(Pdfium.LOCKED, open("fork"))
        val doc = open("spoon")
        assertFalse(Pdfium.isError(doc))
        repeat(2) { assertEquals(5, Pdfium.find(doc, 0, "secret")!!.size) }

        val copy = File(file.parentFile, "unlocked.pdf")
        ParcelFileDescriptor.open(copy, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
            assertTrue(Pdfium.saveUnlocked(doc, it.fd))
        }
        Pdfium.close(doc)
        copy.renameTo(file)
        val unlocked = open()
        assertFalse(Pdfium.isError(unlocked))
        assertEquals(5, Pdfium.find(unlocked, 0, "secret")!!.size)
        Pdfium.close(unlocked)
    }

    @Test
    fun drawsTheFieldsOfAForm() {
        file.writeText(
            """
            %PDF-1.7
            1 0 obj <</Type/Catalog/Pages 2 0 R/AcroForm<</Fields[4 0 R]>>>> endobj
            2 0 obj <</Type/Pages/Kids[3 0 R]/Count 1>> endobj
            3 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 200 100]/Annots[4 0 R]>> endobj
            4 0 obj <</Type/Annot/Subtype/Widget/FT/Tx/T(name)/V(Tea)/F 4/P 3 0 R/Rect[0 0 100 100]/AP<</N 5 0 R>>>> endobj
            5 0 obj <</Type/XObject/Subtype/Form/BBox[0 0 100 100]/Length 25>> stream
            1 0 0 rg 0 0 100 100 re f
            endstream endobj
            trailer <</Root 1 0 R>>
            """.trimIndent()
        )
        val doc = open()
        val bitmap = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
        assertTrue(Pdfium.render(doc, 0, bitmap, 0, 0, 200, 100))
        assertEquals(Color.RED, bitmap.getPixel(50, 50))
        assertEquals(Color.WHITE, bitmap.getPixel(150, 50))
        Pdfium.close(doc)
    }

    @Test
    fun rejectsAFileThatIsNotAPdf() {
        file.writeText("hello")
        assertTrue(Pdfium.isError(open()))
    }
}
