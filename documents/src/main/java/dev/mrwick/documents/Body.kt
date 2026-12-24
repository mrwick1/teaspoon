package dev.mrwick.documents

import java.io.OutputStream

/** A piece of the file, as it is. All pieces together are the whole file. */
open class Piece(val bytes: ByteArray, val from: Int, val to: Int)

/** One paragraph. It never changes: an edit puts another one in its place. [box] is the list that it is in. */
class Par(bytes: ByteArray, from: Int, to: Int, val box: Box, val locked: Boolean, w: String) : Piece(bytes, from, to), Item {
    val shape: Shape
    /** The number or the bullet in front of it. */
    var label: String? = null

    init {
        val xml = Xml(bytes, from, to, w)
        while (xml.next() == Xml.Kind.TEXT) Unit
        var found = Shape.PLAIN
        if (!xml.empty) {
            while (xml.next() == Xml.Kind.TEXT) Unit
            if (xml.kind == Xml.Kind.OPEN && xml.name == "pPr") found = Shape.read(xml)
        }
        shape = found
    }
}

/** What the page view shows as one thing: a paragraph, or one row of a table. */
sealed interface Item

/** The paragraphs that belong together: those of one cell, or those outside of all tables. */
class Box(val row: Row?)

class Table {
    /** The widths of the columns in twentieths of a point. */
    val columns = ArrayList<Int>()
    /** How far the table is moved to the side on the screen. All its rows move together. */
    var scroll = 0
    var rightToLeft = false
}

class Row(val table: Table) : Item {
    val cells = ArrayList<Cell>()
    var before = 0 // Columns that the row leaves empty at its start.
}

class Cell(row: Row) {
    val box = Box(row)
    val pars = ArrayList<Par>()
    var columns = 1
    var back: Int? = null
    /** True if the cell above goes on here. */
    var goesOn = false
}

/** The main text of the document, in pieces. An edit changes only its own piece. */
class Body(xml: ByteArray, val styles: Styles, val lists: Lists) {
    val w = prefix(xml)
    val pieces = ArrayList<Piece>()
    val items = ArrayList<Item>()
    private val main = Box(null)

    class Edit(val old: List<Par>, val new: List<Par>, val number: Int)

    private val done = ArrayList<Edit>()
    private val undone = ArrayList<Edit>()
    val canUndo get() = done.isNotEmpty()
    val canRedo get() = undone.isNotEmpty()

    private var edits = 0

    /** Changes with each edit, so you can see if there is something to save. After Undo it is what it was before the edit. */
    val version get() = done.lastOrNull()?.number ?: 0

    init {
        read(xml)
        number()
    }

    private fun read(bytes: ByteArray) {
        val xml = Xml(bytes, w = w)
        var from = 0 // The start of the piece that we are in.
        var tables = 0
        var table = Table()
        var row: Row? = null
        var cell: Cell? = null
        var locked = 0 // More than 0 inside a tag where we do not touch anything.
        val open = ArrayList<String>()
        while (xml.next() != Xml.Kind.END) {
            if (xml.kind == Xml.Kind.CLOSE) {
                if (open.isEmpty() || open.removeAt(open.size - 1) != xml.name) throw BadFile()
                when (xml.name) {
                    "tbl" -> tables--
                    "tr" -> if (tables == 1) row = null
                    "tc" -> if (tables == 1) cell = null
                    "ins", "del", "moveTo", "moveFrom", "mc:AlternateContent" -> locked--
                }
                continue
            }
            if (xml.kind == Xml.Kind.TEXT) continue
            when (xml.name) {
                "p" -> {
                    val start = xml.start
                    if (start > from) pieces.add(Piece(bytes, from, start))
                    from = xml.skip()
                    val par = Par(bytes, start, from, cell?.box ?: main, locked > 0, w)
                    pieces.add(par)
                    if (cell != null) cell.pars.add(par) else items.add(par)
                    continue
                }
                "tbl" -> { if (!xml.empty && ++tables == 1) table = Table() }
                "bidiVisual" -> if (tables == 1) table.rightToLeft = Look.on(xml)
                "gridCol" -> if (tables == 1) table.columns.add(Look.number(xml.attr("w")) ?: 0)
                "tr" -> if (tables == 1) row = Row(table).also(items::add)
                "gridBefore" -> if (tables == 1) row?.before = Look.number(xml.attr("val")) ?: 0
                "tc" -> if (tables == 1) cell = row?.let { Cell(it).also(it.cells::add) }
                "gridSpan" -> if (tables == 1) cell?.columns = (Look.number(xml.attr("val")) ?: 1).coerceIn(1, 100)
                "vMerge" -> if (tables == 1) cell?.goesOn = xml.attr("val") != "restart"
                "shd" -> if (tables == 1 && open.lastOrNull() == "tcPr") cell?.back = Look.color(xml.attr("fill"))
                "sectPr", "tblPrChange", "tcPrChange", "trPrChange", "mc:Fallback" -> { xml.skip(); continue }
                "ins", "del", "moveTo", "moveFrom", "mc:AlternateContent" -> if (!xml.empty) locked++
            }
            if (!xml.empty) open.add(xml.name)
        }
        if (open.isNotEmpty()) throw BadFile()
        if (bytes.size > from) pieces.add(Piece(bytes, from, bytes.size))
    }

    /** Every paragraph, from the first one to the last. */
    val pars get() = pieces.asSequence().filterIsInstance<Par>()

    fun shape(par: Par): Shape = shape(par.shape)

    /** The shape of a paragraph with the direct properties [direct]: its style, then its list, then itself. */
    fun shape(direct: Shape): Shape {
        val style = styles.shape(direct.style)
        val list = direct.list ?: style.list
        val level = lists.level(list, direct.level ?: style.level ?: 0) ?: return style.with(direct)
        return (if (direct.list == null) level.shape.with(style) else style.with(level.shape)).with(direct)
    }

    /** Gives each paragraph in a list its number again. */
    private fun number() {
        val counter = lists.Counter()
        for (par in pars) {
            val style = styles.shape(par.shape.style)
            val list = par.shape.list ?: style.list
            par.label = if (list == null || list == "0") null else counter.next(list, par.shape.level ?: style.level ?: 0)
        }
    }

    fun new(para: Para, box: Box) = para.xml().let { Par(it, 0, it.size, box, false, w) }

    /** Puts [new] in the place of [old]. All are in the same box, one after the other. */
    fun edit(old: List<Par>, new: List<Par>) {
        val edit = Edit(old, new, ++edits)
        put(edit.old, edit.new)
        done.add(edit)
        undone.clear()
    }

    /** Returns the paragraphs that came back, or null. */
    fun undo(): Edit? = done.removeLastOrNull2()?.let { put(it.new, it.old); undone.add(it); Edit(it.new, it.old, it.number) }

    fun redo(): Edit? = undone.removeLastOrNull2()?.let { put(it.old, it.new); done.add(it); it }

    // removeLastOrNull of Kotlin is fine, but removeLast of a list does not exist on old phones. One name for both is a trap.
    private fun <T> ArrayList<T>.removeLastOrNull2() = if (isEmpty()) null else removeAt(size - 1)

    private fun put(old: List<Par>, new: List<Par>) {
        replace(pieces, old, new)
        val box = old[0].box
        if (box.row == null) replace(items, old, new) else replace(box.row.cells.first { it.box === box }.pars, old, new)
        if (old.size != new.size || old.zip(new).any { (a, b) -> a.shape != b.shape }) number()
        else old.zip(new).forEach { (a, b) -> b.label = a.label }
    }

    private fun <T> replace(list: MutableList<T>, old: List<T>, new: List<T>) {
        val at = list.indexOfFirst { it === old[0] }
        list.subList(at, at + old.size).clear()
        list.addAll(at, new)
    }

    /** The paragraph before [par], if you can put both together. */
    fun before(par: Par): Par? {
        val at = pieces.indexOfFirst { it === par }
        var before = at - 1
        // Some programs write each paragraph on its own line. The space between them has no meaning.
        while (before >= 0 && pieces[before].let { it !is Par && (it.from until it.to).all { i -> it.bytes[i] <= 32 } }) before--
        if (before != at - 1) {
            if (before < 0 || pieces[before] !is Par) return null
            pieces.subList(before + 1, at).clear()
        }
        return (pieces.getOrNull(before) as? Par)?.takeIf { it.box === par.box }
    }

    /** All pieces as they are now. Another thread can write them while you go on. */
    fun copy(): List<Piece> = ArrayList(pieces)

    companion object {
        fun write(pieces: List<Piece>, out: OutputStream) = pieces.forEach { out.write(it.bytes, it.from, it.to - it.from) }

        private val WORD = setOf("http://schemas.openxmlformats.org/wordprocessingml/2006/main", "http://purl.oclc.org/ooxml/wordprocessingml/main")

        /** Finds the prefix that the file uses for the tags of Word. */
        fun prefix(bytes: ByteArray): String {
            val xml = Xml(bytes)
            while (xml.next() != Xml.Kind.OPEN) if (xml.kind == Xml.Kind.END) throw BadFile()
            val open = xml.copy(xml.start, xml.stop)
            val found = Regex("xmlns(?::([\\w.-]+))?\\s*=\\s*[\"']([^\"']+)[\"']").findAll(open).filter { it.groupValues[2] in WORD }.map { it.groupValues[1] }.toList()
            return if ("w" in found) "w" else found.firstOrNull() ?: throw BadFile()
        }
    }
}
