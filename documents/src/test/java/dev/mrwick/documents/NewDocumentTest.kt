package dev.mrwick.documents

import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NewDocumentTest {
    private val made = ArrayList<File>()

    @After fun clean() = made.forEach(File::delete)

    private fun blank() = File.createTempFile("new", ".docx").also { made += it; it.outputStream().use(::writeBlank) }

    @Test fun theNewFileIsAWordFileThatOpens() {
        Doc.open(blank(), "Document.docx").use { doc ->
            assertFalse(doc.plain)
            val body = doc.body()
            assertEquals(1, body.pars.count())
            assertTrue(body.pars.first().let { Para.read(it.bytes, it.from, it.to, body.w).text.isEmpty() })
            assertEquals(listOf(0, 1, 2), listOf("Heading1", "Heading2", "Heading3").map { body.shape(Shape.PLAIN.copy(style = it)).outline })
        }
    }

    @Test fun youCanTypeInItAndKeepIt() {
        val file = blank()
        val saved = File.createTempFile("saved", ".docx").also { made += it }
        Doc.open(file, "Document.docx").use { doc ->
            val body = doc.body()
            val par = body.pars.first()
            val para = Para.read(par.bytes, par.from, par.to, body.w)
            para.change(0, 0, "Hello & goodbye")
            body.edit(listOf(par), listOf(body.new(para, par.box)))
            doc.write(body.copy(), saved)
        }
        Doc.open(saved, "Document.docx").use { doc ->
            val body = doc.body()
            assertEquals(listOf("Hello & goodbye"), body.pars.map { Para.read(it.bytes, it.from, it.to, body.w).text.toString() }.toList())
        }
    }

    @Test fun everyPartIsWellFormedXml() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        ZipFile(blank()).use { zip ->
            assertEquals(listOf("[Content_Types].xml", "_rels/.rels", "word/_rels/document.xml.rels", "word/styles.xml", "word/document.xml"), zip.entries().asSequence().map { it.name }.toList())
            for (entry in zip.entries()) factory.newDocumentBuilder().parse(ByteArrayInputStream(zip.getInputStream(entry).readBytes()))
            val document = String(zip.getInputStream(zip.getEntry("word/document.xml")).readBytes())
            assertTrue(document, """<w:pgSz w:w="11906" w:h="16838"/>""" in document)
        }
    }
}
