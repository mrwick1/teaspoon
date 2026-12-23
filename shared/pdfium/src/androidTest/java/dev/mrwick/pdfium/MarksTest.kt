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
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Things that [Pdfium.save] draws on top of a page. */
@RunWith(AndroidJUnit4::class)
class MarksTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    private fun open(file: File): Long {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd())
        assertFalse(Pdfium.isError(doc))
        return doc
    }

    /** One page with [page] in its dictionary. Its content leaves a strange state behind, as careless files do. */
    private fun page(page: String): Long {
        val content = "0 1 0 rg 0 0 5 5 re f 3 0 0 3 40 40 cm 0.5 0 0 0.5 0 0 cm 10 Tr"
        val file = File(folder, "page.pdf")
        file.writeText(
            "%PDF-1.7\n1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n2 0 obj <</Type/Pages/Kids[3 0 R]/Count 1>> endobj\n" +
                "3 0 obj <</Type/Page/Parent 2 0 R$page/Contents 4 0 R>> endobj\n" +
                "4 0 obj <</Length ${content.length}>> stream\n$content\nendstream endobj\ntrailer <</Root 1 0 R>>\n"
        )
        return open(file)
    }

    /** A red box from 20 to 40 across and 10 to 30 down, and a word. */
    private fun marks(width: Int, height: Int, word: String = "teaspoon"): Long {
        val file = File(folder, "marks.pdf")
        val pdf = PdfDocument()
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(width, height, 1).create())
        val paint = Paint().apply { color = Color.RED }
        page.canvas.drawRect(20f, 10f, 40f, 30f, paint)
        paint.color = Color.BLACK
        paint.textSize = 12f
        page.canvas.drawText(word, 20f, 60f, paint)
        pdf.finishPage(page)
        file.outputStream().use(pdf::writeTo)
        pdf.close()
        return open(file)
    }

    private fun save(page: Long, marks: Long, base: Int, turns: Int = 0): Long {
        val out = File(folder, "out.pdf")
        ParcelFileDescriptor.open(out, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
            assertTrue(Pdfium.save(it.fd, base, longArrayOf(page), intArrayOf(0), intArrayOf(0), intArrayOf(turns), marks, intArrayOf(0)))
        }
        return open(out)
    }

    /** Where the red is: left, top, right and bottom in points. */
    private fun red(doc: Long): List<Int> {
        val (width, height) = Pdfium.pageSizes(doc).map { it.toInt() }
        val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        assertTrue(Pdfium.render(doc, 0, picture, 0, 0, width, height))
        var box = listOf(width, height, 0, 0)
        for (y in 0 until height) for (x in 0 until width) if (picture.getPixel(x, y) == Color.RED) {
            box = listOf(minOf(box[0], x), minOf(box[1], y), maxOf(box[2], x + 1), maxOf(box[3], y + 1))
        }
        return box
    }

    /** PDFium can round an edge to the next pixel. */
    private fun assertRed(what: String, box: List<Int>, doc: Long) {
        val red = red(doc)
        assertTrue("$what $red", box.zip(red).all { (a, b) -> abs(a - b) <= 1 })
    }

    @Test
    fun goesToTheSamePlaceOnEveryKindOfPage() {
        val kinds = listOf(
            "/MediaBox[0 0 300 200]", "/MediaBox[-50 70 250 270]", "/MediaBox[0 0 900 900]/CropBox[100 100 400 300]",
            "/MediaBox[0 0 200 300]/Rotate 90", "/MediaBox[0 0 300 200]/Rotate 180", "/MediaBox[0 0 900 900]/CropBox[50 60 250 360]/Rotate 270",
        )
        for (kind in kinds) for (base in listOf(0, -1)) {
            val page = page(kind)
            val marks = marks(300, 200)
            val out = save(page, marks, base)
            assertEquals("$kind $base", listOf(300f, 200f), Pdfium.pageSizes(out).asList())
            assertRed("$kind $base", listOf(20, 10, 40, 30), out)
            val found = Pdfium.find(out, 0, "teaspoon")!!
            // On a turned page, PDFium gives a box for each letter.
            val boxes = found.asList().chunked(5)
            assertTrue("$kind $base $boxes", boxes.first()[1] in 0.05f..0.08f && boxes.all { it[4] in 0.28f..0.33f })
            listOf(page, marks, out).forEach(Pdfium::close)
        }
    }

    @Test
    fun turnsWithThePage() {
        val page = page("/MediaBox[0 0 300 200]")
        val marks = marks(300, 200)
        val out = save(page, marks, 0, turns = 1)
        assertEquals(listOf(200f, 300f), Pdfium.pageSizes(out).asList())
        assertRed("turned", listOf(170, 20, 190, 40), out)
        listOf(page, marks, out).forEach(Pdfium::close)
    }

    /** The font of the phone goes into the PDF, but only the letters that you use. */
    @Test
    fun keepsTheTextAndStaysSmall() {
        for (word in listOf("Привет", "你好", "Grüße €")) {
            val page = page("/MediaBox[0 0 300 200]")
            val marks = marks(300, 200, word)
            val out = save(page, marks, 0)
            assertEquals(word, 5, Pdfium.find(out, 0, word)!!.size)
            val size = File(folder, "out.pdf").length()
            assertTrue("$word $size", size < 40_000)
            listOf(page, marks, out).forEach(Pdfium::close)
        }
    }
}
