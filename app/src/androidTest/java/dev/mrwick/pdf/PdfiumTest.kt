package dev.mrwick.pdf

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PdfiumTest {
    private val file = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "test.pdf")

    private fun open() = Pdfium.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())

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

    @Test
    fun rejectsAFileThatIsNotAPdf() {
        file.writeText("hello")
        assertTrue(Pdfium.isError(open()))
    }
}
