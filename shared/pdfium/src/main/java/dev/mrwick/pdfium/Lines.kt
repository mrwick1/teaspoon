package dev.mrwick.pdfium

import android.graphics.RectF
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign

/** A line cannot get narrower than this. The first one is for a line of a paragraph, which can also stick out a little. */
private const val NARROW = 0.88f
private const val NARROWEST = 0.8f

/** The look of a line, to write it again in a font of the phone. [size] is in points, and [baseline] is where the letters stand. */
class Look(val serif: Boolean, val mono: Boolean, val bold: Boolean, val italic: Boolean, val size: Float, val color: Int, val baseline: Float, val left: Float, val right: Float, val turns: Int)

/** What a new text for a line needs. */
internal sealed interface Change {
    /** [from] and [to] are the ends of the new line. */
    class Edits(val list: List<TextEdit>, val from: Double, val to: Double) : Change

    /** The font of the line does not have all letters. */
    object NoLetter : Change
    object TooLong : Change
}

/** One text operator with its letters. [unit] is how far 1 of its own units goes along the line. */
internal class Piece(val show: Int, val from: Show, val numbers: DoubleArray, val name: String) {
    val font = numbers[7].toInt()
    val size = numbers[6]
    private val long = hypot(numbers[0], numbers[1])
    val unit = long * sign(size)
    val along = doubleArrayOf(numbers[0] / unit, numbers[1] / unit)
    val high = hypot(numbers[2], numbers[3]) * abs(size) // The size of the letters on the page.
    val start = numbers[4] * along[0] + numbers[5] * along[1]
    val across = -numbers[4] * along[1] + numbers[5] * along[0]
    val lead = from.items.takeWhile { it !is ByteArray || it.isEmpty() }.numbers()
    val tail = from.items.takeLastWhile { it !is ByteArray || it.isEmpty() }.numbers()
    val seen = numbers[12].toInt() !in listOf(3, 7) && long > 0 && size != 0.0 && numbers[11].toLong() ushr 24 != 0L
    var cells = emptyList<Cell>()
    var step = 0

    private fun List<Any>.numbers() = sumOf { (it as? Float ?: 0f).toDouble() }

    /** After a letter of one byte with the code 32, there can be more space. */
    fun space(code: ByteArray) = (from.letterSpace + if (code.size == 1 && code[0].toInt() == 32) from.wordSpace else 0f).toDouble()
}

/** A letter on the page, or a gap that looks like a space and has no [code]. [at] and [wide] are in points along the line. */
internal class Cell(val piece: Piece, val code: ByteArray?, val text: String, var at: Double, var wide: Double)

/** Text next to each other on a page. [box] is in points from the top left corner. */
class Line internal constructor(private val letters: List<Cell>, private val page: Lines) {
    val text = letters.joinToString("") { it.text }
    private val main = letters.filter { it.code != null }.groupBy { it.piece }.maxBy { it.value.size }.key
    internal val start = letters.first().at
    internal val end = letters.last().run { at + wide }
    internal val high = letters.maxOf { it.piece.high }
    internal val across = main.across
    internal val along get() = main.along
    val box: RectF = area(start, max(end, start + 0.3 * high)) // A file can say that a letter has no width.

    /** The part of the page between two places along this line. */
    internal fun area(from: Double, to: Double, above: Double = 1.05, below: Double = 0.35): RectF {
        val up = across - above * high
        val down = across + below * high
        fun x(s: Double, t: Double) = (s * along[0] - t * along[1]).toFloat()
        fun y(s: Double, t: Double) = (s * along[1] + t * along[0]).toFloat()
        val xs = listOf(x(from, up), x(to, up), x(from, down), x(to, down))
        val ys = listOf(y(from, up), y(to, up), y(from, down), y(to, down))
        return RectF(xs.min(), ys.min(), xs.max(), ys.max())
    }

    /** Null for a line that is not level on some side of the page. */
    val look: Look? get() {
        val turns = (0..3).find { abs(along[0] - listOf(1, 0, -1, 0)[it]) < 0.01 && abs(along[1] - listOf(0, 1, 0, -1)[it]) < 0.01 } ?: return null
        val flags = main.numbers[10].toInt()
        val name = main.name.lowercase()
        fun has(vararg words: String) = words.any { it in name }
        val mono = flags and 1 != 0 || has("courier", "mono", "consol")
        return Look(
            serif = !mono && !has("arial", "helvetica", "sans") && (flags and 2 != 0 || has("times", "serif", "roman", "georgia", "garamond", "cambria", "cmr")),
            mono, bold = flags and (1 shl 18) != 0 || has("bold", "black", "heavy", "semibold"), italic = flags and 64 != 0 || has("italic", "oblique"),
            main.high.toFloat(), main.numbers[11].toLong().toInt(), across.toFloat(), start.toFloat(), end.toFloat(), turns,
        )
    }

    /** What to change so that the line has no letters. */
    internal fun clear() = write(letters.toSet(), emptyList(), null) { it.at }

    /** [free] says how far the line can go on, to the left and to the right. */
    internal fun change(new: String, free: Pair<Double, Double>): Change {
        var before = 0
        var same = 0
        while (before < letters.size && new.startsWith(letters[before].text, same)) same += letters[before++].text.length
        var after = letters.size
        var end = new.length
        while (after > before && end - letters[after - 1].text.length >= same && new.startsWith(letters[after - 1].text, end - letters[after - 1].text.length)) end -= letters[--after].text.length
        val gone = letters.subList(before, after)
        // The new letters look as those that they replace, or as the letter before them.
        val host = (gone + letters.take(before).asReversed() + letters.drop(after)).first { it.code != null }.piece
        val added = ArrayList<Cell>()
        var at = letters.getOrNull(before)?.at ?: this.end
        val from = at
        new.substring(same, end).codePoints().toArray().forEach { letter ->
            val cell = page.cell(host, String(Character.toChars(letter))) ?: return Change.NoLetter
            cell.at = at
            at += cell.wide
            added += cell
        }
        val step = at - (gone.lastOrNull()?.run { this.at + wide } ?: from)
        val later = letters.drop(after).toSet()
        val wide = this.end + step - start
        // From an earlier change, the line can be narrow already.
        val most = 1.0 / letters.minOf { page.squeeze(it.piece.show) }
        val align = page.align(this)
        fun room(left: Double, right: Double) = when (align) {
            Align.LEFT -> right - start
            Align.RIGHT -> this.end - left
            Align.MIDDLE -> 2 * min((start + this.end) / 2 - left, right - (start + this.end) / 2)
        }.coerceAtLeast(this.end - start) / wide
        val soft = if (align == Align.LEFT) room(free.first, min(free.second, page.right(this))) else room(free.first, free.second)
        val part = when {
            wide <= 0 -> 1.0
            soft >= NARROW -> min(most, soft)
            else -> min(NARROW.toDouble(), room(free.first, free.second))
        }.let { if (abs(it - 1) < 0.002) 1.0 else it }
        if (part < NARROWEST) return Change.TooLong
        // Letters next to this line can be in the same operator, and then ours cannot get narrow. The line can stick out a little.
        for (narrow in if (part in 0.96..1.0) listOf(part, 1.0) else listOf(part)) {
            val first = when (align) {
                Align.LEFT -> start
                Align.RIGHT -> this.end - wide * narrow
                Align.MIDDLE -> (start + this.end - wide * narrow) / 2
            }
            val edits = write(gone.toSet(), added, letters.getOrNull(before - 1), narrow) { first + (it.at + (if (it in later) step else 0.0) - start) * narrow }
            if (edits != null) return Change.Edits(edits, first, first + wide * narrow)
        }
        return Change.TooLong
    }

    /**
     * Writes the operators of this line without the letters [gone] and with the letters [added], which come after [before] or
     * in place of [gone]. [place] gives the new place of each letter. Returns null if letters next to the line would get narrow.
     */
    private fun write(gone: Set<Cell>, added: List<Cell>, before: Cell?, part: Double = 1.0, place: (Cell) -> Double): List<TextEdit>? {
        val mine = letters.toSet()
        val host = added.firstOrNull()?.piece
        val edits = ArrayList<TextEdit>()
        for (piece in letters.filter { it.code != null }.map { it.piece }.distinct()) {
            val cells = ArrayList(piece.cells.filter { it !in gone })
            if (piece == host) {
                val first = piece.cells.indexOfFirst { it in gone }
                val place = when {
                    first >= 0 -> first
                    before != null && before.piece == piece && before in piece.cells -> piece.cells.indexOf(before) + 1
                    // The letter before is a gap or is in another operator.
                    else -> piece.cells.count { it in mine && it.at < added[0].at - 0.001 }.let { n -> piece.cells.indexOfFirst { it in mine } + n }
                }
                cells.addAll(min(place, cells.size), added.filter { it.code != null })
            }
            if (part != 1.0 && piece.cells.any { it !in mine }) return null
            val array = page.array(piece, cells, part) { if (it in mine || it in added) place(it) else it.at }
            if (part == 1.0 && cells == piece.cells && cells.all { it !in mine || abs(place(it) - it.at) < 0.001 }) continue
            for (show in listOf(piece.show) + page.twins(piece)) edits += TextEdit(show, array, (page.squeeze(show) * part).toFloat())
        }
        return edits
    }
}

internal enum class Align { LEFT, RIGHT, MIDDLE }

/**
 * Finds the lines of text on page [index] of [doc] that we can change. [content] is that of the same page, and [edits] are
 * the changes that it has already.
 */
internal class Lines(doc: Long, index: Int, private val content: Content, private val edits: List<TextEdit>) {
    /** What we know of a letter in a font. [wide] is for a font of size 1. */
    private class Glyph(val code: ByteArray, val wide: Double)

    private val glyphs = HashMap<Int, HashMap<String, Glyph>>() // By the number of the font.
    private val pieces: List<Piece>
    private val lost = ArrayList<Piece>() // We see it on the page but cannot say what it is.
    private val gaps = HashSet<Cell>() // PDFium sees a space before these.
    val all: List<Line>
    private val widths = { from: List<Piece>, letters: IntArray -> Pdfium.widths(doc, index, IntArray(from.size) { pieces.indexOf(from[it]) }, letters) }

    init {
        val found = Pdfium.pieces(doc, index)
        val shows = content.shows.withIndex().filter { !it.value.isEmpty }
        val numbers = found?.get(2) as? DoubleArray ?: DoubleArray(0)
        if (found == null) pieces = emptyList()
        else {
            if (shows.size != numbers.size / SIZE) throw CannotChange("${shows.size} operators and ${numbers.size / SIZE} pieces")
            val names = found[3] as Array<*>
            pieces = shows.mapIndexed { i, (show, from) -> numbers.copyOfRange(i * SIZE, i * SIZE + SIZE).let { Piece(show, from, it, names[it[7].toInt()] as String) } }
            read(found[0] as IntArray, found[1] as DoubleArray)
        }
        all = lines()
    }

    private class Letter(val text: String, val x: Double, val gap: Boolean)

    private fun read(letters: IntArray, places: DoubleArray) {
        val of = HashMap<Piece, ArrayList<Letter>>()
        val bad = HashSet<Piece>()
        for (i in 0 until letters.size / 3) {
            val piece = pieces[letters[i * 3 + 1]]
            if (!piece.seen) continue
            val along = places[i * 2] * piece.along[0] + places[i * 2 + 1] * piece.along[1]
            val across = -places[i * 2] * piece.along[1] + places[i * 2 + 1] * piece.along[0]
            if (abs(across - piece.across) > 0.05 * piece.high) bad += piece // It goes down the page.
            val text = when (val c = letters[i * 3]) {
                0, 2, 0xFFFE -> "-" // PDFium does this to a hyphen at the end of a line.
                in 1..31, 0xA0 -> " "
                else -> if (Character.isValidCodePoint(c)) String(Character.toChars(c)) else "\uFFFD"
            }
            of.getOrPut(piece) { ArrayList() } += Letter(text, along, letters[i * 3 + 2] == 1)
        }
        val hard = ArrayList<Piece>()
        for ((piece, list) in of) {
            if (piece in bad) continue
            // Some letters are one shape, such as "fi".
            val joined = ArrayList<Letter>()
            for (it in list) {
                val last = joined.lastOrNull()
                if (last != null && abs(last.x - it.x) < 0.001 * piece.high) joined[joined.size - 1] = Letter(last.text + it.text, last.x, last.gap) else joined += it
            }
            val bytes = piece.from.items.sumOf { (it as? ByteArray)?.size ?: 0 }
            val (step, right) = listOf(1 to list, 2 to list, 1 to joined, 2 to joined).find { (step, them) -> them.size * step == bytes } ?: run { hard += piece; null } ?: continue
            piece.step = step
            fill(piece, right)
        }
        // PDFium leaves out some letters, such as the second of two spaces. We know most codes by now.
        for (piece in hard) {
            val font = glyphs[piece.font]
            val step = pieces.find { it.font == piece.font && it.step > 0 }?.step
            if (font == null || step == null) continue
            val names = font.entries.associate { (text, it) -> it.code.asList() to text }
            val codes = codes(piece, step).map { (code) -> names[code.asList()] }
            val list = of.getValue(piece)
            var next = 0
            val right = ArrayList<Letter>()
            for (name in codes) {
                if (name == null) break
                if (list.size - next >= name.length && (0 until name.length).joinToString("") { list[next + it].text } == name) {
                    right += list[next]
                    next += name.length
                } else if (name == " " && right.isNotEmpty()) right += Letter(name, Double.NaN, false)
                else break
            }
            if (right.size != codes.size || next != list.size) continue
            piece.step = step
            fill(piece, right.mapIndexed { i, it -> Letter(codes[i]!!, it.x, it.gap) })
        }
        // The font tells the width of a letter if no letter comes after it.
        val last = pieces.mapNotNull { piece -> piece.cells.lastOrNull() }
        val wide = widths(last.map { it.piece }, IntArray(last.size) { last[it].text.codePointAt(0) })
        last.forEachIndexed { i, cell ->
            val known = glyphs[cell.piece.font]?.get(cell.text)?.takeIf { it.code.contentEquals(cell.code) }?.wide
            cell.wide = cell.piece.run { ((known ?: (wide[i] / 1000.0)) * size + space(cell.code!!)) * unit }
            if (known == null) learn(cell)
        }
        lost += pieces.filter { it.seen && it.cells.isEmpty() && !it.isBlank() }
    }

    /** PDFium leaves out a piece that has only spaces. The code 3 is a space in fonts that keep the numbers of their shapes. */
    private fun Piece.isBlank() = from.items.filterIsInstance<ByteArray>().all { codes ->
        val space = glyphs[font]?.get(" ")?.code
        codes.all { it.toInt() == 32 } || codes.size % 2 == 0 && codes.indices.all { codes[it].toInt() == if (it % 2 == 0) 0 else 3 } ||
            space != null && codes.size % space.size == 0 && codes.indices.all { codes[it] == space[it % space.size] }
    }

    /** The codes of a piece, each with the sum of the numbers before it. */
    private fun codes(piece: Piece, step: Int): List<Pair<ByteArray, Double>> {
        val list = ArrayList<Pair<ByteArray, Double>>()
        var kern = 0.0
        var code = ByteArray(0)
        for (item in piece.from.items) if (item is ByteArray) for (byte in item) {
            code += byte
            if (code.size < step) continue
            list += code to kern
            code = ByteArray(0)
            kern = 0.0
        } else kern += (item as Float).toDouble()
        return list
    }

    private fun fill(piece: Piece, letters: List<Letter>) {
        val cells = ArrayList<Cell>()
        codes(piece, piece.step).zip(letters) { (code, kern), it ->
            val back = kern / 1000 * piece.size * piece.unit
            val before = cells.lastOrNull()
            if (it.x.isNaN()) before!!.wide = piece.run { (glyphs[font]!![before.text]!!.wide * size + space(before.code!!)) * unit }
            val at = if (it.x.isNaN()) before!!.run { at + wide } - back else it.x
            before?.wide = at + back - before!!.at
            before?.let(::learn)
            cells += Cell(piece, code, it.text, at, 0.0)
            if (it.gap) gaps += cells.last()
        }
        piece.cells = cells
    }

    private fun learn(cell: Cell) = cell.run { glyphs.getOrPut(piece.font) { HashMap() }.getOrPut(text) { Glyph(code!!, (wide / piece.unit - piece.space(code)) / piece.size) } }

    /** A new letter in the font of [piece], or null if the font may not have it. */
    fun cell(piece: Piece, text: String): Cell? {
        val font = glyphs[piece.font].orEmpty()
        val glyph = (listOf(text) + alike.filter { text in it }.flatten()).firstNotNullOfOrNull(font::get) ?: whole(piece, text)
        if (glyph != null) return Cell(piece, glyph.code, text, 0.0, ((glyph.wide * piece.size) + piece.space(glyph.code)) * piece.unit)
        return if (text == " ") Cell(piece, null, text, 0.0, 0.25 * piece.high) else null
    }

    /** If the PDF has all of a font, or none of it, a letter without accents has its usual code. */
    private fun whole(piece: Piece, text: String): Glyph? {
        val font = glyphs[piece.font].orEmpty().filter { it.key.length == 1 && it.key[0] in '!'..'~' }
        if (piece.step != 1 || part.containsMatchIn(piece.name) || text[0] !in ' '..'~' || font.size < 3 || font.any { it.value.code[0].toInt() != it.key[0].code }) return null
        val wide = widths(listOf(piece), intArrayOf(text[0].code))[0]
        return if (wide > 0) Glyph(byteArrayOf(text[0].code.toByte()), wide / 1000.0) else null
    }

    /** What the operator of [piece] shows for these [cells], which get their place from [place] and are [part] as wide. It ends where it did. */
    fun array(piece: Piece, cells: List<Cell>, part: Double, place: (Cell) -> Double): String {
        val out = StringBuilder()
        var pen = piece.start + piece.lead / 1000 * piece.size * piece.unit
        fun go(to: Double) {
            val number = (pen - to) * 1000 / (piece.size * piece.unit * part)
            if (abs(number) < 0.05) return
            out.append(String.format(Locale.ROOT, "%.2f ", number))
            pen = to
        }
        for (cell in cells) {
            go(place(cell))
            cell.code!!.joinTo(out, "", "<", ">") { "%02X".format(Locale.ROOT, it) }
            pen += cell.wide * part
        }
        // The next operator can start where this one ends.
        if (content.shows.getOrNull(piece.show + 1)?.goesOn == true) go(piece.cells.last().run { at + wide } - piece.tail / 1000 * piece.size * piece.unit)
        return out.toString().replace("><", "")
    }

    /** Some files write a line twice to make it bold. The other operators must stay the same as this one. */
    fun twins(piece: Piece) = lost.filter { it.isTwin(piece) }.map { it.show }

    private fun Piece.isTwin(other: Piece) = font == other.font && from.items.same(other.from.items) && hypot(numbers[4] - other.numbers[4], numbers[5] - other.numbers[5]) < 0.15 * high

    private fun List<Any>.same(other: List<Any>) = size == other.size && zip(other).all { (a, b) -> if (a is ByteArray) b is ByteArray && a.contentEquals(b) else a == b }

    /** How narrow the letters of an operator are after the [edits]. */
    fun squeeze(show: Int) = edits.find { it.show == show }?.squeeze ?: 1f

    // Lines

    private fun lines(): List<Line> {
        val lines = ArrayList<Pair<Piece, ArrayList<Cell>>>()
        // The biggest letters say where a line is. Small ones can be above or below it.
        for (piece in pieces.filter { it.cells.isNotEmpty() }.sortedByDescending { it.high }) {
            val line = lines.find { (it) -> abs(it.along[0] - piece.along[0]) + abs(it.along[1] - piece.along[1]) < 0.02 && abs(it.across - piece.across) < 0.75 * piece.high }
            if (line != null) line.second += piece.cells else lines += piece to ArrayList(piece.cells)
        }
        return lines.flatMap { (_, cells) ->
            cells.sortBy { it.at }
            val parts = arrayListOf(arrayListOf(cells[0]))
            for ((last, cell) in cells.zipWithNext()) {
                val gap = cell.at - last.at - last.wide
                val high = max(last.piece.high, cell.piece.high)
                if (gap > 1.2 * high) parts += ArrayList<Cell>()
                else if (last.text != " " && cell.text != " " && (gap > 0.25 * high || gap > 0.1 * high && cell in gaps)) parts.last() += Cell(last.piece, null, " ", last.at + last.wide, gap)
                parts.last() += cell
            }
            parts
        }.mapNotNull { cells ->
            while (cells.lastOrNull()?.text == " ") cells.removeAt(cells.size - 1)
            while (cells.firstOrNull()?.text == " ") cells.removeAt(0)
            if (cells.isEmpty()) null else Line(cells, this)
        }.filter(::canChange)
    }

    private fun canChange(line: Line): Boolean {
        // A row of dots or lines is a place to write on.
        if (line.text.none(Char::isLetterOrDigit)) return false
        // We cannot join these letters as they must be.
        if (line.text.any { it in '\u0590'..'\u10FF' || it in '\u1780'..'\u18AF' || it in '\uFB1D'..'\uFDFF' || it in '\uFE70'..'\uFEFE' || it == '\uFFFD' }) return false
        return lost.none { lost -> pieces.none { lost.isTwin(it) && it.cells.isNotEmpty() } && RectF.intersects(line.box, RectF(lost.numbers[4].toFloat(), lost.numbers[5].toFloat() - 0.1f, lost.numbers[4].toFloat() + 0.1f, lost.numbers[5].toFloat())) }
    }

    /** What the edges of [line] have in common with other lines says what stays in place when it gets longer. */
    fun align(line: Line): Align {
        val others = all.filter { it !== line && it.isLevelWith(line) }
        val near = 0.1 * line.high
        val left = others.count { abs(it.start - line.start) < near }
        val right = others.count { abs(it.end - line.end) < near }
        val middle = others.count { abs(it.start + it.end - line.start - line.end) < 2 * near }
        return if (right > left && right >= middle) Align.RIGHT else if (middle > left) Align.MIDDLE else Align.LEFT
    }

    private fun Line.isLevelWith(line: Line) = abs(along[0] - line.along[0]) + abs(along[1] - line.along[1]) < 0.02

    /** Where the paragraph of [line] ends on the right. */
    fun right(line: Line) = all.filter { it.isLevelWith(line) && abs(it.start - line.start) < 0.1 * line.high && abs(it.across - line.across) < 2 * line.high && abs(it.high - line.high) < 0.1 * line.high }
        .let { near -> if (near.size < 2) Double.MAX_VALUE else near.maxOf { it.end } }

    private companion object {
        const val SIZE = 13
        val part = Regex("^[A-Z]{6}\\+")
        val alike = listOf(listOf("'", "’"), listOf("\"", "”", "“"), listOf("-", "‐", "–"), listOf("–", "-"))
    }
}
