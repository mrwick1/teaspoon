package dev.mrwick.documents

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.zip.ZipFile
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BodyTest {
    private fun body(text: String, numbering: String = ""): Body {
        val file = sample(text, File.createTempFile("sample", ".docx"), numbering)
        return Docx(file).use { it.body() }.also { file.delete() }
    }

    private fun p(text: String) = "<w:p><w:r><w:t>$text</w:t></w:r></w:p>"
    private fun read(body: Body, par: Par) = Para.read(par.bytes, par.from, par.to, body.w)
    private fun texts(body: Body) = body.pars.map { read(body, it).text.toString() }.toList()
    private fun bytes(body: Body) = ByteArrayOutputStream().also { Body.write(body.copy(), it) }.toByteArray()
    private fun Para.asText() = String(xml())

    @Test fun aChangeKeepsTheLookAndTheOtherParts() {
        val para = one("""<w:p><w:pPr><w:jc w:val="center"/></w:pPr><w:bookmarkStart w:id="0" w:name="a"/><w:r><w:rPr><w:b/></w:rPr><w:t xml:space="preserve">Dear </w:t></w:r><w:r><w:t>Tom</w:t></w:r><w:bookmarkEnd w:id="0"/></w:p>""")
        assertTrue(para.editable)
        para.change(5, 3, "Ann & <Bo>")
        assertEquals("""<w:p><w:pPr><w:jc w:val="center"/></w:pPr><w:bookmarkStart w:id="0" w:name="a"/><w:r><w:rPr><w:b/></w:rPr><w:t xml:space="preserve">Dear </w:t></w:r><w:r><w:t xml:space="preserve">Ann &amp; &lt;Bo&gt;</w:t></w:r><w:bookmarkEnd w:id="0"/></w:p>""", para.asText())
    }

    private fun one(xml: String): Para {
        val all = xml.replaceFirst("<w:p>", "<w:p xmlns:w=\"$WORD\">").toByteArray()
        val para = Para.read(all, 0, all.size, "w")
        // The tests compare without the address of the namespace.
        return Para.read(xml.toByteArray(), 0, xml.toByteArray().size, "w").also { assertEquals(para.text.toString(), it.text.toString()) }
    }

    @Test fun theTagsOfALookStayInTheOrderOfWord() {
        val para = one("""<w:p><w:r><w:rPr><w:rFonts w:ascii="Arial"/><w:color w:val="FF0000"/><w:sz w:val="24"/></w:rPr><w:t>red text</w:t></w:r></w:p>""")
        para.format(0, 3, "b", true) { false }
        para.format(0, 3, "u", true) { false }
        assertTrue(para.asText(), """<w:rPr><w:rFonts w:ascii="Arial"/><w:b/><w:bCs/><w:color w:val="FF0000"/><w:sz w:val="24"/><w:u w:val="single"/></w:rPr><w:t xml:space="preserve">red</w:t>""" in para.asText())
        para.format(0, 3, "b", false) { true } // The style is bold, so "not bold" must be in the file.
        assertTrue(para.asText(), """<w:b w:val="0"/><w:bCs w:val="0"/>""" in para.asText())
    }

    @Test fun cutAndJoinAParagraph() {
        val para = one("""<w:p><w:r><w:t xml:space="preserve">See </w:t></w:r><w:hyperlink r:id="rId3"><w:r><w:rPr><w:i/></w:rPr><w:t>our page</w:t></w:r></w:hyperlink><w:r><w:t>.</w:t></w:r></w:p>""")
        val (a, b) = para.split(7)
        assertEquals("See our", a.text.toString())
        assertEquals(" page.", b.text.toString())
        for (half in listOf(a, b)) assertEquals(half.asText(), 1, Regex("<w:hyperlink ").findAll(half.asText()).count().also { assertEquals(it, Regex("</w:hyperlink>").findAll(half.asText()).count()) })
        assertEquals("See our page.", a.join(b).text.toString())
    }

    @Test fun anEmptyParagraphKeepsItsLook() {
        val para = one("""<w:p><w:r><w:rPr><w:b/></w:rPr><w:t>Bold</w:t></w:r></w:p>""")
        val (_, next) = para.split(4)
        assertEquals("""<w:p><w:pPr><w:rPr><w:b/></w:rPr></w:pPr></w:p>""", next.asText())
        val again = one(next.asText())
        again.change(0, 0, "x")
        assertTrue("<w:r><w:rPr><w:b/></w:rPr>" in again.asText())
        assertEquals("<w:p></w:p>", para.split(4, normal = true).second.asText())
    }

    @Test fun someParagraphsAreOnlyToRead() {
        assertFalse(one("""<w:p><w:r><w:fldChar w:fldCharType="begin"/></w:r><w:r><w:instrText>PAGE</w:instrText></w:r><w:r><w:fldChar w:fldCharType="separate"/></w:r><w:r><w:t>3</w:t></w:r><w:r><w:fldChar w:fldCharType="end"/></w:r></w:p>""").also { assertEquals("3", it.text.toString()) }.editable)
        assertFalse(one("""<w:p><w:ins w:id="1"><w:r><w:t>new</w:t></w:r></w:ins><w:del w:id="2"><w:r><w:delText>old</w:delText></w:r></w:del></w:p>""").also { assertEquals("new", it.text.toString()) }.editable)
        assertFalse(one("""<w:p><w:pPr><w:sectPr/></w:pPr><w:r><w:t>End</w:t></w:r></w:p>""").editable)
        assertTrue(one("""<w:p><w:r><w:t>One</w:t><w:footnoteReference w:id="2"/><w:t>two</w:t></w:r></w:p>""").also { assertEquals("One\uFFFCtwo", it.text.toString()) }.editable)
    }

    @Test fun undoBringsBackTheSameBytes() {
        val body = body(p("One") + "\n  " + p("Two") + "<w:tbl><w:tblGrid><w:gridCol w:w=\"100\"/></w:tblGrid><w:tr><w:tc>" + p("Cell") + "</w:tc></w:tr></w:tbl>" + p("Three"))
        assertEquals(listOf("One", "Two", "Cell", "Three"), texts(body))
        assertEquals(4, body.items.size)
        val two = body.pars.first { read(body, it).text.toString() == "Two" }
        val one = body.before(two)!!
        val before = bytes(body)
        body.edit(listOf(one, two), listOf(body.new(read(body, one).join(read(body, two)), one.box)))
        assertEquals(listOf("OneTwo", "Cell", "Three"), texts(body))
        val cell = body.pars.first { it.box.row != null }
        assertNull(body.before(cell)) // A cell never flows into the text before the table.
        val (a, b) = read(body, cell).split(2)
        body.edit(listOf(cell), listOf(body.new(a, cell.box), body.new(b, cell.box)))
        assertEquals(listOf("OneTwo", "Ce", "ll", "Three"), texts(body))
        assertEquals(2, (body.items[1] as Row).cells[0].pars.size)
        val after = bytes(body)
        body.undo()
        body.undo()
        assertEquals(0, body.version) // Nothing is left to save.
        assertArrayEquals(before, bytes(body))
        body.redo()
        body.redo()
        assertArrayEquals(after, bytes(body))
    }

    @Test fun listsCount() {
        val numbering = """<w:abstractNum w:abstractNumId="0"><w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl><w:lvl w:ilvl="1"><w:start w:val="1"/><w:numFmt w:val="lowerRoman"/><w:lvlText w:val="%1.%2)"/></w:lvl></w:abstractNum><w:abstractNum w:abstractNumId="1"><w:lvl w:ilvl="0"><w:numFmt w:val="bullet"/><w:lvlText w:val="&#xF0B7;"/></w:lvl></w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num><w:num w:numId="2"><w:abstractNumId w:val="1"/></w:num><w:num w:numId="3"><w:abstractNumId w:val="0"/><w:lvlOverride w:ilvl="0"><w:startOverride w:val="1"/></w:lvlOverride></w:num>"""
        fun item(list: Int, level: Int) = """<w:p><w:pPr><w:numPr><w:ilvl w:val="$level"/><w:numId w:val="$list"/></w:numPr></w:pPr><w:r><w:t>x</w:t></w:r></w:p>"""
        val body = body(item(1, 0) + item(1, 0) + item(1, 1) + item(1, 1) + item(2, 0) + item(1, 0) + item(1, 1) + item(3, 0), numbering)
        assertEquals(listOf("1.", "2.", "2.i)", "2.ii)", "•", "3.", "3.i)", "1."), body.pars.map { it.label }.toList())
        val second = body.pars.elementAt(1)
        val (a, b) = read(body, second).split(1)
        body.edit(listOf(second), listOf(body.new(a, second.box), body.new(b, second.box)))
        assertEquals(listOf("1.", "2.", "3.", "3.i)"), body.pars.map { it.label }.take(4).toList())
    }

    @Test fun headings() {
        val body = body("""<w:p><w:pPr><w:pStyle w:val="Heading1"/></w:pPr><w:r><w:t>Title</w:t></w:r></w:p>""" + p("Text"))
        assertEquals(listOf(0, null), body.pars.map { body.shape(it).outline }.toList())
        assertEquals(32, body.styles.look("Heading1").size)
        assertEquals(22, body.styles.size)
    }

    /** Set TEASPOON_WORD_FILES to a folder with real files. They are not ours, so they are not in this repository. */
    @Test fun realFiles() {
        val folder = File(System.getenv("TEASPOON_WORD_FILES") ?: return)
        val out = System.getenv("TEASPOON_WORD_OUT")?.let(::File)
        var pars = 0
        var letters = 0
        var open = 0
        for (file in folder.listFiles()!!.sorted().filter { it.name.endsWith(".docx") }) try {
            Docx(file).use { docx ->
                val body = docx.body()
                val before = ZipFile(file).use { zip -> zip.getInputStream(zip.getEntry("word/document.xml") ?: return@use null).readBytes() }
                if (before != null) assertArrayEquals(before, bytes(body))
                val start = texts(body)
                for (par in body.pars.toList()) {
                    val para = read(body, par)
                    pars++
                    letters += para.text.length
                    if (!para.editable) continue
                    open += para.text.length
                    // Written and read again, the paragraph is the same.
                    val new = para.xml()
                    val again = Para.read(new, 0, new.size, body.w)
                    assertEquals(para.text.toString(), again.text.toString())
                    assertEquals(para.runs.map { it.props }, again.runs.map { it.props })
                    assertEquals(para.marks.map { it.at to it.xml }, again.marks.map { it.at to it.xml })
                    assertEquals(para.props, again.props)
                    assertTrue(again.editable)
                }
                val random = Random(1)
                repeat(40) { step(body, random) }
                if (out != null) docx.write(body.copy(), File(out, file.name))
                while (body.canUndo) body.undo()
                assertEquals(start, texts(body))
                if (before != null) assertArrayEquals(solid(before), solid(bytes(body)))
            }
        } catch (e: Throwable) {
            throw AssertionError(file.name, e)
        }
        println("$pars paragraphs, $letters letters, ${100L * open / letters}% can change")
    }

    /** The bytes without spaces and lines. The space between two paragraphs may go. */
    private fun solid(bytes: ByteArray) = ByteArrayOutputStream(bytes.size).also { for (b in bytes) if (b !in 0..32) it.write(b.toInt()) }.toByteArray()

    private fun step(body: Body, random: Random) {
        val all = body.pars.toList()
        if (all.isEmpty()) return
        val par = all[random.nextInt(all.size)]
        val para = read(body, par)
        if (!para.editable || par.locked) return
        val at = random.nextInt(para.text.length + 1)
        val to = at + random.nextInt(para.text.length + 1 - at)
        when (random.nextInt(4)) {
            0 -> para.change(at, to - at, "new & <text>")
            1 -> para.format(at, to, listOf("b", "i", "u")[random.nextInt(3)], random.nextBoolean()) { false }
            2 -> { val (a, b) = para.split(at); return body.edit(listOf(par), listOf(body.new(a, par.box), body.new(b, par.box))) }
            3 -> {
                val before = body.before(par) ?: return
                val first = read(body, before)
                if (first.editable) body.edit(listOf(before, par), listOf(body.new(first.join(para), par.box)))
                return
            }
        }
        body.edit(listOf(par), listOf(body.new(para, par.box)))
    }
}
