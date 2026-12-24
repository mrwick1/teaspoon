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

    /** One gray dot, drawn as a picture in the square from 0 to 1. */
    private val dot = "BI /W 1 /H 1 /CS /G /BPC 8 ID x EI"

    @Test
    fun findsPicturesOnATurnedPageAndInGroups() {
        val content = "q 100 0 0 50 120 220 cm $dot Q /Group Do"
        // The group moves its content by 50, 50. You see only a part of the picture in it.
        val group = "q 0 0 60 60 re W n 200 0 0 200 20 20 cm $dot Q"
        file.writeText(
            """
            %PDF-1.4
            1 0 obj <</Type /Catalog /Pages 2 0 R>> endobj
            2 0 obj <</Type /Pages /Count 1 /Kids [3 0 R]>> endobj
            3 0 obj <</Type /Page /Parent 2 0 R /MediaBox [0 0 400 400] /CropBox [20 20 220 420] /Rotate 90
            /Contents 4 0 R /Resources <</XObject <</Group 5 0 R>>>>>> endobj
            4 0 obj <</Length ${content.length}>> stream
            """.trimIndent() + "\n$content\nendstream endobj\n" +
                "5 0 obj <</Type /XObject /Subtype /Form /BBox [0 0 400 400] /Matrix [1 0 0 1 50 50] /Length ${group.length}>> stream\n" +
                "$group\nendstream endobj\ntrailer <</Root 1 0 R>>\n"
        )
        val doc = open()
        assertFalse(Pdfium.isError(doc))
        assertArrayEquals(floatArrayOf(380f, 200f), Pdfium.pageSizes(doc), 0f) // The crop cannot be larger than the page.
        val x = 380f
        val y = 200f
        // A quarter turn to the right: up on the paper is right on the screen, and right on the paper is down.
        val wanted = floatArrayOf(200 / x, 100 / y, 250 / x, 200 / y, 50 / x, 50 / y, 90 / x, 90 / y)
        assertArrayEquals(wanted, Pdfium.pictureBoxes(doc, 0), 0.001f)
        Pdfium.close(doc)
    }
}
