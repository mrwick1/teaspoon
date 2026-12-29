package dev.mrwick.documents

import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private const val W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
private const val HEAD = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
private const val PACKAGE = "http://schemas.openxmlformats.org/package/2006"
private const val OFFICE = "http://schemas.openxmlformats.org/officeDocument/2006"

/** Writes an empty Word file to [out]: one empty paragraph on an A4 page, and the styles Normal and Heading 1 to 3. */
fun writeBlank(out: OutputStream) {
    val headings = listOf(40, 32, 28).withIndex().joinToString("") { (i, size) ->
        """<w:style w:type="paragraph" w:styleId="Heading${i + 1}"><w:name w:val="heading ${i + 1}"/><w:basedOn w:val="Normal"/><w:next w:val="Normal"/><w:qFormat/><w:pPr><w:keepNext/><w:spacing w:before="240" w:after="80"/><w:outlineLvl w:val="$i"/></w:pPr><w:rPr><w:b/><w:sz w:val="$size"/></w:rPr></w:style>"""
    }
    val parts = listOf(
        "[Content_Types].xml" to """<Types xmlns="$PACKAGE/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/></Types>""",
        "_rels/.rels" to """<Relationships xmlns="$PACKAGE/relationships"><Relationship Id="rId1" Type="$OFFICE/relationships/officeDocument" Target="word/document.xml"/></Relationships>""",
        "word/_rels/document.xml.rels" to """<Relationships xmlns="$PACKAGE/relationships"><Relationship Id="rId1" Type="$OFFICE/relationships/styles" Target="styles.xml"/></Relationships>""",
        "word/styles.xml" to """<w:styles xmlns:w="$W"><w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Calibri" w:hAnsi="Calibri" w:cs="Calibri"/><w:sz w:val="22"/><w:szCs w:val="22"/></w:rPr></w:rPrDefault><w:pPrDefault><w:pPr><w:spacing w:after="160" w:line="259" w:lineRule="auto"/></w:pPr></w:pPrDefault></w:docDefaults><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/><w:qFormat/></w:style>$headings</w:styles>""",
        "word/document.xml" to """<w:document xmlns:w="$W"><w:body><w:p/><w:sectPr><w:pgSz w:w="11906" w:h="16838"/><w:pgMar w:top="1440" w:right="1440" w:bottom="1440" w:left="1440" w:header="708" w:footer="708" w:gutter="0"/></w:sectPr></w:body></w:document>""",
    )
    ZipOutputStream(out).use { zip ->
        for ((name, xml) in parts) {
            zip.putNextEntry(ZipEntry(name))
            zip.write((HEAD + xml).toByteArray())
            zip.closeEntry()
        }
    }
}
