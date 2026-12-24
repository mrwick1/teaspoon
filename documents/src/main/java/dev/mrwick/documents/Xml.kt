package dev.mrwick.documents

import java.util.concurrent.ConcurrentHashMap

/**
 * Walks through the tags of an XML file and knows the place of each one in the bytes. The parsers of
 * Android do not tell the place, and an edit needs it: all bytes that you did not touch stay the same.
 *
 * [w] is the prefix that the file uses for the tags of Word, almost always "w". A tag of Word gets its
 * name without the prefix, such as "p". All others keep it, such as "a:blip".
 */
class Xml(val bytes: ByteArray, from: Int = 0, private val to: Int = bytes.size, val w: String = "w") {
    enum class Kind { OPEN, CLOSE, TEXT, END }

    var kind = Kind.END
        private set
    /** The first byte of the tag or text, and the first byte after it. */
    var start = from
        private set
    var stop = from
        private set
    var name = ""
        private set
    /** True for a tag such as `<w:b/>`. It has no CLOSE. */
    var empty = false
        private set
    private var nameStop = 0
    private var plain = false // Inside CDATA, where & is only a letter.

    fun next(): Kind {
        while (true) {
            start = stop
            if (start >= to) { kind = Kind.END; return kind }
            if (bytes[start] != LT) {
                while (stop < to && bytes[stop] != LT) stop++
                plain = false
                kind = Kind.TEXT
                return kind
            }
            when {
                at("<!--") -> stop = after("-->", start + 4)
                at("<![CDATA[") -> {
                    stop = after("]]>", start + 9)
                    plain = true
                    kind = Kind.TEXT
                    return kind
                }
                at("<?") -> stop = after("?>", start + 2)
                at("<!") -> throw BadFile() // A document type. Word never writes one, and it can hold a trap.
                else -> return tag()
            }
        }
    }

    private fun tag(): Kind {
        val closing = start + 1 < to && bytes[start + 1] == SLASH
        val from = if (closing) start + 2 else start + 1
        var i = from
        while (i < to && bytes[i] != GT && bytes[i] != SLASH && bytes[i] > 32) i++
        nameStop = i
        name = nameAt(from, i)
        var quote: Byte = 0
        while (i < to) {
            val b = bytes[i]
            if (quote != 0.toByte()) { if (b == quote) quote = 0 }
            else if (b == '"'.code.toByte() || b == '\''.code.toByte()) quote = b
            else if (b == GT) break
            i++
        }
        if (i >= to) throw BadFile()
        stop = i + 1
        empty = !closing && bytes[i - 1] == SLASH
        kind = if (closing) Kind.CLOSE else Kind.OPEN
        return kind
    }

    private fun nameAt(from: Int, until: Int): String {
        var hash = w.hashCode()
        for (i in from until until) hash = hash * 31 + bytes[i]
        val known = names[hash]
        if (known != null && known.raw.length == until - from && known.raw.indices.all { known.raw[it].code.toByte() == bytes[from + it] } && known.w == w) return known.short
        val raw = copy(from, until)
        val short = if (w.isEmpty()) raw else if (raw.startsWith("$w:")) raw.substring(w.length + 1) else if (':' in raw) raw else ":$raw"
        if (names.size > 2000) names.clear()
        names[hash] = Name(raw, w, short)
        return short
    }

    /** Goes to the end of the tag that [next] just opened. Then [stop] is behind it. */
    fun skip(): Int {
        val from = start
        if (!empty) {
            var depth = 1
            while (depth > 0) when (next()) {
                Kind.OPEN -> if (!empty) depth++
                Kind.CLOSE -> depth--
                Kind.END -> throw BadFile()
                Kind.TEXT -> Unit
            }
        }
        start = from
        return stop
    }

    /** Calls [child] for each tag directly in the one that [next] just opened. [child] must read or [skip] all of it. */
    inline fun children(child: (String) -> Unit) {
        if (empty) return
        while (true) when (next()) {
            Kind.OPEN -> child(name)
            Kind.CLOSE -> return
            Kind.END -> throw BadFile()
            Kind.TEXT -> Unit
        }
    }

    /** The value of an attribute of the open tag. The prefix does not matter. */
    fun attr(name: String): String? {
        var i = nameStop
        while (i < stop) {
            while (i < stop && bytes[i] <= 32) i++
            val from = i
            while (i < stop && bytes[i] != EQ && bytes[i] != GT && bytes[i] != SLASH && bytes[i] > 32) i++
            val until = i
            while (i < stop && bytes[i] <= 32) i++
            if (i >= stop || bytes[i] != EQ) return null
            i++
            while (i < stop && bytes[i] <= 32) i++
            val quote = bytes[i++]
            val value = i
            while (i < stop && bytes[i] != quote) i++
            val short = until - name.length
            if (short >= from && (short == from || bytes[short - 1] == ':'.code.toByte()) && name.indices.all { bytes[short + it] == name[it].code.toByte() }) {
                return decode(value, i)
            }
            i++
        }
        return null
    }

    /** The text of the TEXT that [next] just found. */
    fun text() = if (plain) String(bytes, start + 9, stop - start - 12, Charsets.UTF_8) else decode(start, stop)

    /** All text up to the end of the open tag. */
    fun content(): String {
        if (empty) return ""
        val all = StringBuilder()
        var depth = 1
        while (depth > 0) when (next()) {
            Kind.OPEN -> if (!empty) depth++
            Kind.CLOSE -> depth--
            Kind.TEXT -> all.append(text())
            Kind.END -> throw BadFile()
        }
        return all.toString()
    }

    fun copy(from: Int, until: Int) = String(bytes, from, until - from, Charsets.UTF_8)

    private fun decode(from: Int, until: Int): String {
        val raw = String(bytes, from, until - from, Charsets.UTF_8)
        if ('&' !in raw) return raw
        val out = StringBuilder()
        var i = 0
        while (i < raw.length) {
            val end = if (raw[i] == '&') raw.indexOf(';', i) else -1
            if (end < 0) { out.append(raw[i++]); continue }
            val key = raw.substring(i + 1, end)
            when (key) {
                "lt" -> out.append('<')
                "gt" -> out.append('>')
                "amp" -> out.append('&')
                "quot" -> out.append('"')
                "apos" -> out.append('\'')
                else -> {
                    val code = if (key.startsWith("#x")) key.drop(2).toIntOrNull(16) else if (key.startsWith("#")) key.drop(1).toIntOrNull() else null
                    if (code == null || !Character.isValidCodePoint(code)) out.append(raw, i, end + 1) else out.appendCodePoint(code)
                }
            }
            i = end + 1
        }
        return out.toString()
    }

    private fun at(text: String) = start + text.length <= to && text.indices.all { bytes[start + it] == text[it].code.toByte() }

    private fun after(text: String, from: Int): Int {
        for (i in from..to - text.length) if (text.indices.all { bytes[i + it] == text[it].code.toByte() }) return i + text.length
        throw BadFile()
    }

    private class Name(val raw: String, val w: String, val short: String)

    private companion object {
        /** A file has the same few tags again and again. This saves making a text for each one. */
        val names = ConcurrentHashMap<Int, Name>()
        const val LT = '<'.code.toByte()
        const val GT = '>'.code.toByte()
        const val SLASH = '/'.code.toByte()
        const val EQ = '='.code.toByte()
    }
}

/** The file is damaged, or it is not what its name says. */
class BadFile : Exception()

/** Makes text safe for an XML file. Leaves out what XML cannot hold. */
fun escape(text: String): String {
    val out = StringBuilder(text.length + 16)
    var i = 0
    while (i < text.length) {
        val c = text[i]
        when {
            c == '&' -> out.append("&amp;")
            c == '<' -> out.append("&lt;")
            c == '>' -> out.append("&gt;")
            Character.isHighSurrogate(c) && i + 1 < text.length && Character.isLowSurrogate(text[i + 1]) -> { out.append(c).append(text[i + 1]); i++ }
            Character.isSurrogate(c) || c < ' ' || c == '\uFFFE' || c == '\uFFFF' -> Unit
            else -> out.append(c)
        }
        i++
    }
    return out.toString()
}
