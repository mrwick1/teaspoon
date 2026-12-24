package dev.mrwick.pdfium

import java.io.ByteArrayOutputStream

/**
 * One operator in the content of a page that shows text: Tj, TJ, ' or ". It goes from [start] to [end], with what it shows.
 * [items] are the ByteArrays with the codes of its letters, and the Floats that move the next letter.
 */
internal class Show(
    val start: Int, val end: Int, val operator: String, val items: List<Any>,
    val size: Float, val letterSpace: Float, val wordSpace: Float, val stretch: Float,
    /** The text starts where the piece before it ended. */
    val goesOn: Boolean,
    /** For ": the two numbers before the text. */
    val spaces: String,
) {
    val isEmpty get() = items.all { it !is ByteArray || it.isEmpty() }
}

private class State(var size: Float = 0f, var letterSpace: Float = 0f, var wordSpace: Float = 0f, var stretch: Float = 100f) {
    fun copy() = State(size, letterSpace, wordSpace, stretch)
}

/** Finds the operators that show text in the content of a page. Throws an exception for content that it cannot read. */
internal class Shows(private val data: ByteArray) {
    val all = ArrayList<Show>()
    private var at = 0

    /** What is before an operator: a Float, a ByteArray, a List of both, or a String with something else. */
    private val values = ArrayList<Any>()

    init {
        var state = State()
        val before = ArrayList<State>()
        var goesOn = false
        var start = -1 // Of the first value.
        while (true) {
            space()
            if (at >= data.size) break
            if (start < 0) start = at
            val word = value()
            if (word !is Operator) {
                values += word
                continue
            }
            fun number(back: Int) = values.getOrNull(values.size - back) as? Float ?: 0f
            when (word.name) {
                "q" -> before += state.copy()
                "Q" -> state = before.removeLastOrNull() ?: state
                "Tf" -> state.size = number(1)
                "Tc" -> state.letterSpace = number(1)
                "Tw" -> state.wordSpace = number(1)
                "Tz" -> state.stretch = number(1)
                "BT", "Td", "TD", "Tm", "T*" -> goesOn = false
                "BI" -> picture()
                "Tj", "TJ", "'", "\"" -> {
                    if (word.name == "\"") {
                        state.wordSpace = number(3)
                        state.letterSpace = number(2)
                    }
                    if (word.name.length == 1) goesOn = false
                    val text = values.lastOrNull()
                    @Suppress("UNCHECKED_CAST")
                    val items = if (word.name == "TJ") text as? List<Any> ?: emptyList() else listOfNotNull(text as? ByteArray)
                    all += state.run { Show(start, at, word.name, items, size, letterSpace, wordSpace, stretch, goesOn, "$wordSpace Tw $letterSpace Tc") }
                    goesOn = true
                }
            }
            values.clear()
            start = -1
        }
    }

    private class Operator(val name: String)

    private fun Byte.isSpace() = toInt() == 0 || toInt() in 9..13 || toInt() == 32
    private fun Byte.isEnd() = isSpace() || toInt().toChar() in "()<>[]{}/%"

    private fun space() {
        while (at < data.size) {
            if (data[at] == '%'.code.toByte()) while (at < data.size && data[at].toInt() != 10 && data[at].toInt() != 13) at++
            else if (!data[at].isSpace()) return
            else at++
        }
    }

    private fun value(): Any = when (val c = data[at].toInt().toChar()) {
        '(' -> string()
        '<' -> if (data.getOrNull(at + 1) == '<'.code.toByte()) dictionary() else hex()
        '[' -> {
            at++
            val list = ArrayList<Any>()
            while (true) {
                space()
                if (data[at] == ']'.code.toByte()) break
                // An array of text has only these. Something else can be in the array of a line, and nobody needs that.
                value().let { if (it is Float || it is ByteArray) list += it }
            }
            at++
            list
        }
        '/' -> {
            at++
            "/" + word()
        }
        ')', '>', ']', '{', '}' -> { at++; c.toString() }
        else -> word().let { number(it) ?: Operator(it) }
    }

    private fun word(): String {
        val from = at
        while (at < data.size && !data[at].isEnd()) at++
        return String(data, from, at - from, Charsets.ISO_8859_1)
    }

    private fun number(word: String) = if (word[0].isDigit() || word[0] in "+-.") word.toFloatOrNull() ?: 0f else null

    private fun string(): ByteArray {
        val text = ByteArrayOutputStream()
        var open = 1
        at++
        while (true) {
            var c = data[at++].toInt() and 0xFF
            when (c.toChar()) {
                '(' -> open++
                ')' -> if (--open == 0) return text.toByteArray()
                '\r' -> { if (data[at].toInt() == 10) at++; c = 10 }
                '\\' -> {
                    c = data[at++].toInt() and 0xFF
                    when (c.toChar()) {
                        'n' -> c = 10
                        'r' -> c = 13
                        't' -> c = 9
                        'b' -> c = 8
                        'f' -> c = 12
                        '\n' -> continue
                        '\r' -> { if (data[at].toInt() == 10) at++; continue }
                        in '0'..'7' -> {
                            c -= 48
                            var digits = 1
                            while (digits++ < 3 && data[at].toInt().toChar() in '0'..'7') c = c * 8 + data[at++] - 48
                        }
                    }
                }
            }
            text.write(c)
        }
    }

    private fun hex(): ByteArray {
        val digits = StringBuilder()
        at++
        while (data[at] != '>'.code.toByte()) data[at++].toInt().toChar().let { if (it.digitToIntOrNull(16) != null) digits.append(it) }
        at++
        if (digits.length % 2 == 1) digits.append('0')
        return ByteArray(digits.length / 2) { digits.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun dictionary(): String {
        at += 2
        while (true) {
            space()
            if (data[at] == '>'.code.toByte() && data[at + 1] == '>'.code.toByte()) break
            value()
        }
        at += 2
        return "<<>>"
    }

    /** Goes over a picture in the content. Its data has no length, so look for the end as PDFium does: EI between spaces. */
    private fun picture() {
        while (true) {
            space()
            val word = value()
            if (word is Operator && word.name == "ID") break
        }
        at++
        while (!(data[at] == 'E'.code.toByte() && data[at + 1] == 'I'.code.toByte() && data[at - 1].isSpace() && (at + 2 >= data.size || data[at + 2].isSpace()))) at++
        at += 2
    }
}
