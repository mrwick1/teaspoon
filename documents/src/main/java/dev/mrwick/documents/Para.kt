package dev.mrwick.documents

/** Something in a paragraph that is not text. It takes the place of one letter in [Para.text]. */
sealed interface Thing {
    /** A picture. [part] is its name in the file, or null if we cannot find it. The size is in points. */
    class Picture(val part: String?, val width: Float, val height: Float, val words: String?) : Thing
    /** The number of a note below the text or at the end. */
    class Note(val id: String, val end: Boolean) : Thing
    class Sign(val text: String) : Thing
    object PageBreak : Thing
    /** A chart, a drawing or another thing that we cannot show. */
    class Unknown(val words: String?) : Thing
}

/** Text with one look. [props] is the look as it is in the file, `<w:rPr>…</w:rPr>` or nothing. A [thing] also keeps its own XML in [xml]. */
class Run(val props: String, val thing: Thing? = null, val xml: String = "") {
    fun same(other: Run) = this === other || thing == null && other.thing == null && props == other.props
}

/** A part of a paragraph without a width that must stay where it is, such as a bookmark. */
class Mark(var at: Int, val xml: String, val link: Link? = null, val closes: Boolean = false)

class Link(val id: String?, val anchor: String?)

/**
 * The inside of one paragraph. [text] is what you see. [runs] has the look of each letter. You change it
 * here, and [xml] writes it back.
 */
class Para private constructor(private val open: String, val props: String, val w: String) {
    val text = StringBuilder()
    val runs = ArrayList<Run>()
    val marks = ArrayList<Mark>()
    /** The text in the boxes that hang on this paragraph. */
    val boxes = ArrayList<String>()
    /** False if the paragraph holds something that a change could break. Then you can only read it. */
    var editable = true
        private set
    var shape = Shape.PLAIN
        private set

    /** The look of the text that was here before the paragraph became empty. */
    private var last: Run? = null

    private fun add(piece: String, run: Run) {
        text.append(piece)
        repeat(piece.length) { runs.add(run) }
    }

    /** The look that a letter typed at [at] gets: that of the letter before it. */
    fun typing(at: Int): Run {
        val near = runs.getOrNull(at - 1) ?: runs.getOrNull(at) ?: last ?: return Run(markProps())
        return if (near.thing == null) near else Run(near.props)
    }

    /** An empty paragraph keeps the look of its text at the end of its own properties. */
    private fun markProps(): String {
        if (props.isEmpty()) return ""
        val xml = Xml(props.toByteArray(), w = w)
        if (xml.next() != Xml.Kind.OPEN) return ""
        var found = ""
        xml.children {
            val from = xml.start
            xml.skip()
            // Word also says here who added the paragraph. That is not part of the look.
            if (it == "rPr") found = Props.parse(xml.copy(from, xml.stop), w).apply { drop("ins", "del", "moveFrom", "moveTo", "rPrChange") }.xml()
        }
        return found
    }

    /** Puts [new] in the place of [count] letters. */
    fun change(at: Int, count: Int, new: String, run: Run = if (count > 0 && runs[at].thing == null) runs[at] else typing(at)) {
        if (count == text.length && count > 0) last = if (runs[0].thing == null) runs[0] else Run(runs[0].props)
        text.replace(at, at + count, new)
        runs.subList(at, at + count).clear()
        runs.addAll(at, List(new.length) { run })
        for (mark in marks) {
            if (mark.at >= at + count && mark.at > at) mark.at += new.length - count
            else if (mark.at > at) mark.at = at
        }
    }

    /** Sets or removes the tag [flag], such as "b", for the letters in [from] until [to]. [inherited] is the look of the style below. */
    fun format(from: Int, to: Int, flag: String, on: Boolean, inherited: (Run) -> Boolean) {
        val done = HashMap<Run, Run>()
        for (i in from until to) {
            val run = runs[i]
            if (run.thing == null) runs[i] = done.getOrPut(run) { run.with(flag, on, inherited(run)) }
        }
    }

    fun Run.with(flag: String, on: Boolean, inherited: Boolean): Run {
        val new = Props.parse(props, w)
        val tag = "$prefix$flag"
        new.drop(flag, "${flag}Cs")
        if (on != inherited) for (name in if (flag == "u") listOf(flag) else listOf(flag, "${flag}Cs")) {
            new.set(name, if (flag == "u") "<$tag ${prefix}val=\"${if (on) "single" else "none"}\"/>" else if (on) "<$prefix$name/>" else "<$prefix$name ${prefix}val=\"0\"/>")
        }
        return Run(new.xml())
    }

    private val prefix get() = if (w.isEmpty()) "" else "$w:"

    /** This paragraph outside of its list. The number 0 means "no list", also if the style has one. */
    fun unlisted(): Para {
        val before = StringBuilder()
        val behind = StringBuilder()
        if (props.isNotEmpty()) {
            val xml = Xml(props.toByteArray(), w = w)
            xml.next()
            xml.children {
                val from = xml.start
                xml.skip()
                if (it != "numPr" && it != "ind") (if (it in BEFORE_LIST) before else behind).append(xml.copy(from, xml.stop))
            }
        }
        val p = prefix
        val new = Para(open, "<${p}pPr>$before<${p}numPr><${p}ilvl ${p}val=\"0\"/><${p}numId ${p}val=\"0\"/></${p}numPr>$behind</${p}pPr>", w)
        new.text.append(text)
        new.runs.addAll(runs)
        marks.mapTo(new.marks) { it.copy(0) }
        new.last = last
        return new
    }

    /** Cuts the paragraph in two at [at]. A heading ends with its line, so then the second part is [normal] text. */
    fun split(at: Int, normal: Boolean = false): Pair<Para, Para> {
        val one = Para(open, props, w)
        val two = Para("<${prefix}p>", if (normal) "" else props, w)
        one.shape = shape
        if (!normal) two.shape = shape
        one.last = typing(at)
        if (!normal) two.last = one.last
        one.text.append(text, 0, at)
        one.runs.addAll(runs.subList(0, at))
        two.text.append(text, at, text.length)
        two.runs.addAll(runs.subList(at, runs.size))
        var link: Mark? = null
        for (mark in marks) {
            // What starts at the cut belongs to the second part, and what ends there to the first one.
            val first = mark.at < at || mark.at == at && (mark.closes || at == text.length)
            if (first) one.marks.add(mark.copy(0)) else two.marks.add(mark.copy(-at))
            if (first && mark.link != null) link = mark
            if (first && mark.link == null && mark.closes && mark.xml.endsWith("hyperlink>")) link = null
        }
        if (link != null) { // The cut is inside a link, so both parts get one.
            one.marks.add(Mark(at, "</${prefix}hyperlink>", closes = true))
            two.marks.add(0, Mark(0, link.xml, link.link))
        }
        return one to two
    }

    private fun Mark.copy(by: Int) = Mark(at + by, xml, link, closes)

    /** This paragraph with [other] at its end. */
    fun join(other: Para): Para {
        val from = if (text.isEmpty() && marks.isEmpty()) other else this // An empty line does not decide the look.
        val all = Para(open, from.props, w)
        all.shape = from.shape
        all.last = from.last
        for (part in listOf(this, other)) {
            val at = all.text.length
            all.text.append(part.text)
            all.runs.addAll(part.runs)
            part.marks.mapTo(all.marks) { it.copy(at) }
        }
        return all
    }

    /** The whole paragraph for the file. */
    fun xml(): ByteArray {
        val look = last
        val out = StringBuilder(open).append(if (text.isEmpty() && look != null) marked(look.props) else props)
        val order = marks.withIndex().sortedWith(compareBy({ it.value.at }, { it.index })).map { it.value }
        var next = 0
        var i = 0
        while (true) {
            while (next < order.size && order[next].at <= i) out.append(order[next++].xml)
            if (i >= text.length) break
            val run = runs[i]
            var end = i + 1
            if (run.thing != null) out.append(run.xml)
            else {
                while (end < text.length && runs[end].same(run) && (next >= order.size || order[next].at > end)) end++
                write(out, run.props, text.substring(i, end))
            }
            i = end
        }
        return out.append("</${prefix}p>").toString().toByteArray()
    }

    /** The properties of the paragraph, with [look] as the look of its text. The tags must stay in order here too. */
    private fun marked(look: String): String {
        val before = StringBuilder()
        val behind = StringBuilder()
        if (props.isNotEmpty()) {
            val xml = Xml(props.toByteArray(), w = w)
            xml.next()
            xml.children {
                val from = xml.start
                xml.skip()
                if (it != "rPr") (if (it == "sectPr" || it == "pPrChange") behind else before).append(xml.copy(from, xml.stop))
            }
        }
        val inside = "$before$look$behind"
        return if (inside.isEmpty()) "" else "<${prefix}pPr>$inside</${prefix}pPr>"
    }

    private fun write(out: StringBuilder, props: String, text: String) {
        out.append("<${prefix}r>").append(props)
        var from = 0
        fun flush(to: Int) {
            if (to > from) out.append("<${prefix}t xml:space=\"preserve\">").append(escape(text.substring(from, to))).append("</${prefix}t>")
            from = to + 1
        }
        for (i in text.indices) {
            val tag = when (text[i]) { '\t' -> "tab"; '\n' -> "br"; '\u2011' -> "noBreakHyphen"; '\u00AD' -> "softHyphen"; else -> null } ?: continue
            flush(i)
            out.append("<$prefix$tag/>")
        }
        flush(text.length)
        out.append("</${prefix}r>")
    }

    /** Reads one paragraph. */
    private class Reader(val xml: Xml, val para: Para, val pictures: (String) -> String?) {
        /** More than 0 while we are in the hidden part of a field, such as the code behind a page number. */
        var hidden = 0
        val fields = ArrayList<Boolean>() // For each open field: true if we are in its result.

        fun inside() = xml.children { inline(it) }

        fun inline(name: String) {
            val from = xml.start
            when (name) {
                "pPr", "proofErr" -> xml.skip()
                "r" -> run()
                "bookmarkStart", "bookmarkEnd", "commentRangeStart", "commentRangeEnd", "permStart", "permEnd" -> {
                    xml.skip()
                    para.marks.add(Mark(para.text.length, xml.copy(from, xml.stop)))
                }
                "hyperlink" -> {
                    val link = Link(xml.attr("id"), xml.attr("anchor"))
                    if (xml.empty) return
                    para.marks.add(Mark(para.text.length, xml.copy(from, xml.stop), link))
                    inside()
                    para.marks.add(Mark(para.text.length, xml.copy(xml.start, xml.stop), closes = true))
                }
                "del", "moveFrom" -> { para.editable = false; xml.skip() }
                "ins", "moveTo", "fldSimple", "smartTag", "customXml", "sdt", "sdtContent", "dir", "bdo", "m:oMathPara", "m:oMath" -> {
                    para.editable = false
                    if (name.startsWith("m:")) para.add(math(), Run("")) else inside()
                }
                "mc:AlternateContent" -> { para.editable = false; choice(xml) { inside() } }
                else -> { para.editable = false; xml.skip() }
            }
        }

        fun math(): String {
            val text = StringBuilder()
            fun walk(): Unit = xml.children { if (it == "m:t") text.append(xml.content()) else walk() }
            walk()
            return text.toString()
        }

        fun run() {
            var props = ""
            var look = Run("")
            val prefix = para.prefix
            xml.children { name ->
                val from = xml.start
                fun rest(): String { xml.skip(); return xml.copy(from, xml.stop) }
                fun thing(thing: Thing, tag: String) {
                    if (hidden == 0) para.add("\uFFFC", Run(props, thing, "<${prefix}r>$props$tag</${prefix}r>")) else para.editable = false
                }
                fun type(text: String) { if (hidden == 0) para.add(text, look) }
                when (name) {
                    "rPr" -> { props = rest(); look = Run(props) }
                    "t" -> {
                        val keep = xml.attr("space") == "preserve"
                        // Word drops the spaces at both ends if the file does not ask to keep them.
                        type(xml.content().replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').let { if (keep) it else it.trim(' ') }.replace("\uFFFC", ""))
                    }
                    "tab", "ptab" -> { if (name == "ptab") para.editable = false; type("\t"); xml.skip() }
                    "br" -> if (xml.attr("type").let { it == null || it == "textWrapping" }) { type("\n"); xml.skip() } else thing(Thing.PageBreak, rest())
                    "cr" -> { type("\n"); xml.skip() }
                    "noBreakHyphen" -> { type("\u2011"); xml.skip() }
                    "softHyphen" -> { type("\u00AD"); xml.skip() }
                    "lastRenderedPageBreak" -> xml.skip()
                    "sym" -> {
                        val code = xml.attr("char")?.toIntOrNull(16)
                        // The place F0B7 is the same sign as B7 in the fonts for signs.
                        val sign = if (code == null) '•' else Lists.sign((if (code < 0x100) code + 0xF000 else code).toChar())
                        thing(Thing.Sign(sign.toString()), rest())
                    }
                    "footnoteReference", "endnoteReference" -> thing(Thing.Note(xml.attr("id").orEmpty(), name.startsWith("e")), rest())
                    "commentReference" -> para.marks.add(Mark(para.text.length, "<${prefix}r>$props${rest()}</${prefix}r>"))
                    "drawing", "pict", "object" -> { val seen = Drawing(); drawing(seen); thing(seen.thing(), xml.copy(from, xml.stop)) }
                    "mc:AlternateContent" -> {
                        val seen = Drawing()
                        choice(xml) { drawing(seen) }
                        thing(seen.thing(), xml.copy(from, xml.stop))
                    }
                    "fldChar" -> {
                        para.editable = false
                        when (xml.attr("fldCharType")) {
                            "begin" -> { fields.add(false); hidden++ }
                            "separate" -> if (fields.lastOrNull() == false) { fields[fields.size - 1] = true; hidden-- }
                            "end" -> if (fields.isNotEmpty() && !fields.removeAt(fields.size - 1)) hidden--
                        }
                        xml.skip()
                    }
                    "footnoteRef", "endnoteRef", "separator", "continuationSeparator", "annotationRef" -> { para.editable = false; xml.skip() }
                    else -> { para.editable = false; xml.skip() }
                }
            }
        }

        inner class Drawing {
            var part: String? = null
            var width = 0f
            var height = 0f
            var words: String? = null
            var box = false
            fun thing() = if (part != null) Thing.Picture(part, width, height, words) else if (box) Thing.Sign("") else Thing.Unknown(words)
        }

        /** Looks for a picture and for text boxes in the tag that is open. */
        fun drawing(into: Drawing): Unit = xml.children {
            when (it) {
                "wp:extent" -> {
                    into.width = (xml.attr("cx")?.toFloatOrNull() ?: 0f) / 12700
                    into.height = (xml.attr("cy")?.toFloatOrNull() ?: 0f) / 12700
                    xml.skip()
                }
                "wp:docPr" -> { into.words = xml.attr("descr")?.takeIf(String::isNotBlank); xml.skip() }
                "a:blip" -> { into.part = into.part ?: xml.attr("embed")?.let(pictures); xml.skip() }
                "v:imagedata" -> { into.part = into.part ?: xml.attr("id")?.let(pictures); xml.skip() }
                "v:shape", "v:rect" -> {
                    if (into.width == 0f) {
                        val style = xml.attr("style").orEmpty()
                        into.width = length(style, "width")
                        into.height = length(style, "height")
                    }
                    drawing(into)
                }
                "txbxContent" -> {
                    into.box = true
                    val lines = ArrayList<String>()
                    fun block(): Unit = xml.children { tag ->
                        if (tag == "p") {
                            val inner = Para("", "", para.w)
                            Reader(xml, inner, pictures).inside()
                            lines.add(inner.text.toString().replace("\uFFFC", ""))
                            lines.addAll(inner.boxes)
                        } else if (tag == "tbl" || tag == "tr" || tag == "tc" || tag == "sdt" || tag == "sdtContent") block()
                        else xml.skip()
                    }
                    block()
                    lines.joinToString("\n").trim().takeIf(String::isNotEmpty)?.let(para.boxes::add)
                }
                "mc:AlternateContent" -> choice(xml) { drawing(into) }
                else -> drawing(into)
            }
        }

        fun length(style: String, name: String): Float {
            val value = style.split(';').firstOrNull { it.substringBefore(':').trim() == name }?.substringAfter(':')?.trim() ?: return 0f
            val number = value.trimEnd { it.isLetter() }.toFloatOrNull() ?: return 0f
            return if (value.endsWith("in")) number * 72 else if (value.endsWith("px")) number * 0.75f else number
        }
    }

    companion object {
        private val BEFORE_LIST = setOf("pStyle", "keepNext", "keepLines", "pageBreakBefore", "framePr", "widowControl")

        /** Reads the paragraph in [bytes]. [pictures] finds the name of a picture for its number. */
        fun read(bytes: ByteArray, from: Int, to: Int, w: String, pictures: (String) -> String? = { null }): Para {
            val xml = Xml(bytes, from, to, w)
            while (xml.next() != Xml.Kind.OPEN) if (xml.kind == Xml.Kind.END) throw BadFile()
            val single = xml.empty
            val open = xml.copy(xml.start, xml.stop)
            // The properties come first, if there are any.
            val peek = Xml(bytes, xml.stop, to, w)
            var props = ""
            var shape = Shape.PLAIN
            var section = false
            if (!single) {
                while (peek.next() == Xml.Kind.TEXT) Unit
                if (peek.kind == Xml.Kind.OPEN && peek.name == "pPr") {
                    val start = peek.start
                    shape = Shape.read(peek) { section = true }
                    props = peek.copy(start, peek.stop)
                }
            }
            val para = Para(if (single) open.dropLast(2).trimEnd() + ">" else open, props, w)
            para.shape = shape
            if (section) para.editable = false // The end of a section holds the page size and the headers.
            if (!single) Reader(xml, para, pictures).run { inside(); if (fields.isNotEmpty()) para.editable = false }
            return para
        }

        /** Of the same thing in two forms, Word writes the new form first. Calls [read] with that one open. */
        fun choice(xml: Xml, read: () -> Unit) {
            var done = false
            xml.children {
                if (it == "mc:Choice" && !done) { done = true; read() } else xml.skip()
            }
        }
    }
}

/** The tags in `w:rPr`. Word refuses a file if they are not in the right order. */
class Props private constructor(private val w: String) {
    private val tags = ArrayList<Pair<String, String>>()

    fun drop(vararg names: String) { tags.removeAll { it.first in names } }

    fun set(name: String, xml: String) {
        drop(name)
        val place = ORDER.indexOf(name)
        val at = tags.indexOfFirst { ORDER.indexOf(it.first).let { i -> i < 0 || i > place } }
        tags.add(if (at < 0) tags.size else at, name to xml)
    }

    fun xml(): String {
        val name = if (w.isEmpty()) "rPr" else "$w:rPr"
        return if (tags.isEmpty()) "" else tags.joinToString("", "<$name>", "</$name>") { it.second }
    }

    companion object {
        private val ORDER = listOf(
            "rStyle", "rFonts", "b", "bCs", "i", "iCs", "caps", "smallCaps", "strike", "dstrike", "outline", "shadow", "emboss", "imprint", "noProof",
            "snapToGrid", "vanish", "webHidden", "color", "spacing", "w", "kern", "position", "sz", "szCs", "highlight", "u", "effect", "bdr", "shd",
            "fitText", "vertAlign", "rtl", "cs", "em", "lang", "eastAsianLayout", "specVanish", "oMath",
        )

        fun parse(props: String, w: String): Props {
            val all = Props(w)
            if (props.isEmpty()) return all
            val xml = Xml(props.toByteArray(), w = w)
            xml.next()
            xml.children {
                val from = xml.start
                xml.skip()
                all.tags.add(it to xml.copy(from, xml.stop))
            }
            return all
        }
    }
}
