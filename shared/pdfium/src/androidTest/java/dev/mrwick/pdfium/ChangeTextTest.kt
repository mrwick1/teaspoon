package dev.mrwick.pdfium

import android.graphics.Color
import android.graphics.RectF
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.math.abs
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Changing text that is in a PDF. */
@RunWith(AndroidJUnit4::class)
class ChangeTextTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    /** A page of 300 by 400 for each of [contents]. The fonts are /F1, Helvetica, and /F2, Times Bold. Pages with the same content share it. */
    private fun pdf(vararg contents: String, page: String = ""): File {
        val streams = contents.distinct()
        val file = File(folder, "text.pdf")
        file.writeText(
            "%PDF-1.7\n1 0 obj <</Type/Catalog/Pages 2 0 R>> endobj\n" +
                "2 0 obj <</Type/Pages/Kids[${contents.indices.joinToString(" ") { "${20 + it} 0 R" }}]/Count ${contents.size}>> endobj\n" +
                "3 0 obj <</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>> endobj\n" +
                "4 0 obj <</Type/Font/Subtype/Type1/BaseFont/Times-Bold/Encoding/WinAnsiEncoding>> endobj\n" +
                contents.withIndex().joinToString("") { (i, it) ->
                    "${20 + i} 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 300 400]$page/Resources<</Font<</F1 3 0 R/F2 4 0 R>>>>/Contents ${10 + streams.indexOf(it)} 0 R>> endobj\n"
                } + streams.withIndex().joinToString("") { (i, it) -> "${10 + i} 0 obj <</Length ${it.length}>> stream\n$it\nendstream endobj\n" } +
                "trailer <</Root 1 0 R>>\n"
        )
        return file
    }

    private fun open(file: File) = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd()).also { assertFalse(Pdfium.isError(it)) }

    private fun ChangedPage.line(text: String) = lines.find { it.text == text } ?: throw AssertionError("$text is not in ${lines.map { it.text }}")

    private fun ChangedPage.done(old: String, new: String) = change(line(old), new).let { it as? Changed.Done ?: throw AssertionError("$old: $it") }

    /** Changes a line of page [index], and gives the page after that to [check]. */
    private fun change(doc: Long, old: String, new: String, index: Int = 0, check: (ChangedPage, ChangedPage) -> Unit) = ChangedPage(doc, index, folder, emptyList()).use { before ->
        val done = before.done(old, new)
        assertNull(new, done.look)
        ChangedPage(doc, index, folder, done.edits).use { check(before, it) }
    }

    private fun same(a: RectF, b: RectF) = listOf(a.left - b.left, a.top - b.top, a.right - b.right, a.bottom - b.bottom).all { abs(it) < 0.1 }

    @Test
    fun changesOnlyOneLineForEachOperator() {
        val lines = listOf("The first line", "The second one", "And the third", "The fourth is here", "Then the end")
        val doc = open(pdf("BT /F1 12 Tf 14 TL 20 300 Td (The first line) Tj T* [(The s) 20 (econd one)] TJ (And the third) ' 2 1 (The fourth is here) \" (Then the end) ' ET"))
        for (line in lines) change(doc, line, line.replace("e ", "e very ").replace("d ", "d big ")) { before, after ->
            for (other in lines - line) assertTrue(other, same(before.line(other).box, after.line(other).box))
            val old = before.line(line)
            val new = after.line(line.replace("e ", "e very ").replace("d ", "d big "))
            assertEquals(line, old.box.left, new.box.left, 0.1f)
            assertTrue(line, new.box.right > old.box.right + 5)
        }
        Pdfium.close(doc)
    }

    @Test
    fun worksOnEveryKindOfPage() {
        for (page in listOf("/Rotate 90", "/Rotate 180", "/Rotate 270", "/CropBox[10 100 280 390]")) {
            val doc = open(pdf("BT /F1 12 Tf 60 300 Td (Total: 25.00) Tj 0 -40 Td (Other) Tj ET", page = page))
            change(doc, "Total: 25.00", "Total: 125.00") { before, after ->
                assertTrue(page, same(before.line("Other").box, after.line("Other").box))
                after.line("Total: 125.00")
            }
            Pdfium.close(doc)
        }
    }

    /** Text after it in the same line moves, also in another font or a little higher. */
    @Test
    fun movesTheRestOfTheLine() {
        val doc = open(pdf("BT /F1 12 Tf 20 300 Td (Pay ) Tj /F2 12 Tf (now) Tj /F1 12 Tf ( or later) Tj /F1 7 Tf 5 Ts (2) Tj ET BT /F1 12 Tf 230 300 Td (Next) Tj ET"))
        change(doc, "Pay now or later2", "Pay only now or later2") { before, after ->
            val old = before.line("Pay now or later2").box
            val new = after.line("Pay only now or later2").box
            assertTrue("$old $new", new.right - old.right in 20f..30f)
            assertTrue(same(before.line("Next").box, after.line("Next").box))
        }
        Pdfium.close(doc)
    }

    @Test
    fun aLongLineGetsNarrowAndWideAgain() {
        val doc = open(pdf("BT /F1 12 Tf 14 TL 20 300 Td (This is a paragraph with some words) Tj T* (that has three lines and all of) Tj T* (them are about this long) Tj ET 250 0 1 400 re f"))
        ChangedPage(doc, 0, folder, emptyList()).use { first ->
            val old = "This is a paragraph with some words"
            val edits = first.done(old, "$old in").edits
            assertTrue("${edits[0].squeeze}", edits[0].squeeze in 0.88f..0.99f)
            ChangedPage(doc, 0, folder, edits).use { second ->
                assertTrue(second.line("$old in").box.right < 250)
                assertEquals(Changed.TooLong, second.change(second.line("$old in"), "$old and many more than that"))
                val again = second.done("$old in", old).edits
                assertEquals(1f, again[0].squeeze, 0.001f)
                ChangedPage(doc, 0, folder, again).use { assertTrue(same(first.line(old).box, it.line(old).box)) }
            }
        }
        Pdfium.close(doc)
    }

    @Test
    fun aColumnOfNumbersStaysOnTheRight() {
        val doc = open(pdf("BT /F1 12 Tf 1 0 0 1 200 300 Tm (1.50) Tj 1 0 0 1 193.33 280 Tm (12.50) Tj 1 0 0 1 186.66 260 Tm (100.00) Tj ET"))
        change(doc, "1.50", "1000.50") { before, after -> assertEquals(before.line("1.50").box.right, after.line("1000.50").box.right, 0.1f) }
        Pdfium.close(doc)
    }

    /** The phone writes the line if the font of the PDF does not have the letters. */
    @Test
    fun saysHowToWriteNewLetters() {
        val doc = open(pdf("1 0 0 rg BT /F2 20 Tf 40 300 Td (Hello) Tj 0 -40 Td (Other) Tj ET"))
        ChangedPage(doc, 0, folder, emptyList()).use { page ->
            val done = page.done("Hello", "Привет")
            val look = done.look!!
            assertTrue(look.serif && look.bold && !look.italic && !look.mono)
            assertEquals(listOf(20f, 100f, 40f), listOf(look.size, look.baseline, look.left))
            assertEquals(Color.RED, look.color)
            ChangedPage(doc, 0, folder, done.edits).use { after -> assertEquals(listOf("Other"), after.lines.map { it.text }) }
        }
        Pdfium.close(doc)
    }

    /** Hidden text is under a scan. Dots are a place to write on. */
    @Test
    fun leavesOutWhatYouCannotChange() {
        val doc = open(pdf("BT /F1 12 Tf 20 300 Td (. . . . .) Tj 0 -20 Td 3 Tr (hidden) Tj 0 -20 Td 0 Tr (seen) Tj ET"))
        ChangedPage(doc, 0, folder, emptyList()).use { page -> assertEquals(listOf("seen"), page.lines.map { it.text }) }
        Pdfium.close(doc)
    }

    /** Two pages can have the same content in the file. Only one of them changes. */
    @Test
    fun changesOnePageOfAWholeFile() {
        val text = "BT /F1 12 Tf 20 300 Td (Shared text) Tj ET"
        val doc = open(pdf(text, "BT /F1 12 Tf 20 300 Td (Alone) Tj ET", text))
        val edits = ChangedPage(doc, 2, folder, emptyList()).use { it.done("Shared text", "New text").edits }
        val alone = ChangedPage(doc, 1, folder, emptyList()).use { it.done("Alone", "Together").edits }
        val whole = File(folder, "whole.pdf")
        val new = File(folder, "new.pdf")
        ParcelFileDescriptor.open(whole, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use { assertTrue(Pdfium.saveUnlocked(doc, it.fd)) }
        changeText(whole, new, mapOf(2 to edits, 1 to alone))
        val after = open(new)
        assertEquals(6, Pdfium.pageSizes(after).size)
        assertEquals(listOf("Shared text", "Together", "New text"), (0..2).map { (Pdfium.text(after, it)!![0] as String).trim() })
        listOf(doc, after).forEach(Pdfium::close)
    }

    /**
     * Turns one word around in every PDF of a folder on the phone. It runs only if you name the folder, as with `CorpusTest`
     * of the PDF app: `am instrument -e corpus /data/local/tmp/corpus ...`. The log tag is "corpus". `-e part 1/4` takes a part.
     * With `-e word Hello` it writes that in place of the longest word.
     */
    @Test
    fun changesEveryFile() {
        val arguments = InstrumentationRegistry.getArguments()
        val corpus = arguments.getString("corpus")
        assumeTrue(corpus != null)
        val (part, of) = (arguments.getString("part") ?: "0/1").split('/').map(String::toInt)
        File(corpus!!, "list.txt").readLines().filterIndexed { i, _ -> i % of == part }.forEach {
            Log.i("corpus", "start\t$it")
            val start = System.nanoTime()
            val result = try { change(File(corpus, it)) } catch (e: Exception) { "error $e ${e.stackTrace.first()}" }
            Log.i("corpus", "done\t$it\t${(System.nanoTime() - start) / 1_000_000}\t$result")
        }
    }

    private fun change(file: File): String {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd())
        if (Pdfium.isError(doc)) return "cannot open"
        try {
            for (index in 0 until min(5, Pdfium.pageSizes(doc).size / 2)) {
                if (Pdfium.pieces(doc, index) == null) continue
                ChangedPage(doc, index, folder, emptyList()).use { page ->
                    if (page.lines.isEmpty()) return "no lines"
                    val line = page.lines[page.lines.size / 2]
                    val word = line.text.split(' ').maxBy { it.length }
                    val new = line.text.replaceFirst(word, InstrumentationRegistry.getArguments().getString("word") ?: word.reversed())
                    val what = when (val changed = page.change(line, new)) {
                        is Changed.Done -> if (changed.look == null) "good" else "other font"
                        Changed.TooLong -> "too long"
                        Changed.Failed -> "failed"
                    }
                    return "$what\t${page.lines.size}\t${line.text}"
                }
            }
            return "no text"
        } finally {
            Pdfium.close(doc)
        }
    }
}
