package dev.mrwick.documents

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TextTest {
    private val made = ArrayList<File>()
    private val cp1252 = Charset.forName("windows-1252")

    @After fun clean() = made.forEach(File::delete)

    private fun file(bytes: ByteArray) = File.createTempFile("text", ".txt").also { it.writeBytes(bytes); made += it }

    private fun open(bytes: ByteArray, name: String = "a.txt") = Doc.open(file(bytes), name).let { it to it.body() }

    private fun save(doc: Doc, body: Body) = File.createTempFile("save", ".txt").also { made += it; doc.write(body.copy(), it) }.readBytes()

    private fun text(body: Body, par: Par) = Para.read(par.bytes, par.from, par.to, body.w).text.toString()

    private fun lines(body: Body) = body.pars.map { text(body, it) }.toList()

    /** Types [new] at the place [at] of line number [line], as the screen does it. A negative place is the end. */
    private fun type(body: Body, line: Int, new: String, at: Int = -1, remove: Int = 0) {
        val par = body.pars.elementAt(line)
        val para = Para.read(par.bytes, par.from, par.to, body.w)
        para.change(if (at < 0) para.text.length else at, remove, new)
        body.edit(listOf(par), listOf(body.new(para, par.box)))
    }

    private fun cut(body: Body, line: Int, at: Int) {
        val par = body.pars.elementAt(line)
        val (a, b) = Para.read(par.bytes, par.from, par.to, body.w).split(at)
        body.edit(listOf(par), listOf(body.new(a, par.box), body.new(b, par.box)))
    }

    private fun join(body: Body, line: Int) {
        val par = body.pars.elementAt(line)
        val before = body.before(par)!!
        val first = Para.read(before.bytes, before.from, before.to, body.w)
        body.edit(listOf(before, par), listOf(body.new(first.join(Para.read(par.bytes, par.from, par.to, body.w)), par.box)))
    }

    private fun bytes(text: String, kind: String) = when (kind) {
        "utf8" -> text.toByteArray()
        "utf8 bom" -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray()
        "utf16 le" -> byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE)
        "utf16 be" -> byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE)
        else -> text.toByteArray(cp1252)
    }

    private val kinds = listOf("utf8", "utf8 bom", "utf16 le", "utf16 be", "cp1252")

    @Test fun openAndSaveWithoutAChangeGivesTheSameFile() {
        for (kind in kinds) for (end in listOf("\n", "\r\n", "\r")) for (last in listOf("", end)) {
            val original = bytes("one café$end  two\t€ $end$end\t$end   x$last", kind)
            val (doc, body) = open(original)
            assertArrayEquals("$kind ${end.length} ${last.length}", original, save(doc, body))
        }
    }

    @Test fun oneLineIsOneParagraph() {
        val (_, body) = open("a\r\nb\nc\rd\n".toByteArray())
        assertEquals(listOf("a", "b", "c", "d", ""), lines(body)) // The empty one is where the next line goes.
    }

    @Test fun aChangeInAMixedFileChangesOnlyThatLine() {
        val (doc, body) = open("first\r\nsecond\nthird\rfourth".toByteArray())
        type(body, 1, "!")
        assertEquals("first\r\nsecond!\nthird\rfourth", String(save(doc, body)))
        type(body, 3, "?", at = 0)
        assertEquals("first\r\nsecond!\nthird\r?fourth", String(save(doc, body)))
    }

    @Test fun anEditKeepsTheEncoding() {
        for (kind in kinds) {
            val (doc, body) = open(bytes("café\r\nbar\r\n", kind))
            type(body, 1, "é")
            assertArrayEquals(kind, bytes("café\r\nbaré\r\n", kind), save(doc, body))
        }
    }

    @Test fun undoGivesBackTheSameFile() {
        val original = "a\r\nb\nc".toByteArray()
        val (doc, body) = open(original)
        type(body, 0, "x")
        cut(body, 1, 0)
        body.undo()
        body.undo()
        assertArrayEquals(original, save(doc, body))
    }

    @Test fun aNewLineGetsTheEndThatTheFileUsesMost() {
        var (doc, body) = open("ab\r\ncd".toByteArray())
        cut(body, 1, 1)
        assertEquals("ab\r\nc\r\nd", String(save(doc, body)))
        open("ab".toByteArray()).let { doc = it.first; body = it.second }
        cut(body, 0, 1)
        assertEquals("a\nb", String(save(doc, body)))
        open("a\r\nb\r\nc\nde".toByteArray()).let { doc = it.first; body = it.second }
        cut(body, 3, 1)
        assertEquals("a\r\nb\r\nc\nd\r\ne", String(save(doc, body)))
        open("a\nb\nc\r\nd\n".toByteArray()).let { doc = it.first; body = it.second }
        cut(body, 4, 0) // At the end.
        assertEquals("a\nb\nc\r\nd\n\n", String(save(doc, body)))
    }

    @Test fun theLastLineHasNoEndUnlessTheFileHadOne() {
        var (doc, body) = open("a\nb".toByteArray())
        join(body, 1)
        assertEquals("ab", String(save(doc, body)))
        open("a\nb\n".toByteArray()).let { doc = it.first; body = it.second }
        join(body, 2)
        assertEquals("a\nb", String(save(doc, body)))
    }

    @Test fun controlCharactersOpenAndSurvive() {
        val original = "a\u000Cb\nplain\u001Bx\r\nok\n\u0001".toByteArray()
        val (doc, body) = open(original)
        assertEquals(listOf(true, true, false, true), body.pars.map { it.locked }.toList())
        assertTrue("\u000C" !in lines(body)[0]) // Something else shows in its place.
        assertArrayEquals(original, save(doc, body))
        type(body, 2, "!")
        assertEquals("a\u000Cb\nplain\u001Bx\r\nok!\n\u0001", String(save(doc, body)))
    }

    @Test fun otherLettersThatXmlCannotHoldAlsoSurvive() {
        val original = "a\uFFFEb\nc\uFFFCd\ne\uFFFFf".toByteArray()
        val (doc, body) = open(original)
        assertEquals(listOf(true, true, true), body.pars.map { it.locked }.toList())
        assertArrayEquals(original, save(doc, body))
    }

    @Test fun spacesAndTabsSurviveAnEdit() {
        val original = "  lead\t\ttab   many   \n\n   \n\t".toByteArray()
        val (doc, body) = open(original)
        assertArrayEquals(original, save(doc, body))
        type(body, 0, "!")
        type(body, 2, "x")
        type(body, 3, "\t")
        assertEquals("  lead\t\ttab   many   !\n\n   x\n\t\t", String(save(doc, body)))
        assertEquals(listOf("  lead\t\ttab   many   !", "", "   x", "\t\t"), lines(body))
    }

    @Test fun lettersThatMeanSomethingInXmlStayLetters() {
        val original = "a < b && c > \"d\" 'e'\n".toByteArray()
        val (doc, body) = open(original)
        type(body, 0, "<&>")
        assertEquals("a < b && c > \"d\" 'e'<&>\n", String(save(doc, body)))
    }

    @Test fun anEmptyFileOpensAndTakesText() {
        val (doc, body) = open(ByteArray(0))
        assertEquals(listOf(""), lines(body))
        assertArrayEquals(ByteArray(0), save(doc, body))
        type(body, 0, "hi")
        assertEquals("hi", String(save(doc, body)))
    }

    @Test fun aLetterThatWindows1252LacksMakesTheWholeFileUtf8() {
        val (doc, body) = open("café\n".toByteArray(cp1252))
        type(body, 0, "€") // This one exists in windows-1252.
        assertArrayEquals("café€\n".toByteArray(cp1252), save(doc, body))
        type(body, 0, "日")
        assertArrayEquals("café€日\n".toByteArray(), save(doc, body))
    }

    @Test fun windows1252TextThatLooksLikeUtf8IsNotMixedUp() {
        val (doc, body) = open("caf\u00E9".toByteArray(cp1252))
        type(body, 0, "Ã©", at = 0, remove = 4)
        assertEquals("Ã©", lines(body)[0])
        assertArrayEquals("Ã©".toByteArray(), save(doc, body)) // The two bytes in windows-1252 would read as one letter.
    }

    @Test fun aByteThatWindows1252LacksStillOpens() {
        val original = byteArrayOf(0x61, 0x81.toByte(), 0x62, 0x0A)
        val (doc, body) = open(original)
        assertArrayEquals(original, save(doc, body))
        type(body, 0, "é")
        assertArrayEquals(byteArrayOf(0x61, 0x81.toByte(), 0x62, 0xE9.toByte(), 0x0A), save(doc, body))
    }

    @Test fun aFileWithNulBytesIsNotText() {
        assertThrows(BadFile::class.java) { Doc.open(file(byteArrayOf(1, 2, 0, 3)), "a.txt") }
        // Unless it is UTF-16: there, every ASCII letter has a NUL.
        val (doc, body) = open(bytes("hi\nthere", "utf16 le"))
        assertEquals(listOf("hi", "there"), lines(body))
        assertArrayEquals(bytes("hi\nthere", "utf16 le"), save(doc, body))
    }

    @Test fun aBigFileIsNotRead() {
        val big = File.createTempFile("big", ".txt").also { made += it }
        RandomAccessFile(big, "rw").use { it.setLength(TextFile.LIMIT + 1L) }
        assertThrows(OutOfMemoryError::class.java) { Doc.open(big, "big.txt") }
    }

    @Test fun theContentDecidesWhatKindOfFileItIs() {
        val word = sample("<w:p><w:r><w:t>Hi</w:t></w:r></w:p>", File.createTempFile("word", ".txt").also { made += it })
        Doc.open(word, "named.txt").use { assertFalse(it.plain) }
        Doc.open(file("Hi".toByteArray()), "named.docx").use { assertTrue(it.plain) }
        Doc.open(file("PKZIP notes\n".toByteArray()), "notes.txt").use { assertTrue(it.plain) }
        assertThrows(OldFile::class.java) { Doc.open(file(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte())), "old.txt") }
        val prefixed = file(byteArrayOf(0, 0) + word.readBytes())
        Doc.open(prefixed, "prefixed.docx").use { assertFalse(it.plain) } // Word files from some programs have bytes before the zip.
        assertThrows(BadFile::class.java) { Doc.open(file(ByteArray(0)), "empty.docx") } // As before: a Word file that is empty is damaged.
        Doc.open(file(ByteArray(0)), "empty.txt").use { assertTrue(it.plain) }
    }

    @Test fun aDraftComesBackAsItWas() {
        for (kind in kinds) {
            val original = bytes("café\r\n  two\t\u000C\nthree", kind)
            val (doc, body) = open(original)
            type(body, 0, "!")
            cut(body, 2, 2)
            val draft = File.createTempFile("draft", null).also { made += it }
            draft.outputStream().use { doc.draft(body.copy(), it) }
            val direct = save(doc, body)
            val again = Doc.open(file(original), "a.txt")
            val back = again.body(draft)
            assertEquals(kind, lines(body), lines(back))
            assertArrayEquals(kind, direct, save(again, back))
            assertArrayEquals(kind, bytes("café!\r\n  two\t\u000C\nth\r\nree", kind), direct)
        }
    }

    @Test fun aDraftOfAnUntouchedFileGivesTheSameFile() {
        val original = "  a\t\r\n\u0001\n".toByteArray(cp1252)
        val (doc, body) = open(original)
        val draft = File.createTempFile("draft", null).also { made += it }
        draft.outputStream().use { doc.draft(body.copy(), it) }
        val again = Doc.open(file(original), "a.txt")
        assertArrayEquals(original, save(again, again.body(draft)))
    }

    @Test fun aDraftKeepsTheEncodingThatTheFileHad() {
        val original = "caf\u00E9".toByteArray(cp1252)
        val (doc, body) = open(original)
        type(body, 0, "e", at = 3, remove = 1) // Only ASCII is left, and ASCII reads as UTF-8 too.
        val draft = File.createTempFile("draft", null).also { made += it }
        draft.outputStream().use { doc.draft(body.copy(), it) }
        val again = Doc.open(file(original), "a.txt")
        val back = again.body(draft)
        type(back, 0, "é")
        assertArrayEquals("cafeé".toByteArray(cp1252), save(again, back))
    }

    @Test fun aDraftOfAWordFileFromVersion03StillOpens() {
        val file = sample("<w:p><w:r><w:t>One</w:t></w:r></w:p><w:p><w:r><w:t>Two</w:t></w:r></w:p>", File.createTempFile("word", ".docx").also { made += it })
        val draft = File.createTempFile("draft", null).also { made += it }
        Doc.open(file, "a.docx").use { doc ->
            val body = doc.body()
            type(body, 1, "!")
            draft.outputStream().use { doc.draft(body.copy(), it) }
            assertTrue(String(draft.readBytes()).startsWith("<?xml")) // The same as before: only the text of the document.
        }
        Doc.open(file, "a.docx").use { assertEquals(listOf("One", "Two!"), lines(it.body(draft))) }
    }

    @Test fun theEndingOfANameStays() {
        assertEquals("a" to ".txt", TextFile.split("a.txt"))
        assertEquals("my.notes" to ".MD", TextFile.split("my.notes.MD"))
        assertEquals("table" to ".csv", TextFile.split("table.csv"))
        assertEquals("my notes" to ".txt", TextFile.split("my notes"))
        assertEquals("v1.2 draft" to ".txt", TextFile.split("v1.2 draft"))
        assertTrue(TextFile.isText("Readme.MD"))
        assertFalse(TextFile.isText("notes"))
    }
}
