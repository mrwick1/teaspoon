package dev.mrwick.documents

import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

/** Makes a small .docx with [body] as its text. */
fun sample(body: String, to: File, numbering: String = ""): File {
    val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    val list = "http://schemas.openxmlformats.org/package/2006/relationships"
    ZipOutputStream(to.outputStream()).use { zip ->
        fun part(name: String, text: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray())
        }
        part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/><Override PartName="/word/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.styles+xml"/><Override PartName="/word/numbering.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.numbering+xml"/></Types>""")
        part("_rels/.rels", """<Relationships xmlns="$list"><Relationship Id="rId1" Type="$rel/officeDocument" Target="word/document.xml"/></Relationships>""")
        part("word/_rels/document.xml.rels", """<Relationships xmlns="$list"><Relationship Id="rId1" Type="$rel/styles" Target="styles.xml"/><Relationship Id="rId2" Type="$rel/numbering" Target="numbering.xml"/><Relationship Id="rId3" Type="$rel/hyperlink" Target="https://example.com" TargetMode="External"/></Relationships>""")
        part("word/styles.xml", """<w:styles xmlns:w="$WORD"><w:docDefaults><w:rPrDefault><w:rPr><w:sz w:val="22"/></w:rPr></w:rPrDefault></w:docDefaults><w:style w:type="paragraph" w:default="1" w:styleId="Normal"><w:name w:val="Normal"/></w:style><w:style w:type="paragraph" w:styleId="Heading1"><w:name w:val="heading 1"/><w:basedOn w:val="Normal"/><w:rPr><w:b/><w:sz w:val="32"/></w:rPr></w:style></w:styles>""")
        part("word/numbering.xml", """<w:numbering xmlns:w="$WORD">$numbering</w:numbering>""")
        part("word/document.xml", """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><w:document xmlns:w="$WORD" xmlns:r="$rel"><w:body>$body<w:sectPr><w:pgSz w:w="11906" w:h="16838"/></w:sectPr></w:body></w:document>""")
    }
    return to
}
