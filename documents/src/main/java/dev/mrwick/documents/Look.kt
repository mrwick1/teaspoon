package dev.mrwick.documents

/** How text looks. Null means that this level does not say it, so the level above decides. [size] is in half points. */
data class Look(
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val underline: Boolean? = null,
    val strike: Boolean? = null,
    val hidden: Boolean? = null,
    val size: Int? = null,
    val color: Int? = null,
    val back: Int? = null,
    val raised: Int? = null, // 1 for above the line, -1 for below it.
    val style: String? = null,
) {
    /** This look, with [other] on top. */
    fun with(other: Look) = if (this == PLAIN) other else if (other == PLAIN) this else Look(
        other.bold ?: bold, other.italic ?: italic, other.underline ?: underline, other.strike ?: strike, other.hidden ?: hidden,
        other.size ?: size, other.color ?: color, other.back ?: back, other.raised ?: raised, other.style ?: style,
    )

    companion object {
        val PLAIN = Look()
        /** Black or white, whatever you can read. Word calls it "auto". */
        const val AUTO = 0

        /** Reads the open tag `w:rPr`. */
        fun read(xml: Xml): Look {
            var look = PLAIN
            xml.children {
                look = when (it) {
                    "b" -> look.copy(bold = on(xml))
                    "i" -> look.copy(italic = on(xml))
                    "u" -> look.copy(underline = xml.attr("val").let { v -> v != null && v != "none" })
                    "strike", "dstrike" -> look.copy(strike = on(xml))
                    "vanish" -> look.copy(hidden = on(xml))
                    "sz" -> look.copy(size = number(xml.attr("val"))?.takeIf { v -> v in 2..3276 })
                    "color" -> look.copy(color = color(xml.attr("val")))
                    "highlight" -> look.copy(back = MARKERS[xml.attr("val")] ?: AUTO)
                    "shd" -> look.copy(back = look.back?.takeIf { v -> v != AUTO } ?: color(xml.attr("fill")))
                    "vertAlign" -> look.copy(raised = when (xml.attr("val")) { "superscript" -> 1; "subscript" -> -1; else -> 0 })
                    "rStyle" -> look.copy(style = xml.attr("val"))
                    else -> look
                }
                xml.skip()
            }
            return look
        }

        fun on(xml: Xml) = xml.attr("val").let { it == null || it == "1" || it == "true" || it == "on" }

        /** Some programs write "24.0". */
        fun number(text: String?) = text?.toDoubleOrNull()?.toInt()

        fun color(text: String?) = when {
            text == null -> null
            text.length == 6 -> text.toIntOrNull(16)?.let { it or (0xFF shl 24) } ?: AUTO
            else -> AUTO
        }

        private val MARKERS = mapOf(
            "yellow" to 0xFFFF00, "green" to 0x00FF00, "cyan" to 0x00FFFF, "magenta" to 0xFF00FF, "blue" to 0x0000FF, "red" to 0xFF0000,
            "darkBlue" to 0x000080, "darkCyan" to 0x008080, "darkGreen" to 0x008000, "darkMagenta" to 0x800080, "darkRed" to 0x800000,
            "darkYellow" to 0x808000, "darkGray" to 0x808080, "lightGray" to 0xC0C0C0, "black" to 0x000000, "white" to 0xFFFFFF,
        ).mapValues { it.value or (0xFF shl 24) }
    }
}

enum class Side { START, CENTER, END }

/** How a paragraph looks. The lengths are in twentieths of a point. */
data class Shape(
    val style: String? = null,
    val side: Side? = null,
    val start: Int? = null,
    val end: Int? = null,
    val first: Int? = null,
    val before: Int? = null,
    val after: Int? = null,
    val rightToLeft: Boolean? = null,
    val back: Int? = null,
    val outline: Int? = null, // 0 is the highest heading, and 9 is normal text.
    val list: String? = null,
    val level: Int? = null,
) {
    fun with(other: Shape) = if (other == PLAIN) this else Shape(
        other.style ?: style, other.side ?: side, other.start ?: start, other.end ?: end, other.first ?: first, other.before ?: before,
        other.after ?: after, other.rightToLeft ?: rightToLeft, other.back ?: back, other.outline ?: outline, other.list ?: list, other.level ?: level,
    )

    companion object {
        val PLAIN = Shape()

        /** Reads the open tag `w:pPr`. [section] is called if a section of the document ends here. */
        fun read(xml: Xml, section: () -> Unit = {}): Shape {
            var shape = PLAIN
            xml.children {
                when (it) {
                    "pStyle" -> shape = shape.copy(style = xml.attr("val"))
                    "jc" -> shape = shape.copy(side = when (xml.attr("val")) { "center" -> Side.CENTER; "right", "end" -> Side.END; else -> Side.START })
                    "ind" -> {
                        fun length(vararg names: String) = names.firstNotNullOfOrNull { name -> Look.number(xml.attr(name)) }
                        shape = shape.copy(
                            start = length("start", "left") ?: shape.start, end = length("end", "right") ?: shape.end,
                            first = length("hanging")?.let { v -> -v } ?: length("firstLine") ?: shape.first,
                        )
                    }
                    "spacing" -> shape = shape.copy(before = Look.number(xml.attr("before")) ?: shape.before, after = Look.number(xml.attr("after")) ?: shape.after)
                    "bidi" -> shape = shape.copy(rightToLeft = Look.on(xml))
                    "shd" -> shape = shape.copy(back = Look.color(xml.attr("fill")))
                    "outlineLvl" -> shape = shape.copy(outline = Look.number(xml.attr("val")))
                    "numPr" -> {
                        xml.children { part ->
                            if (part == "numId") shape = shape.copy(list = xml.attr("val"))
                            if (part == "ilvl") shape = shape.copy(level = Look.number(xml.attr("val")))
                            xml.skip()
                        }
                        return@children
                    }
                    "sectPr" -> section()
                }
                xml.skip()
            }
            return shape
        }
    }
}

/** The named styles of the document, such as "Heading 1". */
class Styles(styles: ByteArray?, w: String) {
    private class Style(val based: String?, val shape: Shape, val look: Look)

    private val all = HashMap<String, Style>()
    private var normal: String? = null
    private var shape = Shape.PLAIN
    private var look = Look.PLAIN
    private val shapes = HashMap<String?, Shape>()
    private val looks = HashMap<String?, Look>()

    init {
        if (styles != null) read(Xml(styles, w = w))
    }

    /** The size of normal text in half points. All other sizes are compared with it. */
    val size = look(null).size ?: 20

    private fun read(xml: Xml) {
        while (xml.next() != Xml.Kind.END) if (xml.kind == Xml.Kind.OPEN) when (xml.name) {
            "docDefaults" -> while (xml.next() != Xml.Kind.CLOSE || xml.name != "docDefaults") {
                if (xml.kind == Xml.Kind.END) return
                if (xml.kind == Xml.Kind.OPEN && xml.name == "rPr") look = Look.read(xml)
                if (xml.kind == Xml.Kind.OPEN && xml.name == "pPr") shape = Shape.read(xml)
            }
            "style" -> style(xml)
            "latentStyles" -> xml.skip()
        }
    }

    private fun style(xml: Xml) {
        val id = xml.attr("styleId")
        if (xml.attr("type") == "paragraph" && xml.attr("default").let { it == "1" || it == "true" }) normal = id
        var based: String? = null
        var name = ""
        var shape = Shape.PLAIN
        var look = Look.PLAIN
        xml.children {
            when (it) {
                "name" -> name = xml.attr("val").orEmpty()
                "basedOn" -> based = xml.attr("val")
                "pPr" -> { shape = Shape.read(xml); return@children }
                "rPr" -> { look = Look.read(xml).copy(style = null); return@children }
            }
            xml.skip()
        }
        // Not every program writes the level of a heading. The name says it too, and it is English in every language of Word.
        if (shape.outline == null) HEADING.matchEntire(name)?.let { shape = shape.copy(outline = it.groupValues[1].toInt() - 1) }
        if (name.equals("title", true) && shape.outline == null) shape = shape.copy(outline = 0)
        if (id != null) all[id] = Style(based, shape, look)
    }

    private fun chain(id: String?): List<Style> {
        val chain = ArrayList<Style>()
        var at = all[id]
        while (at != null && at !in chain) { // A damaged file can go in a circle.
            chain.add(at)
            at = all[at.based]
        }
        return chain.asReversed()
    }

    /** The shape of a paragraph with the style [id]. Null is the normal style. */
    @Synchronized
    fun shape(id: String?): Shape = shapes.getOrPut(id) { chain(id.takeIf { it in all } ?: normal).fold(shape) { a, b -> a.with(b.shape) } }

    /** The look of the text in a paragraph with the style [id]. */
    @Synchronized
    fun look(id: String?): Look = looks.getOrPut(id) { chain(id.takeIf { it in all } ?: normal).fold(look) { a, b -> a.with(b.look) } }

    /** The look of text that has the text style [id], such as "Strong". */
    fun text(id: String?): Look = if (id == null) Look.PLAIN else chain(id).fold(Look.PLAIN) { a, b -> a.with(b.look) }

    private companion object {
        val HEADING = Regex("heading ([1-9])", RegexOption.IGNORE_CASE)
    }
}

/** The numbers and bullets of lists. */
class Lists(numbering: ByteArray?, w: String) {
    class Level(val start: Int, val format: String, val text: String, val shape: Shape)

    private class Num(val abstract: String?, val starts: Map<Int, Int>, val levels: Map<Int, Level>)

    private val abstracts = HashMap<String, Map<Int, Level>>()
    private val nums = HashMap<String, Num>()

    init {
        if (numbering != null) {
            val xml = Xml(numbering, w = w)
            while (xml.next() != Xml.Kind.END) if (xml.kind == Xml.Kind.OPEN) when (xml.name) {
                "abstractNum" -> {
                    val id = xml.attr("abstractNumId").orEmpty()
                    val levels = HashMap<Int, Level>()
                    xml.children { if (it == "lvl") level(xml, levels) else xml.skip() }
                    abstracts[id] = levels
                }
                "num" -> {
                    val id = xml.attr("numId").orEmpty()
                    var abstract: String? = null
                    val starts = HashMap<Int, Int>()
                    val levels = HashMap<Int, Level>()
                    xml.children {
                        if (it == "abstractNumId") abstract = xml.attr("val")
                        if (it == "lvlOverride") {
                            val at = Look.number(xml.attr("ilvl")) ?: 0
                            xml.children { part ->
                                if (part == "lvl") level(xml, levels)
                                else {
                                    if (part == "startOverride") Look.number(xml.attr("val"))?.let { v -> starts[at] = v }
                                    xml.skip()
                                }
                            }
                        } else xml.skip()
                    }
                    nums[id] = Num(abstract, starts, levels)
                }
            }
        }
    }

    private fun level(xml: Xml, into: HashMap<Int, Level>) {
        val at = Look.number(xml.attr("ilvl")) ?: 0
        var start = 1
        var format = "decimal"
        var text = ""
        var shape = Shape.PLAIN
        xml.children {
            when (it) {
                "start" -> start = Look.number(xml.attr("val")) ?: 1
                "numFmt" -> format = xml.attr("val") ?: format
                "lvlText" -> text = xml.attr("val").orEmpty()
                "pPr" -> { shape = Shape.read(xml); return@children }
            }
            xml.skip()
        }
        into[at] = Level(start, format, text, shape)
    }

    fun level(list: String?, level: Int): Level? {
        val num = nums[list ?: return null] ?: return null
        return num.levels[level] ?: abstracts[num.abstract]?.get(level)
    }

    /** Counts through a document, from the first paragraph to the last. */
    inner class Counter {
        private val counts = HashMap<String, IntArray>() // For each abstract list, because many lists can count on together.
        private val seen = HashSet<String>()

        /** The number or bullet of the next paragraph. */
        fun next(list: String, level: Int): String? {
            val num = nums[list] ?: return null
            val now = level(list, level) ?: return null
            val count = counts.getOrPut(num.abstract ?: ".$list") { IntArray(9) { -1 } }
            if (level !in count.indices) return null
            if (seen.add(list)) num.starts.forEach { (at, start) -> if (at in count.indices) count[at] = start - 1 }
            count[level] = if (count[level] < 0) (num.starts[level] ?: now.start) else count[level] + 1
            for (deeper in level + 1..8) count[deeper] = -1
            if (now.format == "none") return null
            if (now.format == "bullet") return now.text.map(::sign).joinToString("")
            return Regex("%([1-9])").replace(now.text) {
                val at = it.groupValues[1].toInt() - 1
                val its = level(list, at)
                val value = if (count[at] < 0) its?.start ?: 1 else count[at]
                number(value, its?.format ?: "decimal")
            }
        }
    }

    companion object {
        fun number(value: Int, format: String): String = when (format) {
            "lowerLetter", "upperLetter" -> {
                if (value < 1) value.toString()
                else String(CharArray(((value - 1) / 26 + 1).coerceAtMost(20)) { 'a' + (value - 1) % 26 }).let { if (format == "upperLetter") it.uppercase() else it }
            }
            "lowerRoman", "upperRoman" -> {
                if (value !in 1..3999) value.toString()
                else {
                    var left = value
                    val out = StringBuilder()
                    for ((n, text) in ROMAN) while (left >= n) { out.append(text); left -= n }
                    if (format == "lowerRoman") out.toString().lowercase() else out.toString()
                }
            }
            "decimalZero" -> value.toString().padStart(2, '0')
            else -> value.toString()
        }

        private val ROMAN = listOf(
            1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L", 40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I",
        )

        /** Bullets often come from the fonts Symbol and Wingdings, which phones do not have. Word stores them at places without a meaning. */
        fun sign(c: Char): Char = when (c.code) {
            0xF0A7, 0xF06E -> '▪'
            0xF0D8 -> '➢'
            0xF0FC, 0xF050 -> '✓'
            0xF0FE, 0xF052 -> '☑'
            0xF0A8, 0xF06F, 0xF072 -> '☐'
            0xF076 -> '❖'
            0xF0E0, 0xF0AE -> '→'
            0xF02D, 0xF0BE -> '–'
            0xF0B0 -> '°'
            0xF0D7, 0xF0B4 -> '×'
            0xF0B1 -> '±'
            0xF06C, 0xF0B7, 0xF09F -> '•'
            'o'.code -> '◦'
            in 0xF000..0xF0FF -> '•'
            else -> c
        }
    }
}
