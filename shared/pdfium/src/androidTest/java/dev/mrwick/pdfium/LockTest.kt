package dev.mrwick.pdfium

import android.graphics.Bitmap
import android.graphics.Color
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.concurrent.FutureTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LockTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    private val open = File(folder, "open.pdf")
    private val locked = File(folder, "locked.pdf")

    private fun <T> engine(work: () -> T): T = FutureTask(work).also(Pdfium.thread::execute).get()

    /** Saves [from] with PDFium, because [lock] reads only such files. */
    private fun save(from: File, to: File, password: String? = null) = use(from, password) { doc ->
        val count = Pdfium.pageSizes(doc).size / 2
        ParcelFileDescriptor.open(to, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
            assertTrue(Pdfium.save(it.fd, 0, longArrayOf(doc), IntArray(count), IntArray(count) { it }, IntArray(count)))
        }
    }

    private fun open(file: File, password: String?) = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd(), password?.toByteArray())

    private fun <T> use(file: File, password: String?, work: (Long) -> T): T = engine {
        val doc = open(file, password)
        assertFalse("error $doc", Pdfium.isError(doc))
        try {
            work(doc)
        } finally {
            Pdfium.close(doc)
        }
    }

    /** A page with a word, and a box with [value], which is a string as in a PDF. The [title] is the one of a bookmark. */
    private fun write(value: String, title: String) {
        val content = "BT /F 20 Tf 100 100 Td (teapot) Tj ET 1 0 0 rg 0 0 50 50 re f"
        val raw = File(folder, "raw.pdf")
        raw.writeText(
            """%PDF-1.4
1 0 obj <</Type/Catalog/Pages 2 0 R/Outlines 3 0 R/AcroForm<</Fields[6 0 R]/DA(/F 0 Tf)/DR<</Font<</F 5 0 R>>>>>>>> endobj
2 0 obj <</Type/Pages/MediaBox[0 0 200 200]/Count 1/Kids[7 0 R]>> endobj
3 0 obj <</Type/Outlines/First 4 0 R/Last 4 0 R/Count 1>> endobj
4 0 obj <</Title $title/Parent 3 0 R/Dest[7 0 R/Fit]>> endobj
5 0 obj <</Type/Font/Subtype/Type1/BaseFont/Helvetica>> endobj
6 0 obj <</Type/Annot/Subtype/Widget/FT/Tx/T(name)/V $value/Rect[10 170 90 190]/DA(/F 12 Tf)/P 7 0 R>> endobj
7 0 obj <</Type/Page/Parent 2 0 R/Contents 8 0 R/Annots[6 0 R]/Resources<</Font<</F 5 0 R>>>>>> endobj
8 0 obj <</Length ${content.length}>> stream
$content
endstream endobj
trailer <</Root 1 0 R>>
""", Charsets.ISO_8859_1
        )
        save(raw, open)
    }

    private fun draw(file: File, password: String?) = use(file, password) { doc ->
        val picture = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        assertTrue(Pdfium.render(doc, 0, picture, 0, 0, 200, 200))
        IntArray(40_000).also { picture.getPixels(it, 0, 200, 0, 0, 200, 200) }.toList()
    }

    @Test
    fun opensOnlyWithThePassword() {
        write("(Mint)", "(Chapter)")
        for (password in listOf("a", "tea pot", "Grüße 茶 🍵", "x".repeat(127))) {
            lock(open, locked, password)
            assertEquals(Pdfium.LOCKED, engine { open(locked, null) })
            assertEquals(Pdfium.LOCKED, engine { open(locked, "b") })
            assertEquals(draw(open, null), draw(locked, password))
            use(locked, password) { doc -> assertTrue(Pdfium.find(doc, 0, "teapot")!!.isNotEmpty()) }
        }
    }

    @Test
    fun nothingIsReadableInTheFile() {
        write("(Mint)", "(Chapter)")
        assertTrue(listOf("Mint", "Chapter").all { it in open.readText(Charsets.ISO_8859_1) })
        lock(open, locked, "tea pot")
        val text = locked.readText(Charsets.ISO_8859_1)
        assertFalse(listOf("Mint", "Chapter", "teapot", "tea pot", "(").any { it in text.substringAfter("obj").replace(Regex("stream.*?endstream", RegexOption.DOT_MATCHES_ALL), "") })
        lock(open, File(folder, "again.pdf"), "tea pot")
        assertFalse(locked.readBytes().contentEquals(File(folder, "again.pdf").readBytes())) // Two locked copies tell nothing about each other.
    }

    /** Opens the locked file, saves it with no password, and reads the box. */
    private fun roundTrip(): String {
        lock(open, locked, "p")
        val back = File(folder, "back.pdf")
        save(locked, back, "p")
        return use(back, null) { Pdfium.fields(it, 0).single().value }
    }

    @Test
    fun keepsEveryKindOfString() {
        for ((written, value) in listOf(
            "(a\\(b\\)c \\\\ (d))" to "a(b)c \\ (d)", "(\\101\\1012 x)" to "AA2 x", "<4D696E74>" to "Mint", "<4D696E7>" to "Minp", "()" to "",
            "<FEFF83364F60>" to "茶你", "(0123456789abcdef)" to "0123456789abcdef",
        )) {
            write(written, "(>> \\) endobj << stream)")
            assertEquals(written, value, roundTrip())
        }
    }

    @Test
    fun theLockIsOffAfterANormalSave() {
        write("(Mint)", "(Chapter)")
        assertEquals("Mint", roundTrip())
        val back = File(folder, "back.pdf")
        val clean = File(folder, "clean.pdf")
        assertTrue("/Standard" in back.readText(Charsets.ISO_8859_1)) // If not, forgetPassword is not needed any more.
        forgetPassword(back, clean)
        val text = clean.readText(Charsets.ISO_8859_1)
        assertFalse("/Standard" in text || "/Encrypt" in text)
        assertTrue("<43686170746572>" in text) // Chapter
        assertEquals("Mint", use(clean, null) { Pdfium.fields(it, 0).single().value })
    }

    @Test
    fun aSignatureStaysReadable() {
        write("(Mint)", "(Chapter)")
        // PDFium does not keep an object that nothing uses, so put it in the bookmark.
        write("(Mint)", "(Chapter)/Extra<</Type/Sig/ByteRange[0 1 2 3]/Contents<ABCD1234>/Reason(because)>>")
        lock(open, locked, "p")
        val text = locked.readText(Charsets.ISO_8859_1)
        assertTrue(Regex("/Contents *(<ABCD1234>|\\(\\xAB\\xCD\\x124\\))").containsMatchIn(text))
        assertFalse("because" in text)
    }
}
