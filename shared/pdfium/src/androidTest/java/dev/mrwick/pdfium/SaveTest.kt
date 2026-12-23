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
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SaveTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    private val out = File(folder, "out.pdf")
    private val docs = ArrayList<Long>()

    @After
    fun close() = docs.forEach(Pdfium::close)

    private fun open(file: File, password: String? = null): Long {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd(), password?.toByteArray())
        assertFalse(Pdfium.isError(doc))
        docs += doc
        return doc
    }

    /**
     * Pages with one word each, in two groups. The size, the font and the turn of a page come from the top of the
     * page tree, or from its group if [grouped]. Real files do this, and it breaks a careless move. Page 1 links
     * to the last page, and so does a bookmark.
     */
    private fun write(name: String, words: List<String>, turn: Int = 0, font: String = "", grouped: Boolean = false): Long {
        val last = 10 + (words.size - 1) * 2
        val objects = StringBuilder("%PDF-1.7\n1 0 obj <</Type/Catalog/Pages 2 0 R/Outlines 8 0 R>> endobj\n")
        val (left, right) = words.indices.partition { it < words.size / 2 }
        val inherited = "/MediaBox[0 0 200 100]/Resources<</Font<</F 5 0 R>>>>" + if (turn == 0) "" else "/Rotate $turn"
        val (top, group) = if (grouped) "" to inherited else inherited to ""
        objects.append("2 0 obj <</Type/Pages/Kids[3 0 R 4 0 R]/Count ${words.size}$top>> endobj\n")
        for ((number, half) in listOf(3 to left, 4 to right)) {
            objects.append("$number 0 obj <</Type/Pages/Parent 2 0 R/Count ${half.size}$group/Kids[${half.joinToString(" ") { "${10 + it * 2} 0 R" }}]>> endobj\n")
        }
        objects.append("5 0 obj <</Type/Font/Subtype/Type1/BaseFont/Helvetica/Extra 6 0 R>> endobj\n")
        objects.append("6 0 obj <</Length ${font.length}>> stream\n$font\nendstream endobj\n")
        objects.append("7 0 obj <</Title(Chapter)/Parent 8 0 R/Dest[$last 0 R/Fit]>> endobj\n")
        objects.append("8 0 obj <</Type/Outlines/First 7 0 R/Last 7 0 R/Count 1>> endobj\n")
        words.forEachIndexed { i, word ->
            val text = "BT /F 20 Tf 20 40 Td ($word) Tj ET"
            val link = if (i == 0) "/Annots[<</Type/Annot/Subtype/Link/Rect[0 0 9 9]/Dest[$last 0 R/Fit]>>]" else ""
            objects.append("${10 + i * 2} 0 obj <</Type/Page/Word($word)/Parent ${if (i in left) 3 else 4} 0 R/Contents ${11 + i * 2} 0 R$link>> endobj\n")
            objects.append("${11 + i * 2} 0 obj <</Length ${text.length}>> stream\n$text\nendstream endobj\n")
        }
        objects.append("trailer <</Root 1 0 R>>\n")
        val file = File(folder, name)
        file.writeText(objects.toString())
        return open(file)
    }

    /** Each page is a document, a page and a number of turns. */
    private fun save(from: List<Long>, base: Int, vararg pages: Triple<Int, Int, Int>): Long {
        ParcelFileDescriptor.open(out, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
            assertTrue(
                Pdfium.save(
                    it.fd, base, from.toLongArray(), IntArray(pages.size) { i -> pages[i].first },
                    IntArray(pages.size) { i -> pages[i].second }, IntArray(pages.size) { i -> pages[i].third }
                )
            )
        }
        return open(out)
    }

    private fun words(doc: Long, words: List<String>) = List(Pdfium.pageSizes(doc).size / 2) { page ->
        words.filter { Pdfium.find(doc, page, it)?.isNotEmpty() == true }.joinToString()
    }

    private val tea = listOf("green", "black", "white", "mint")
    private val cups = listOf("mug", "glass")

    @Test
    fun movesAllPagesOfOneFile() {
        for (grouped in listOf(false, true)) {
            val doc = write("tea.pdf", tea, grouped = grouped)
            val new = save(listOf(doc), 0, Triple(0, 3, 0), Triple(0, 0, 1), Triple(0, 2, 0), Triple(0, 1, 2))
            assertEquals(listOf("mint", "green", "white", "black"), words(new, tea))
            assertEquals(listOf(200f, 100f, 100f, 200f, 200f, 100f, 200f, 100f), Pdfium.pageSizes(new).toList())
            val bytes = out.readText(Charsets.ISO_8859_1)
            assertEquals(!grouped, "Chapter" in bytes)
        }
    }

    @Test
    fun keepsTheBookmarksOfAFileWithGroupsIfNoPageMoves() {
        save(listOf(write("tea.pdf", tea, grouped = true)), 0, *Array(4) { Triple(0, it, 1) })
        assertTrue("Chapter" in out.readText(Charsets.ISO_8859_1))
    }

    @Test
    fun aCopiedPageDoesNotTakeTheTurnOfAnotherFile() {
        for (grouped in listOf(false, true)) {
            val from = listOf(write("turned.pdf", cups, turn = 90, grouped = grouped), write("tea.pdf", tea))
            val new = save(from, 0, Triple(0, 0, 0), Triple(0, 1, 0), *Array(4) { Triple(1, it, 0) })
            assertEquals(listOf(100f, 200f, 100f, 200f, 200f, 100f), Pdfium.pageSizes(new).take(6))
        }
    }

    @Test
    fun combinesFiles() {
        for (base in -1..1) {
            val from = listOf(write("tea.pdf", tea), write("cups.pdf", cups))
            val new = save(from, base, Triple(1, 1, 0), Triple(0, 0, 0), Triple(0, 1, 0), Triple(1, 0, 0), Triple(0, 3, 0), Triple(0, 2, 0))
            assertEquals(listOf("glass", "green", "black", "mug", "mint", "white"), words(new, tea + cups))
            assertEquals(12, Pdfium.pageSizes(new).count { it == 200f || it == 100f })
        }
    }

    @Test
    fun aTurnAddsToTheTurnOfTheFile() {
        val from = listOf(write("turned.pdf", tea, turn = 90))
        for (base in listOf(-1, 0)) {
            val all = Array(4) { Triple(0, it, it) }
            assertEquals(listOf(100f, 200f, 200f, 100f, 100f, 200f, 200f, 100f), Pdfium.pageSizes(save(from, base, *all)).toList())
        }
    }

    /** A person who deletes a page before they share a file must not share the page. */
    @Test
    fun aDeletedPageIsNotInTheFile() {
        val doc = write("tea.pdf", tea)
        val new = save(listOf(doc), -1, Triple(0, 0, 0), Triple(0, 2, 0))
        assertEquals(listOf("green", "white"), words(new, tea))
        val bytes = out.readText(Charsets.ISO_8859_1)
        assertTrue("(green)" in bytes) // The word is plain in this file, so the next lines prove something.
        assertFalse("(black)" in bytes)
        assertFalse("(mint)" in bytes) // Page 1 links to it.
    }

    @Test
    fun pagesShareOneCopyOfAFont() {
        val doc = write("font.pdf", List(10) { "tea" }, font = String(CharArray(50_000) { Random.nextInt(33, 39).toChar() }))
        save(listOf(doc), -1, *Array(9) { Triple(0, 9 - it, 0) })
        assertTrue("${out.length()}", out.length() in 15_000..40_000)
    }

    @Test
    fun aLockedFileLosesItsPassword() {
        val file = File(folder, "locked.pdf") // The password is "spoon".
        file.outputStream().use { InstrumentationRegistry.getInstrumentation().context.assets.open("locked.pdf").copyTo(it) }
        val from = listOf(open(file, "spoon"), write("cups.pdf", cups))
        for (base in -1..1) {
            val new = save(from, base, Triple(1, 0, 0), Triple(0, 0, 0), Triple(1, 1, 0))
            assertEquals(listOf("mug", "secret", "glass"), words(new, cups + "secret"))
        }
    }

    @Test
    fun aFormStaysInItsFile() {
        val file = File(folder, "form.pdf")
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
        val from = listOf(open(file), write("cups.pdf", cups))
        for (base in 0..1) { // As the base, and copied into another file.
            val new = save(from, base, Triple(1, 0, 0), Triple(0, 0, 0), Triple(1, 1, 0))
            val picture = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888)
            assertTrue(Pdfium.render(new, 1, picture, 0, 0, 200, 100))
            assertEquals("base $base", Color.RED, picture.getPixel(50, 50))
            if (base == 0) assertTrue("AcroForm" in out.readText(Charsets.ISO_8859_1))
        }
    }
}
