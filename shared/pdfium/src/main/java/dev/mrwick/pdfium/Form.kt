package dev.mrwick.pdfium

import android.graphics.RectF
import java.nio.charset.Charset

/**
 * A box of a form that you can fill in. [index] is its number on the page, and [box] is its place from 0 to 1
 * across the page. A text has at most [most] letters, or 0 if there is no limit. [label] says what to fill in. If the form does not say it, it is a guess
 * from the words next to the box, or empty.
 */
class Field(val index: Int, val kind: Kind, private val flags: Int, val box: RectF, val label: String, val value: String, val on: Boolean, val options: List<Option>, val most: Int) {
    // In the order of the numbers of PDFium, from 2.
    enum class Kind { TICK, ONE_OF, CHOICE, LIST, TEXT, SIGNATURE }

    class Option(val text: String, val on: Boolean)

    val manyLines get() = kind == Kind.TEXT && flags and (1 shl 12) != 0
    val secret get() = kind == Kind.TEXT && flags and (1 shl 13) != 0

    /** You can also write something that is not in [options]. */
    val open get() = kind == Kind.CHOICE && flags and (1 shl 18) != 0
    val many get() = kind == Kind.LIST && flags and (1 shl 21) != 0
}

/** What you filled in on page [page]. Later answers win. Make one with [Field.write], [Field.tick], [Field.choose] or [Field.clear]. */
data class Answer(val page: Int, val field: Int, val value: String)

fun Field.write(page: Int, text: String) = Answer(page, index, "t$text")
fun Field.tick(page: Int, on: Boolean) = Answer(page, index, if (on) "c1" else "c0")
fun Field.choose(page: Int, options: Set<Int>) = Answer(page, index, "i" + this.options.indices.joinToString("") { if (it in options) "1" else "0" })

/** Makes the box empty and clear, so that it does not cover what you put on the page there. */
fun Field.clear(page: Int) = Answer(page, index, "x")

/**
 * PDFium does not put the letters of a font in the file. Another app has the letters of Western Europe, but it can show
 * all others as empty squares. If this is false, put the text on the page and [clear] the box.
 */
fun canWrite(text: String) = Charset.forName("windows-1252").newEncoder().canEncode(text)

/** Words that are printed near a box. They can start in the middle of a word or a line, and dots can lead to the box. */
private fun String.fromPaper(tick: Boolean): String {
    val lines = replace(Regex("([.·…_]\\s*){3,}|(\\s\\.){2,}"), " ").lines().map { it.trim(' ', '$', '.', '}', '{') }.filter { it.length > 1 }
    var text = if (tick) lines.joinToString(" ") else lines.lastOrNull().orEmpty()
    if (!tick && text.firstOrNull()?.isLowerCase() == true) text = text.substringAfter(' ')
    return if (text.length <= 60) text else if (tick) text.take(60).substringBeforeLast(' ') else text.takeLast(60).substringAfter(' ')
}

fun Pdfium.fields(doc: Long, index: Int): List<Field> = fieldTexts(doc, index).filterNotNull().chunked(5) { (numbers, name, label, value, options) ->
    val n = numbers.split(' ').map { it.toInt() }
    Field(
        n[0], Field.Kind.entries[n[1] - 2], n[2], RectF(n[4] / 1e6f, n[5] / 1e6f, n[6] / 1e6f, n[7] / 1e6f),
        // Many names are only for computers, such as "f1_01[0]".
        (if (n[9] == 1) label.fromPaper(tick = n[1] < 4) else label.trim()).ifEmpty { name.substringAfterLast('.').takeIf { it.length > 2 && it.all { c -> c.isLetter() || c == ' ' } }.orEmpty() },
        value.replace("\r\n", "\n").replace('\r', '\n'), n[3] == 1, options.split('\u0000').dropLast(1).map { Field.Option(it.drop(1), it[0] == '1') }, n[8],
    )
}.filter { !it.box.isEmpty } // A signature that nobody can see has no size.

/** Fills in the form. The document forgets all older answers first. Returns false if there is no memory for it. */
fun Pdfium.fill(doc: Long, answers: List<Answer>) =
    fill(doc, IntArray(answers.size) { answers[it].page }, IntArray(answers.size) { answers[it].field }, Array(answers.size) { answers[it].value })
