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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FormTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    private fun open(file: File): Long {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd())
        assertFalse(Pdfium.isError(doc))
        return doc
    }

    /** Two pages of 300 by 400. Both have a box for the same name. */
    private fun form(words: String = ""): Long {
        val drawn = "/AP<</N<</Yes 20 0 R/Off 21 0 R>>>>/AS/Off"
        val fields = listOf(
            "/FT/Tx/T(name)/TU(Your full name)/Rect[20 360 220 380]/P 3 0 R",
            "/FT/Tx/Ff 4096/T(address)/Rect[20 280 220 340]/P 3 0 R",
            "/FT/Btn/T(agree)/Rect[20 240 36 256]/P 3 0 R$drawn",
            "/FT/Ch/Ff 131072/T(Color)/Opt[(Red)(Green)(Blue)]/Rect[20 200 120 220]/P 3 0 R",
            "/FT/Ch/Ff 2097152/T(list)/Opt[(One)(Two)(Three)]/Rect[20 120 120 180]/P 3 0 R",
            "/FT/Tx/Ff 1/T(fixed)/V(No change)/Rect[20 80 120 100]/P 3 0 R",
            "/Parent 17 0 R/Rect[150 240 166 256]/P 3 0 R${drawn.replace("Yes", "A")}",
            "/Parent 17 0 R/Rect[180 240 196 256]/P 3 0 R${drawn.replace("Yes", "B")}",
        )
        val objects = ArrayList<Pair<Int, String>>()
        val look = "/DA(/Helv 0 Tf 0 g)"
        objects += 1 to "<</Type/Catalog/Pages 2 0 R/AcroForm<</DR<</Font<</Helv 5 0 R>>>>$look/XFA[(form)22 0 R]/Fields[6 0 R 7 0 R 8 0 R 9 0 R 10 0 R 11 0 R 17 0 R]>>>>"
        objects += 2 to "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>"
        objects += 3 to "<</Type/Page/Parent 2 0 R/Resources<</Font<</Helv 5 0 R>>>>/Contents 18 0 R/MediaBox[0 0 300 400]/Annots[6 0 R 7 0 R 8 0 R 9 0 R 10 0 R 11 0 R 12 0 R 13 0 R 19 0 R]>>"
        objects += 4 to "<</Type/Page/Parent 2 0 R/MediaBox[0 0 300 400]>>"
        objects += 5 to "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>"
        fields.forEachIndexed { i, it -> objects += 6 + i to "<</Type/Annot/Subtype/Widget/F 4$look$it>>" }
        objects += 17 to "<</FT/Btn/Ff 49152/T(size)/Kids[12 0 R 13 0 R]>>"
        objects += 19 to "<</Type/Annot/Subtype/Link/Rect[20 20 60 40]/A<</S/URI/URI(https://example.org)>>>>"
        fun picture(content: String) = "<</Type/XObject/Subtype/Form/BBox[0 0 16 16]/Length ${content.length}>> stream\n$content\nendstream"
        objects += 20 to picture("1 0 0 rg 0 0 16 16 re f")
        objects += 21 to picture("0 0 1 rg 0 0 16 16 re f")
        objects += 22 to picture("x")
        objects += 18 to "<</Length ${words.length}>> stream\n$words\nendstream"
        val file = File(folder, "form.pdf")
        file.writeText("%PDF-1.7\n" + objects.joinToString("") { (n, it) -> "$n 0 obj $it endobj\n" } + "trailer <</Root 1 0 R>>\n")
        return open(file)
    }

    private fun answers(doc: Long, name: String = "Ada Lovelace"): List<Answer> {
        val fields = Pdfium.fields(doc, 0)
        return listOf(
            fields[0].write(0, name), fields[1].write(0, "1 Long Road\nLondon"), fields[2].tick(0, true),
            fields[3].choose(0, setOf(1)), fields[4].choose(0, setOf(0, 2)), fields[6].tick(0, true),
        )
    }

    private fun assertFilled(doc: Long, name: String = "Ada Lovelace") {
        val fields = Pdfium.fields(doc, 0)
        assertEquals(name, fields[0].value)
        assertEquals("1 Long Road\nLondon", fields[1].value)
        assertEquals(listOf(false, false, true, false, false, false, true), fields.map { it.on })
        assertEquals(listOf("Green"), fields[3].options.filter { it.on }.map { it.text })
        assertEquals(listOf("One", "Three"), fields[4].options.filter { it.on }.map { it.text })
        assertLooksFilled(doc)
    }

    /** The boxes with an x are red if they are ticked, and blue if not. */
    private fun picture(doc: Long): Bitmap {
        val picture = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        assertTrue(Pdfium.render(doc, 0, picture, 0, 0, 600, 800))
        return picture
    }

    private fun ink(picture: Bitmap, left: Int, top: Int, right: Int, bottom: Int): Int {
        var count = 0
        for (y in top until bottom) for (x in left until right) if (Color.red(picture.getPixel(x, y)) < 128) count++
        return count
    }

    private fun assertLooksFilled(doc: Long) {
        val picture = picture(doc)
        assertEquals(Color.RED, picture.getPixel(56, 304))
        assertEquals(Color.RED, picture.getPixel(376, 304))
        assertTrue("name", ink(picture, 40, 40, 440, 80) > 100)
        assertTrue("address", ink(picture, 40, 120, 440, 240) > 100)
        assertTrue("color", ink(picture, 40, 360, 200, 400) > 50)
    }

    private fun save(doc: Long, base: Int, vararg pages: Int): Long {
        val out = File(folder, "out.pdf")
        ParcelFileDescriptor.open(out, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
            assertTrue(Pdfium.save(it.fd, base, longArrayOf(doc), IntArray(pages.size), pages, IntArray(pages.size)))
        }
        return open(out)
    }

    @Test
    fun findsTheBoxes() {
        val doc = form()
        val fields = Pdfium.fields(doc, 0)
        val kinds = listOf(Field.Kind.TEXT, Field.Kind.TEXT, Field.Kind.TICK, Field.Kind.CHOICE, Field.Kind.LIST, Field.Kind.ONE_OF, Field.Kind.ONE_OF)
        assertEquals("not the fixed one", kinds, fields.map { it.kind })
        assertEquals(listOf("Your full name", "address", "agree", "Color", "list", "size", "size"), fields.map { it.label })
        assertEquals(listOf(false, true), fields.take(2).map { it.manyLines })
        assertTrue(fields[4].many)
        assertEquals(20 / 300f, fields[0].box.left, 0.001f)
        assertEquals(20 / 400f, fields[0].box.top, 0.001f)
        assertEquals(emptyList<Field>(), Pdfium.fields(doc, 1))
        Pdfium.close(doc)
    }

    /** "fixed" and the others have no words near them, so they show their name. */
    @Test
    fun takesTheNameFromThePaper() {
        val words = "BT/Helv 10 Tf 1 0 0 1 60 244 Tm(I agree)Tj 1 0 0 1 172 244 Tm(S)Tj 1 0 0 1 200 244 Tm(Large)Tj 1 0 0 1 20 343 Tm(Home address)Tj ET"
        val doc = form(words)
        val labels = Pdfium.fields(doc, 0).map { it.label }
        assertEquals(listOf("Your full name", "Home address", "I agree", "Color", "list", "size", "Large"), labels)
        Pdfium.close(doc)
    }

    @Test
    fun fillsAndForgets() {
        val doc = form()
        val answers = answers(doc)
        assertTrue(Pdfium.fill(doc, answers))
        assertFilled(doc)
        Pdfium.forget(doc)
        assertFilled(doc)
        // The other one of two, and a box without its tick.
        val fields = Pdfium.fields(doc, 0)
        assertTrue(Pdfium.fill(doc, answers + fields[6].tick(0, true) + fields[5].tick(0, true) + fields[2].tick(0, false) + fields[0].write(0, "")))
        val changed = Pdfium.fields(doc, 0)
        assertEquals(listOf(false, true, false), listOf(changed[2].on, changed[5].on, changed[6].on))
        assertEquals("", changed[0].value)
        assertTrue(Pdfium.fill(doc, emptyList()))
        assertEquals(listOf("", ""), Pdfium.fields(doc, 0).take(2).map { it.value })
        assertEquals(0, ink(picture(doc), 40, 40, 440, 80))
        Pdfium.close(doc)
    }

    @Test
    fun savesTheAnswers() {
        val doc = form()
        assertTrue(Pdfium.fill(doc, answers(doc)))
        val out = save(doc, 0, 1, 0).also(Pdfium::close).let { save(doc, 0, 0, 1) }
        assertFilled(out)
        val text = File(folder, "out.pdf").readText(Charsets.ISO_8859_1)
        assertFalse("the copy in the other format", "/XFA" in text)
        assertTrue("/XF_" in text)
        assertTrue("the link", "example.org" in text)
        listOf(doc, out).forEach(Pdfium::close)
    }

    /** With a page less, the new PDF is no form, but you still see the answers. */
    @Test
    fun showsTheAnswersWithoutTheForm() {
        val doc = form()
        assertTrue(Pdfium.fill(doc, answers(doc)))
        val out = save(doc, -1, 0)
        assertLooksFilled(out)
        listOf(doc, out).forEach(Pdfium::close)
    }

    @Test
    fun writesInOtherLanguages() {
        for (name in listOf("Grüße €", "Señor Çelik", "3 – 4 ½ “x”")) {
            assertTrue(name, canWrite(name))
            val doc = form()
            Pdfium.fill(doc, listOf(Pdfium.fields(doc, 0)[0].write(0, name)))
            assertEquals(name, Pdfium.fields(doc, 0)[0].value)
            File(folder, "text-${name.length}-$name.png").outputStream().use { picture(doc).compress(Bitmap.CompressFormat.PNG, 100, it) }
            assertTrue(name, ink(picture(doc), 40, 40, 440, 80) > 50)
            Pdfium.close(doc)
        }
        for (name in listOf("Łódź", "Привет", "你好", "नमस्ते", "മലയാളം", "مرحبا", "שלום", "😀")) assertFalse(name, canWrite(name))
    }

    @Test
    fun clearsABox() {
        val doc = form()
        val field = Pdfium.fields(doc, 0)[0]
        Pdfium.fill(doc, listOf(field.write(0, "Ada"), field.clear(0)))
        val out = save(doc, 0, 0, 1)
        for (it in listOf(doc, out)) {
            assertEquals("", Pdfium.fields(it, 0)[0].value)
            assertEquals(0, ink(picture(it), 40, 40, 440, 80))
            Pdfium.close(it)
        }
    }
}
