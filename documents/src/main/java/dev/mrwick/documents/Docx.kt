package dev.mrwick.documents

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** An old Word file (.doc), or a file with a password. Both have the same start. */
class OldFile(val locked: Boolean) : Exception()

/** A .docx file: a zip with the text, the styles and the pictures as separate files. [file] must stay as it is. */
class Docx(private val file: File) : Closeable {
    private val zip = open(file)
    private val main: String
    private val links: Map<String, Target>

    class Target(val to: String, val outside: Boolean, val type: String)

    init {
        try {
            main = targets("_rels/.rels", "").values.find { it.type.endsWith("/officeDocument") }?.to ?: "word/document.xml"
            links = targets(rels(main), main.substringBeforeLast('/', ""))
        } catch (e: Exception) {
            zip.close()
            throw e
        }
    }

    /** Reads the text of the document. [changed] is the text with changes that are not in the file yet. Slow. */
    fun body(changed: File? = null): Body {
        val xml = utf8(changed?.readBytes() ?: bytes(main) ?: throw BadFile())
        val w = Body.prefix(xml)
        return Body(xml, Styles(other("styles"), w), Lists(other("numbering"), w))
    }

    private fun other(type: String) = links.values.find { it.type.endsWith("/$type") && !it.outside }?.let { bytes(it.to) }?.let(::utf8)

    /** The name in the zip of the picture with the number [id]. */
    fun picture(id: String) = links[id]?.takeIf { !it.outside }?.to

    /** The address of a link to a page or a mail address. */
    fun address(id: String) = links[id]?.takeIf { it.outside }?.to

    fun stream(part: String): InputStream? = zip.getEntry(part)?.let(zip::getInputStream)

    /** The text of the note with the number [id]. */
    fun note(id: String, end: Boolean): String {
        val bytes = other(if (end) "endnotes" else "footnotes") ?: return ""
        val w = Body.prefix(bytes)
        val xml = Xml(bytes, w = w)
        while (xml.next() != Xml.Kind.END) if (xml.kind == Xml.Kind.OPEN && (xml.name == "footnote" || xml.name == "endnote")) {
            if (xml.attr("id") != id) { xml.skip(); continue }
            val lines = ArrayList<String>()
            fun block(): Unit = xml.children {
                val from = xml.start
                if (it == "p") lines.add(Para.read(bytes, from, xml.skip(), w).text.toString().replace("\uFFFC", "")) else block()
            }
            block()
            return lines.joinToString("\n").trim()
        }
        return ""
    }

    private fun bytes(part: String): ByteArray? {
        val entry = zip.getEntry(part) ?: return null
        val out = ByteArrayOutputStream(entry.size.coerceIn(0, LIMIT).toInt())
        zip.getInputStream(entry).use { from ->
            val block = ByteArray(64 * 1024)
            while (true) {
                val count = from.read(block)
                if (count < 0) break
                out.write(block, 0, count)
                if (out.size() > LIMIT) throw OutOfMemoryError() // A small zip can hold a huge file.
            }
        }
        return out.toByteArray()
    }

    private fun rels(part: String) = part.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" } + "_rels/" + part.substringAfterLast('/') + ".rels"

    private fun targets(part: String, folder: String): Map<String, Target> {
        val all = HashMap<String, Target>()
        val xml = Xml(utf8(bytes(part) ?: return all), w = "")
        while (xml.next() != Xml.Kind.END) if (xml.kind == Xml.Kind.OPEN && xml.name.substringAfter(':') == "Relationship") {
            val outside = xml.attr("TargetMode") == "External"
            val to = xml.attr("Target") ?: continue
            all[xml.attr("Id") ?: continue] = Target(if (outside) to else path(folder, to), outside, xml.attr("Type").orEmpty())
        }
        return all
    }

    private fun path(folder: String, to: String): String {
        if (to.startsWith("/")) return to.drop(1)
        val parts = ArrayList(folder.split('/').filter(String::isNotEmpty))
        for (part in to.split('/')) if (part == "..") { if (parts.isNotEmpty()) parts.removeAt(parts.size - 1) } else if (part != ".") parts.add(part)
        return parts.joinToString("/")
    }

    /** Writes the document with the text in [pieces] to [to]. All other parts are the same as before. Slow. */
    fun write(pieces: List<Piece>, to: File) {
        ZipOutputStream(to.outputStream().buffered()).use { out ->
            for (entry in zip.entries()) {
                out.putNextEntry(ZipEntry(entry.name).also { it.time = entry.time })
                if (entry.name == main) Body.write(pieces, out) else zip.getInputStream(entry).use { it.copyTo(out) }
                out.closeEntry()
            }
        }
        Docx(to).use { it.body() } // If we cannot read it, nobody gets it.
    }

    override fun close() = zip.close()

    private companion object {
        const val LIMIT = 64_000_000L

        fun open(file: File): ZipFile {
            val start = file.inputStream().use { from -> ByteArray(8).also { from.read(it) } }
            if (start[0] == 0xD0.toByte() && start[1] == 0xCF.toByte()) throw OldFile(locked = holds(file, "EncryptedPackage".toByteArray(Charsets.UTF_16LE)))
            return try {
                ZipFile(file)
            } catch (e: ZipException) {
                throw BadFile()
            }
        }

        fun holds(file: File, wanted: ByteArray): Boolean = file.inputStream().buffered().use { from ->
            var at = 0
            while (true) {
                val b = from.read()
                if (b < 0) return false
                at = if (b.toByte() == wanted[at]) at + 1 else if (b.toByte() == wanted[0]) 1 else 0
                if (at == wanted.size) return true
            }
            @Suppress("UNREACHABLE_CODE") false
        }

        /** Nearly every file is in UTF-8. The others get a copy in UTF-8. */
        fun utf8(bytes: ByteArray): ByteArray {
            val set = when {
                bytes.size < 4 -> throw BadFile()
                bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> Charsets.UTF_16LE
                bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> Charsets.UTF_16BE
                else -> {
                    val head = String(bytes, 0, minOf(200, bytes.size), Charsets.ISO_8859_1).substringBefore("?>")
                    val name = Regex("encoding\\s*=\\s*[\"']([^\"']+)").find(head)?.groupValues?.get(1) ?: return bytes
                    if (name.equals("utf-8", true) || name.equals("us-ascii", true)) return bytes
                    try { charset(name) } catch (e: IllegalArgumentException) { throw BadFile() }
                }
            }
            return String(bytes, set).removePrefix("\uFEFF").replaceFirst(Regex("encoding\\s*=\\s*[\"'][^\"']+[\"']"), "encoding=\"UTF-8\"").toByteArray()
        }
    }
}
