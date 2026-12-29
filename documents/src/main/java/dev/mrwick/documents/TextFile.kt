package dev.mrwick.documents

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.Writer
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.IdentityHashMap

/**
 * A plain text file. One line is one paragraph, and the body is made in memory as XML, so the screens work as for a Word file.
 * The file keeps its encoding and its line ends. The last paragraph is the text after the last line end, so it can be empty.
 */
class TextFile(private val file: File) : Doc {
    private class Line(val text: String, val end: String)
    private class Decoded(val set: Charset, val bom: Boolean, val text: String)

    private val set: Charset
    private val bom: Boolean
    /** The line end of a new line. */
    private val end: String

    /** What each paragraph of the last [body] says, so a line that you did not change is written exactly as it was. */
    private val known = IdentityHashMap<Par, Line>()

    init {
        if (file.length() > LIMIT) throw OutOfMemoryError() // Its text would not fit in the memory of a weak phone.
        val all = decode(file.readBytes())
        set = all.set
        bom = all.bom
        end = lines(all.text).groupingBy { it.end }.eachCount().filterKeys(String::isNotEmpty).maxByOrNull { it.value }?.key ?: "\n"
    }

    override val plain get() = true

    override fun body(changed: File?): Body {
        // A draft is always UTF-8. The encoding of the file is the one that this file had.
        val all = lines(if (changed != null) String(changed.readBytes(), Charsets.UTF_8) else decode(file.readBytes()).text)
        val out = ByteArrayOutputStream(all.sumOf { it.text.length + 64 })
        out.bufferedWriter().use { xml ->
            xml.write("<w:document xmlns:w=\"$WORD\"><w:body>")
            for (line in all) paragraph(line, xml)
            xml.write("</w:body></w:document>")
        }
        val body = Body(out.toByteArray(), Styles(null, "w"), Lists(null, "w"))
        known.clear()
        body.pars.forEachIndexed { i, par -> known[par] = all[i] }
        return body
    }

    private fun paragraph(line: Line, out: Writer) {
        val locked = line.text.any(::unsafe) // A tag that stops a change. Body reads it as a part that you can only read.
        if (locked) out.write("<w:ins>")
        out.write("<w:p")
        if (line.end.isNotEmpty()) out.write(" eol=\"${NAMES.getValue(line.end)}\"")
        out.write(">")
        if (line.text.isNotEmpty()) {
            val shown = if (locked) line.text.map { if (!unsafe(it)) it else if (it < ' ') '\u2400' + it.code else '\uFFFD' }.joinToString("") else line.text
            out.write("<w:r><w:t xml:space=\"preserve\">${shown.split('\t').joinToString("</w:t><w:tab/><w:t xml:space=\"preserve\">") { escape(it) }}</w:t></w:r>")
        }
        out.write("</w:p>")
        if (locked) out.write("</w:ins>")
    }

    /** The text of all paragraphs, each with its line end. */
    private fun text(pieces: List<Piece>): String {
        val pars = pieces.filterIsInstance<Par>()
        val all = StringBuilder()
        for ((i, par) in pars.withIndex()) {
            val line = known[par]
            all.append(line?.text ?: Para.read(par.bytes, par.from, par.to, "w").text)
            all.append(line?.end?.ifEmpty { null } ?: if (i == pars.lastIndex) "" else endOf(par) ?: end)
        }
        return all.toString()
    }

    /** The line end that a paragraph has from the file. An edit keeps it, because the tag of the paragraph stays. */
    private fun endOf(par: Par): String? {
        val xml = Xml(par.bytes, par.from, par.to)
        xml.next()
        return NAMES.entries.find { it.value == xml.attr("eol") }?.key
    }

    override fun write(pieces: List<Piece>, to: File) {
        val text = text(pieces)
        // The file keeps its encoding if every letter fits and the file reads the same again. If not, all is UTF-8.
        for (candidate in listOf(set to bom, Charsets.UTF_8 to false)) {
            val bytes = encode(text, candidate.first)?.let { if (candidate.second) BOMS.getValue(candidate.first) + it else it } ?: continue
            if (decode(bytes).text != text) continue
            to.writeBytes(bytes)
            return
        }
        throw IOException()
    }

    override fun draft(pieces: List<Piece>, out: OutputStream) = out.write(text(pieces).toByteArray(Charsets.UTF_8))

    override fun picture(id: String): String? = null
    override fun address(id: String): String? = null
    override fun stream(part: String): InputStream? = null
    override fun note(id: String, end: Boolean) = ""
    override fun close() = Unit

    companion object {
        /** In bytes. */
        const val LIMIT = 5 * 1024 * 1024

        /** The endings of the names of files that we open as text. */
        val ENDINGS = setOf("txt", "md", "log")

        fun isText(name: String) = name.substringAfterLast('.', "").lowercase() in ENDINGS

        /** The name without its ending, and the ending with its dot. A name without an ending gets ".txt". */
        fun split(name: String): Pair<String, String> = Regex("(.+)(\\.[A-Za-z0-9]{1,5})").matchEntire(name)?.destructured?.let { (base, ending) -> base to ending } ?: (name to ".txt")

        private val NAMES = mapOf("\n" to "lf", "\r\n" to "crlf", "\r" to "cr")
        private val BOMS = mapOf(
            Charsets.UTF_8 to byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()),
            Charsets.UTF_16LE to byteArrayOf(0xFF.toByte(), 0xFE.toByte()),
            Charsets.UTF_16BE to byteArrayOf(0xFE.toByte(), 0xFF.toByte()),
        )
        private const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"

        /** A letter that XML cannot hold, or that a paragraph turns into something else. A line with one is only for reading. */
        private fun unsafe(c: Char) = c < ' ' && c != '\t' || c == '\uFFFE' || c == '\uFFFF' || c == '\uFFFC'

        private fun lines(text: String): List<Line> {
            val all = ArrayList<Line>()
            var from = 0
            var i = 0
            while (i < text.length) {
                val c = text[i]
                if (c != '\n' && c != '\r') { i++; continue }
                val end = if (c == '\n') "\n" else if (text.startsWith("\r\n", i)) "\r\n" else "\r"
                all.add(Line(text.substring(from, i), end))
                i += end.length
                from = i
            }
            all.add(Line(text.substring(from), ""))
            return all
        }

        /** The text of [bytes], and how it was written. Fails for a file that is not text. */
        private fun decode(bytes: ByteArray): Decoded {
            for ((set, head) in BOMS) if (bytes.size >= head.size && head.indices.all { bytes[it] == head[it] }) exact(set, bytes, head.size)?.let { return Decoded(set, true, it) }
            if (0.toByte() in bytes) throw BadFile() // Not UTF-16 either.
            // Of all other sets, windows-1252 is the one that Word and Notepad use. Latin 1 has a place for each byte.
            for (set in listOf(Charsets.UTF_8, Charset.forName("windows-1252"), Charsets.ISO_8859_1)) exact(set, bytes, 0)?.let { return Decoded(set, false, it) }
            throw BadFile()
        }

        /** The text of [bytes] from [from] in [set], but only if [set] writes the very same bytes again. */
        private fun exact(set: Charset, bytes: ByteArray, from: Int): String? = try {
            val text = set.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes, from, bytes.size - from)).toString()
            text.takeIf { encode(it, set)?.contentEquals(bytes.copyOfRange(from, bytes.size)) == true }
        } catch (e: CharacterCodingException) {
            null
        }

        /** The bytes of [text] in [set], or null if [set] has no place for one of its letters. */
        private fun encode(text: String, set: Charset): ByteArray? = try {
            val bytes = set.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(text))
            ByteArray(bytes.remaining()).also(bytes::get)
        } catch (e: CharacterCodingException) {
            null
        }
    }
}
