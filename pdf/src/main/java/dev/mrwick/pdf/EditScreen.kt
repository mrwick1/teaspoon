package dev.mrwick.pdf

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.Typeface
import android.net.Uri
import android.text.InputFilter
import android.text.InputType
import android.util.AttributeSet
import android.util.SizeF
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import dev.mrwick.files.disk
import dev.mrwick.pdfium.Answer
import dev.mrwick.pdfium.Changed
import dev.mrwick.pdfium.Field
import dev.mrwick.pdfium.canWrite
import dev.mrwick.pdfium.choose
import dev.mrwick.pdfium.clear
import dev.mrwick.pdfium.tick
import dev.mrwick.pdfium.write
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.addChoice
import dev.mrwick.ui.choiceList
import dev.mrwick.ui.enable
import dev.mrwick.ui.tell
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val inks = listOf(R.id.black to 0xFF000000.toInt(), R.id.blue to 0xFF1F3FBF.toInt(), R.id.red to 0xFFC62828.toInt())

private val lights = listOf(R.id.black to 0xFFFFEE58.toInt(), R.id.blue to 0xFFA5E88F.toInt(), R.id.red to 0xFFFFB3D1.toInt())
private val inkNames = listOf(R.string.black, R.string.blue, R.string.red)
private val lightNames = listOf(R.string.yellow, R.string.green, R.string.pink)

/** The rows of the color picker, each from dark to light: a name, and then the colors. */
private val palette = listOf(
    R.string.gray to listOf(0xFF000000, 0xFF424242, 0xFF757575, 0xFFBDBDBD, 0xFFFFFFFF),
    R.string.red to listOf(0xFF7F1010, 0xFFC62828, 0xFFEF5350, 0xFFF29A98, 0xFFFAD0D0),
    R.string.orange to listOf(0xFF6B3410, 0xFFB85A0C, 0xFFF57C00, 0xFFFFB066, 0xFFFFDDB8),
    R.string.yellow to listOf(0xFF6B5600, 0xFFA88600, 0xFFE6B800, 0xFFFFDD4D, 0xFFFFF1B0),
    R.string.green to listOf(0xFF1B4D20, 0xFF2E7D32, 0xFF4CAF50, 0xFF93CF96, 0xFFCDE9CE),
    R.string.blue to listOf(0xFF14286E, 0xFF1F3FBF, 0xFF2196F3, 0xFF86C5F8, 0xFFCBE5FC),
    R.string.purple to listOf(0xFF42186B, 0xFF7440B0, 0xFFA66BE0, 0xFFC9A5EE, 0xFFE6D6F8),
    R.string.pink to listOf(0xFF7A0F45, 0xFFC2186B, 0xFFF0509A, 0xFFF79AC4, 0xFFFCD3E5),
).map { (name, colors) -> name to colors.map { it.toInt() } }

/** How wide the line of a pen is on A4, in points. */
private val pens = listOf(R.string.pen_thin to 1.2f, R.string.pen_medium to 2.5f, R.string.pen_thick to 6f)

/** Shows one page over the page grid. You write, sign, draw, highlight and put photos on it, and fill in its form. Each step goes to [pages], so Undo works as in the grid. */
class EditScreen(
    private val activity: Activity,
    private val pages: Pages,
    private val size: (Page) -> SizeF?,
    private val picture: (Page, RectF, Float) -> Bitmap,
    private val fields: (Page) -> List<Field>,
    private val readText: (Page) -> PageText,
    private val lines: (Page) -> List<Pair<String, RectF>>,
    private val changeLine: (Page, Int, String, (Changed) -> Unit) -> Unit,
    private val fill: () -> Unit,
    private val choosePhoto: (Intent) -> Unit,
    private val choosePicture: (Intent) -> Unit,
    private val chooseFolder: (Intent) -> Unit,
    private val closed: () -> Unit,
) : EditView.Listener {
    val view: View = activity.layoutInflater.inflate(R.layout.edit, null)

    /** The page on the screen, or -1 if the grid shows. */
    var id = -1
        private set
    private val sheet: EditView = view.findViewById(R.id.edit_page)
    private val signatures = Signatures(activity)
    private val pictures = Pictures(activity)
    private var selected = -1
    private var stepsBefore = 0
    private val settings = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var color = settings.getInt("ink", inks[0].second)
        set(new) {
            field = new
            settings.edit().putInt("ink", new).apply()
        }
    private var pen = settings.getInt("pen", 1).coerceIn(pens.indices)
    private var marker = lights[0].second
    private var lighting = false // You highlight now.
    private var style = Highlight.OVER // What the marker does.
    private var drawing = false // You draw now.
    private var textSize = 0f // The size of your last text, so that all answers on a form look the same.
    private var signBox: Field? = null // The box that you sign in, if you tapped one.
    private var waiting: Thing? = null // From a photo. The page may not be open again yet.

    init {
        sheet.listener = this
        view.findViewById<View>(Ui.id.title).accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        click(Ui.id.back) { close() }
        click(R.id.edit_done) { close() }
        click(R.id.undo_mark) { undo() }
        click(R.id.page_before) { step(-1) }
        click(R.id.page_after) { step(1) }
        click(R.id.add_text) { askText(null) }
        click(R.id.sign) { sign(null) }
        click(R.id.photo) {
            signBox = null
            choosePicture(photos())
        }
        click(R.id.mark_text) { askStyle() }
        click(R.id.draw) { draw(true) }
        click(R.id.stop) { if (drawing) draw(false) else light(false) }
        click(R.id.pen) {
            pen = (pen + 1) % pens.size
            settings.edit().putInt("pen", pen).apply()
            show()
        }
        click(R.id.change_mark) { askChange() }
        click(R.id.delete_mark) { act(selected, R.id.erase) }
        for ((i, dot) in inks.withIndex()) click(dot.first) {
            use(colors(page?.marks?.getOrNull(selected))[i].second)
        }
        click(R.id.any_color) { askColor() }
        stackIfNarrow(view.findViewById(R.id.for_mark))
    }

    private fun click(button: Int, action: () -> Unit) = view.findViewById<View>(button).setOnClickListener { action() }

    private fun colors(mark: Mark?) = if (if (mark == null) lighting && style == Highlight.OVER else (mark.thing as? Highlight)?.style == Highlight.OVER) lights else inks

    /** Gives the selected mark this color, and also the next ones. */
    private fun use(new: Int) {
        val mark = page?.marks?.getOrNull(selected)
        if (colors(mark) == lights) marker = new else color = new
        if (mark == null) show() else change(selected, mark.copy(color = new))
    }

    private fun askColor() {
        val now = page?.marks?.getOrNull(selected)?.color ?: color
        val ask = Ask(activity, R.string.color_title, "", Ui.string.done) {}
        ask.yes.visibility = View.GONE // A tap on a color is the answer.
        val rows = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
        for ((name, colors) in palette) {
            val row = LinearLayout(activity)
            colors.forEachIndexed { i, it ->
                val dot = ColorDot(activity)
                dot.color = it
                dot.isSelected = it == now
                dot.contentDescription = when (it) {
                    Color.BLACK -> activity.getString(R.string.black)
                    Color.WHITE -> activity.getString(R.string.white)
                    else -> activity.getString(R.string.shade, activity.getString(name), i + 1, colors.size)
                }
                dot.setOnClickListener { _ ->
                    ask.dismiss()
                    use(it)
                }
                row.addView(dot, LinearLayout.LayoutParams(0, (48 * activity.resources.displayMetrics.density).toInt(), 1f))
            }
            rows.addView(row)
        }
        ask.add(rows)
        ask.show()
    }

    private fun askStyle() {
        val ask = Ask(activity, R.string.mark_title, "", Ui.string.done) {}
        ask.yes.visibility = View.GONE // A tap on a row is the answer.
        val list = activity.choiceList()
        listOf(R.string.highlight to R.string.highlight_about, Ui.string.underline to R.string.underline_about, R.string.strike to R.string.strike_about, R.string.hide to R.string.hide_about).forEachIndexed { i, (name, about) ->
            activity.addChoice(list, activity.getString(name), activity.getString(about)) {
                ask.dismiss()
                style = i
                light(true)
            }
        }
        ask.add(list)
        ask.show()
    }

    private fun light(on: Boolean) {
        lighting = on
        select(-1)
    }

    private fun draw(on: Boolean) {
        drawing = on
        select(-1)
    }

    private val page get() = pages.all.find { it.id == id }

    /** Returns false if the page is broken. */
    fun open(page: Page): Boolean {
        if (size(page) == null) return false
        if (id < 0) stepsBefore = pages.steps
        id = page.id
        selected = -1
        view.visibility = View.VISIBLE
        show()
        waiting?.let(::put)
        waiting = null
        return true
    }

    private fun close() {
        id = -1
        lighting = false
        drawing = false
        sheet.marker = 0
        sheet.pen = null
        view.visibility = View.GONE
        closed()
    }

    fun back() {
        if (selected >= 0) select(-1) else if (lighting) light(false) else if (drawing) draw(false) else close()
    }

    private fun show() {
        val page = page ?: return close()
        fill()
        sheet.show(page, size(page)!!, selected)
        sheet.style = style
        sheet.marker = if (!lighting) 0 else when (style) { Highlight.OVER -> marker; Highlight.HIDES -> Color.BLACK; else -> color }
        sheet.pen = if (drawing) pen(penWidth(page)).also { it.color = color } else null
        val place = pages.all.indexOf(page)
        val mark = page.marks.getOrNull(selected)
        view.findViewById<TextView>(Ui.id.title).run {
            val new = activity.getString(R.string.page, place + 1, pages.all.size)
            if (text.toString() != new) text = new // A screen reader says each change.
        }
        fun show(id: Int, on: Boolean, off: Int = View.GONE) {
            view.findViewById<View>(id).visibility = if (on) View.VISIBLE else off
        }
        show(R.id.undo_mark, pages.steps > stepsBefore, View.INVISIBLE)
        show(R.id.page_before, pages.all.size > 1)
        show(R.id.page_after, pages.all.size > 1)
        for ((button, on) in listOf(R.id.page_before to (place > 0), R.id.page_after to (place < pages.all.size - 1))) view.findViewById<View>(button).run {
            enable(on)
        }
        val free = mark == null && !lighting && !drawing
        show(R.id.for_page, free, View.INVISIBLE)
        show(R.id.for_mark, !free, View.INVISIBLE)
        show(R.id.delete_mark, mark != null)
        show(R.id.stop, mark == null)
        show(R.id.pen, mark == null && drawing)
        val hides = if (mark == null) lighting && style == Highlight.HIDES else (mark.thing as? Highlight)?.style == Highlight.HIDES
        val colored = !hides && mark?.thing.let { it !is Picture && it !is Watermark }
        for ((dot) in inks) show(dot, colored)
        show(R.id.any_color, colors(mark) == inks && colored)
        show(R.id.change_mark, mark?.thing is Words)
        view.findViewById<TextView>(R.id.edit_help).setText(
            when {
                hides -> if (mark == null) R.string.hide_help else R.string.hide_change
                mark?.thing is Highlight -> R.string.highlight_change
                mark?.thing is Watermark -> R.string.watermark_change
                mark != null -> R.string.mark_help
                lighting -> if (sheet.text?.words?.isEmpty() == true) R.string.highlight_scan else R.string.highlight_help
                drawing -> R.string.draw_help
                sheet.fields.isNotEmpty() -> R.string.form_help
                sheet.lines.isNullOrEmpty() -> R.string.edit_help
                else -> R.string.lines_help
            }
        )
        val now = mark?.color ?: if (colors(null) == lights) marker else color
        val names = if (colors(mark) == lights) lightNames else inkNames
        for ((i, dot) in colors(mark).withIndex()) view.findViewById<ColorDot>(dot.first).run {
            color = dot.second
            contentDescription = activity.getString(names[i])
            isSelected = now == dot.second
            invalidate()
        }
        view.findViewById<ColorDot>(R.id.any_color).run {
            any = true
            color = now
            isSelected = inks.none { it.second == now }
            invalidate()
        }
        view.findViewById<ColorDot>(R.id.pen).run {
            line = 2 + 3f * pen // Not the real width, or the thin one would be hard to see.
            color = now
            contentDescription = activity.getString(pens[pen].first)
            invalidate()
        }
    }

    private fun penWidth(page: Page) = pens[pen].second * size(page)!!.run { min(width, height) } / 595

    private fun select(place: Int) {
        selected = place
        show()
    }

    private fun step(by: Int) {
        var place = pages.all.indexOfFirst { it.id == id } + by
        while (place in pages.all.indices && size(pages.all[place]) == null) place += by
        val next = pages.all.getOrNull(place) ?: return activity.tell(R.string.cannot_edit)
        id = next.id
        select(-1)
    }

    private fun undo() {
        val old = pages.all
        pages.undo()
        // The step can be on another page. Show that one.
        val (now, before) = pages.all.zip(old).run { find { (now, before) -> now.marks != before.marks || now.edits != before.edits } ?: find { (now, before) -> now != before } } ?: return select(-1)
        val answer = before.answers.getOrNull(now.answers.size)
        id = (if (now.marks != before.marks || now.edits != before.edits || answer == null) now else pages.all.find { it.source == now.source && it.index == answer.page } ?: now).id
        select(-1)
    }

    private fun change(marks: List<Mark>) {
        pages.change(pages.all.map { if (it.id == id) it.copy(marks = marks) else it })
        show()
    }

    // What you do on the page

    override fun picture(page: Page, part: RectF, scale: Float) = picture.invoke(page, part, scale)

    override fun fields(page: Page) = fields.invoke(page)

    override fun showFields() = show()

    override fun text(page: Page) = readText(page)

    override fun lines(page: Page) = lines.invoke(page)

    override fun tapLine(place: Int, x: Float, y: Float) {
        if (selected >= 0) select(-1) else askLine(place, x, y)
    }

    override fun light(boxes: List<RectF>) {
        val page = page ?: return
        change(page.marks + Highlight.on(boxes, sheet.marker, style))
    }

    override fun draw(points: FloatArray) {
        val page = page ?: return
        change(page.marks + Line.on(points, penWidth(page), color))
    }

    override fun tapPage(x: Float, y: Float) {
        val size = size(page ?: return)!!
        if (selected >= 0) select(-1)
        else if (!lighting && x in 0f..size.width && y in 0f..size.height) askText(x to y)
    }

    override fun tapMark(place: Int) {
        if (place == selected) askChange() else select(place)
    }

    override fun change(place: Int, new: Mark) {
        val marks = page?.marks ?: return
        if (new.thing is Words) textSize = new.scale
        change(marks.mapIndexed { i, it -> if (i == place) new else it })
    }

    override fun act(place: Int, action: Int): Boolean {
        val page = page ?: return false
        val mark = page.marks.getOrNull(place) ?: return false
        val size = size(page)!!
        if (action == R.id.erase) {
            selected = -1
            change(page.marks - mark)
            return true
        }
        selected = place
        val far = max(size.width, size.height) / 50
        val new = when (action) {
            R.id.bigger -> mark.resized(1.1f, size)
            R.id.smaller -> mark.resized(1 / 1.1f, size)
            else -> {
                // Up is up on the screen, also if you turned the page.
                val (x, y) = turnStep(
                    if (action == R.id.move_left) -far else if (action == R.id.move_right) far else 0f,
                    if (action == R.id.move_up) -far else if (action == R.id.move_down) far else 0f, -page.turns
                )
                mark.copy(x = mark.x + x, y = mark.y + y).inside(size)
            }
        }
        change(place, new)
        say(new, page, size)
        return true
    }

    @Suppress("DEPRECATION") // No text on the screen changes, so a live region has nothing to say.
    private fun say(mark: Mark, page: Page, size: SizeF) {
        val (x, y) = turnStep(mark.x / size.width - 0.5f, mark.y / size.height - 0.5f, page.turns)
        view.announceForAccessibility(activity.getString(R.string.place, ((x + 0.5f) * 100).roundToInt(), ((y + 0.5f) * 100).roundToInt()))
    }

    // Forms

    override fun tapField(field: Field) {
        val page = page ?: return
        if (selected >= 0) return select(-1)
        when (field.kind) {
            Field.Kind.TICK, Field.Kind.ONE_OF -> {
                val on = field.kind == Field.Kind.ONE_OF || !field.on
                if (on == field.on) return
                answer(field.tick(page.index, on))
                @Suppress("DEPRECATION") // No text on the screen changes, so a live region has nothing to say.
                view.announceForAccessibility(activity.getString(if (on) R.string.ticked else R.string.not_ticked))
            }
            Field.Kind.SIGNATURE -> sign(field)
            Field.Kind.TEXT -> askBox(field)
            else -> askChoice(field)
        }
    }

    /** With a [mark], both are one step to undo. */
    private fun answer(new: Answer, mark: Mark? = null) {
        val page = page ?: return
        val answers = page.answers + new
        pages.change(pages.all.map {
            if (it.source != page.source) it else it.copy(answers = answers, marks = if (mark != null && it.id == id) it.marks + mark else it.marks)
        })
        show()
    }

    private fun write(field: Field, text: String) {
        val page = page ?: return
        if (text == field.value) return
        if (canWrite(text)) return answer(field.write(page.index, text))
        // The font of the phone, in the place of the box.
        val size = size(page)!!
        val box = field.box
        val width = box.width() * size.width
        val height = box.height() * size.height
        val line = Words(text, Float.MAX_VALUE)
        val scale = min(1f, if (field.manyLines) 1f else min(height / line.height, width / line.width))
        val words = Words(text, width / scale)
        val high = if (field.manyLines) words.height * scale else height
        answer(field.clear(page.index), Mark(words, box.left * size.width + words.width * scale / 2, box.top * size.height + high / 2, scale, 0, color))
    }

    /** The next box to write or choose in. You tap a tick or a signature yourself. */
    private fun after(field: Field) = sheet.fields.run { drop(indexOfFirst { it.index == field.index } + 1) }.find { it.kind == Field.Kind.TEXT || it.options.isNotEmpty() }

    private fun askNext(field: Field) = after(field)?.let(::tapField)

    /** Shows [ask], and the box next to it. */
    private fun show(ask: Ask, field: Field) {
        sheet.filling = field.index
        ask.setOnDismissListener { if (sheet.filling == field.index) sheet.filling = -1 }
        ask.setCanceledOnTouchOutside(false) // One wrong tap would lose what you wrote.
        ask.show()
    }

    private fun askBox(first: Field) {
        var field = first
        lateinit var input: EditText
        val ask = Ask(activity, R.string.fill_title, first.label, Ui.string.done) { write(field, input.text.toString()) }
        val next = textButton(R.string.next_box) {}
        fun open(new: Field) {
            field = new
            ask.text.text = new.label
            ask.text.visibility = if (new.label.isEmpty()) View.GONE else View.VISIBLE
            input = ask.input(
                R.string.text_hint, InputType.TYPE_CLASS_TEXT or when {
                    new.secret -> InputType.TYPE_TEXT_VARIATION_PASSWORD
                    new.manyLines -> InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                    else -> InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                }
            )
            input.maxLines = if (new.manyLines) 5 else 1
            input.filters = arrayOf(InputFilter.LengthFilter(if (new.most > 0) new.most else 2000))
            input.setText(new.value)
            input.setSelection(input.length())
            val more = after(new)
            next.visibility = if (more == null) View.GONE else View.VISIBLE
            val go = {
                write(field, input.text.toString())
                if (more?.kind == Field.Kind.TEXT) {
                    open(more) // In the same card, so that the keyboard stays.
                    sheet.filling = more.index
                } else {
                    ask.dismiss()
                    askNext(field)
                }
            }
            next.setOnClickListener { go() }
            input.imeOptions = if (more == null) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
            if (more != null && !new.manyLines) input.setOnEditorActionListener { _, _, key ->
                if (key?.action != KeyEvent.ACTION_UP) go() // A real keyboard sends both.
                true
            }
        }
        open(first)
        ask.add(next)
        show(ask, first)
        ask.setOnDismissListener { if (sheet.filling == field.index) sheet.filling = -1 } // [field] can be another one by now.
    }

    private fun askChoice(field: Field) {
        val index = page?.index ?: return
        var input: EditText? = null
        val choices = ArrayList<CompoundButton>()
        val save = {
            val chosen = choices.indices.filterTo(HashSet()) { choices[it].isChecked }
            val text = input?.text?.toString()
            if (text != null) write(field, text)
            else if (chosen != field.options.indices.filterTo(HashSet()) { field.options[it].on }) answer(field.choose(index, chosen))
        }
        val ask = Ask(activity, R.string.choose_title, field.label, Ui.string.done) { save() }
        if (field.open) input = ask.input(R.string.text_hint, InputType.TYPE_CLASS_TEXT).apply { setText(field.value) }
        val list = RadioGroup(activity)
        field.options.forEach { option ->
            if (input != null) list.addView(textButton(option.text) { input.setText(option.text); input.setSelection(input.length()) })
            else {
                val choice = if (field.many) CheckBox(activity) else RadioButton(activity)
                choice.text = option.text
                choice.setTextAppearance(Ui.style.Body)
                choice.minHeight = (48 * activity.resources.displayMetrics.density).toInt()
                choice.id = View.generateViewId()
                list.addView(choice, -1, -2)
                choice.isChecked = option.on
                choices += choice
            }
        }
        ask.add(list)
        if (after(field) != null) ask.add(textButton(R.string.next_box) {
            save()
            ask.dismiss()
            askNext(field)
        })
        show(ask, field)
    }

    // Text

    /** Asks for a new text. Without a place it goes to the middle of what you see. */
    private fun askText(at: Pair<Float, Float>?) = askText(R.string.text_title, R.string.put, "", settings.getBoolean("bold", false)) { text, bold ->
        settings.edit().putBoolean("bold", bold).apply()
        val page = page ?: return@askText
        val size = size(page)!!
        val seen = if (page.turns % 2 == 0) size.width else size.height
        val scale = if (textSize > 0) textSize else 12 / Words.SIZE * min(size.width, size.height) / 595 // As 12 points on A4.
        val words = Words(text, seen * 0.9f / scale, if (bold) Words.BOLD else 0)
        val (x, y) = at ?: sheet.middle()
        // The text starts where you tapped.
        val (stepX, stepY) = if (at == null) 0f to 0f else turnStep(words.width * scale / 2, (words.height - words.line) * scale / 2, -page.turns)
        put(Mark(words, x + stepX, y + stepY, scale, (-page.turns).mod(4), color))
    }

    private fun askChange() {
        val place = selected
        val mark = page?.marks?.getOrNull(place) ?: return
        val old = mark.thing as? Words ?: return
        askText(R.string.text_title, R.string.change, old.text, old.font and Words.BOLD != 0) { text, bold ->
            val new = Words(text, old.wrap, if (bold) old.font or Words.BOLD else old.font and Words.BOLD.inv())
            // The start of the text stays where it is.
            val (x, y) = turnStep((new.width - old.width) * mark.scale / 2, (new.height - old.height) * mark.scale / 2, mark.turns)
            if (page?.marks?.getOrNull(place) == mark) change(place, mark.copy(thing = new, x = mark.x + x, y = mark.y + y).inside(size(page!!)!!))
        }
    }

    /** Asks for the new text of a line that is in the file. The card stays open until the page has it. */
    private fun askLine(place: Int, x: Float, y: Float) {
        val page = page ?: return
        val (old) = sheet.lines?.getOrNull(place) ?: return
        val ask = Ask(activity, R.string.line_title, activity.getString(R.string.line_text), R.string.change) {}
        val input = ask.input(R.string.text_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        input.maxLines = 5
        input.filters = arrayOf(InputFilter.LengthFilter(2000))
        input.setText(old)
        input.setSelection(input.length())
        ask.text.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        ask.yes.setOnClickListener {
            val new = input.text.toString().replace(Regex("\\s+"), " ").trim()
            if (new == old) return@setOnClickListener ask.dismiss()
            ask.yes.isEnabled = false // One try at a time.
            changeLine(page, place, new) { result ->
                ask.yes.isEnabled = true
                if (!ask.isShowing || this.page != page) return@changeLine
                when (result) {
                    is Changed.Done -> {
                        ask.dismiss()
                        val mark = result.look?.takeIf { new.isNotEmpty() }?.let { Words.like(it, new, old) { left -> room(page, it.turns, left) } }
                        pages.change(pages.all.map { if (it.id == id) it.copy(edits = result.edits, marks = it.marks + listOfNotNull(mark)) else it })
                        show()
                        if (mark != null) activity.tell(R.string.other_font)
                    }
                    Changed.TooLong -> ask.text.setText(R.string.line_long)
                    Changed.Failed -> ask.text.setText(R.string.line_failed)
                }
            }
        }
        ask.add(textButton(R.string.write_here) {
            ask.dismiss()
            askText(x to y)
        })
        ask.setCanceledOnTouchOutside(false) // One wrong tap would lose what you wrote.
        ask.show()
    }

    /** How much space there is for a line that starts at [left], with [turns] of the letters. */
    private fun room(page: Page, turns: Int, left: Float) = size(page)!!.let {
        when (turns) {
            0 -> it.width - left
            1 -> it.height - left
            else -> -left // The numbers along the line go down to 0.
        }
    } * 0.97f

    private fun askText(title: Int, yes: Int, text: String, bold: Boolean, done: (String, Boolean) -> Unit) {
        lateinit var ask: Ask
        val thick = CheckBox(activity)
        ask = Ask(activity, title, "", yes) {
            ask.findViewById<TextView>(Ui.id.ask_field).text.toString().trim().takeIf { it.isNotEmpty() }?.let { done(it, thick.isChecked) }
        }
        val input = ask.input(R.string.text_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)
        input.run {
            maxLines = 5
            filters = arrayOf(InputFilter.LengthFilter(2000))
            setText(text)
            setSelection(length())
        }
        val plain = input.typeface
        thick.run {
            setText(Ui.string.bold)
            setTextAppearance(Ui.style.Body)
            minHeight = (48 * resources.displayMetrics.density).toInt()
            setOnCheckedChangeListener { _, on -> input.setTypeface(plain, if (on) Typeface.BOLD else Typeface.NORMAL) }
            isChecked = bold
            layoutParams = ViewGroup.MarginLayoutParams(-1, -2).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
        }
        ask.add(thick)
        ask.setCanceledOnTouchOutside(false) // One wrong tap would lose what you wrote.
        ask.show()
    }

    /** Adds a mark and moves it so that all of it is on the page, if it fits. */
    private fun put(mark: Mark) {
        val page = page ?: return
        val size = size(page)!!
        val box = mark.box
        fun fit(middle: Float, half: Float, all: Float) = if (half * 2 <= all) middle.coerceIn(half, all - half) else all / 2
        selected = page.marks.size
        change(page.marks + mark.copy(x = fit(mark.x, box.width() / 2, size.width), y = fit(mark.y, box.height() / 2, size.height)))
        sheet.speak(selected)
    }

    // Signatures

    private fun put(thing: Thing) {
        val page = page ?: return
        val size = size(page)!!
        if (thing is Signature) signBox?.let {
            signBox = null
            val box = it.box
            val scale = min(box.width() * size.width / thing.width, box.height() * size.height / thing.height)
            return answer(it.clear(page.index), Mark(thing, box.centerX() * size.width, box.centerY() * size.height, scale, 0, color))
        }
        val seen = if (page.turns % 2 == 0) size.width else size.height
        val (x, y) = sheet.middle()
        val (wide, high) = if (thing is Picture) 0.5f to 0.5f else 0.35f to 0.2f
        put(Mark(thing, x, y, min(seen * wide / thing.width, seen * high / thing.height), (-page.turns).mod(4), color))
    }

    private fun sign(box: Field?) = disk.execute {
        val all = signatures.all().map { (file, signature) -> Triple(file, signature, signature.picture(600)) }
        activity.runOnUiThread {
            if (activity.isDestroyed || id < 0) return@runOnUiThread
            signBox = box
            val ask = Ask(activity, R.string.sign, activity.getString(if (all.isEmpty()) R.string.sign_first else R.string.sign_again), R.string.draw) { drawSignature() }
            val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
            all.forEachIndexed { i, (file, signature, picture) ->
                val row = activity.layoutInflater.inflate(R.layout.signature, list, false)
                row.findViewById<ImageView>(R.id.picture).run {
                    setImageBitmap(picture)
                    contentDescription = activity.getString(R.string.signature_number, i + 1)
                    setOnClickListener {
                        ask.dismiss()
                        put(signature)
                    }
                }
                row.findViewById<View>(R.id.remove_signature).run {
                    contentDescription = activity.getString(R.string.remove_signature, i + 1)
                    setOnClickListener {
                        file.delete()
                        list.removeView(row)
                        if (list.childCount == 0) ask.dismiss()
                    }
                }
                list.addView(row)
            }
            ask.add(list)
            ask.add(textButton(R.string.from_photo) {
                ask.dismiss()
                choosePhoto(photos())
            })
            if (all.isNotEmpty()) ask.add(textButton(R.string.export) {
                ask.dismiss()
                chooseFolder(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
            })
            ask.show()
        }
    }

    private fun textButton(text: Int, action: () -> Unit) = textButton(activity.getString(text), action)

    private fun textButton(name: String, action: () -> Unit) = TextView(activity, null, 0, Ui.style.TextButton).apply {
        text = name
        setOnClickListener { action() }
        layoutParams = ViewGroup.MarginLayoutParams(-1, -2).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
    }

    private fun drawSignature() {
        lateinit var pad: Pad
        lateinit var clear: View
        val ask = Ask(activity, R.string.draw_title, "", R.string.use) { keep { signatures.add(pad.bytes) } }
        fun update() = listOf(ask.yes, clear).forEach { it.enable(!pad.isEmpty) }
        pad = Pad(activity, ::update)
        pad.layoutParams = ViewGroup.MarginLayoutParams(-1, -2).apply { topMargin = (16 * activity.resources.displayMetrics.density).toInt() }
        clear = textButton(R.string.pad_clear) { pad.clear() }
        ask.add(pad)
        ask.add(clear)
        update()
        ask.setCanceledOnTouchOutside(false) // A line can end next to the card.
        ask.show()
    }

    private fun photos() = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")

    fun usePhoto(uri: Uri) = keep { signatures.fromPhoto(uri) }

    fun usePicture(uri: Uri) = keep(R.string.cannot_use_photo) { pictures.add(uri) }

    /** When the screen closes. Nobody can come back to it. */
    fun deletePictures() = pictures.delete(pages.all)

    /** Makes a signature or a picture, and then puts it on the page. If it cannot, it says [failed]. */
    private fun keep(failed: Int = R.string.cannot_keep, make: () -> Thing?) = disk.execute {
        var why = R.string.no_signature
        val new = try {
            make()
        } catch (e: Exception) { // Not a photo, or no space.
            why = failed
            null
        } catch (e: OutOfMemoryError) {
            why = failed
            null
        }
        activity.runOnUiThread {
            if (activity.isDestroyed) return@runOnUiThread
            if (new == null) activity.tell(why) else if (id < 0) waiting = new else put(new)
        }
    }

    fun export(to: Uri) = disk.execute {
        val done = runCatching { signatures.export(to) }.isSuccess
        activity.runOnUiThread { activity.tell(if (done) R.string.exported else R.string.cannot_export) }
    }

}

/** With large text or on a narrow screen, not all buttons of this [row] fit next to each other. Then its halves go below each other. */
private fun stackIfNarrow(row: LinearLayout) {
    if (row.resources.configuration.run { screenWidthDp / fontScale } < 340) {
        row.orientation = LinearLayout.VERTICAL
        for (i in 0 until row.childCount) row.getChildAt(i).layoutParams = LinearLayout.LayoutParams(-1, -2)
    }
}

/** A color to choose. It lies on white, like ink on paper, and the chosen one has a ring. */
class ColorDot(context: Context, attributes: AttributeSet? = null) : View(context, attributes) {
    var color = 0
    var any = false // Stands for all other colors. It shows [color] only if you chose one of them.
    var line = 0f // More than 0 shows a line of this pen, in dp.
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setBackgroundResource(android.util.TypedValue().also { context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, it, true) }.resourceId)
    }

    private var rainbow: SweepGradient? = null

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        rainbow = SweepGradient(width / 2f, height / 2f, (palette.drop(1).map { it.second[2] } + palette[1].second[2]).toIntArray(), null)
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Button"

    override fun onDraw(canvas: Canvas) {
        val dp = resources.displayMetrics.density
        fun circle(radius: Int, color: Int) {
            paint.color = color
            canvas.drawCircle(width / 2f, height / 2f, radius * dp, paint)
        }
        if (isSelected) circle(18, context.getColor(Ui.color.brand_text))
        circle(16, -1)
        if (line > 0) {
            circle(16, context.getColor(Ui.color.steel))
            circle(15, -1)
            val pen = pen(line * dp).also { it.color = color }
            return canvas.drawLine(width / 2f - 7 * dp, height / 2f + 5 * dp, width / 2f + 7 * dp, height / 2f - 5 * dp, pen)
        }
        if (any) {
            paint.shader = rainbow
            circle(if (isSelected) 13 else 12, -1)
            paint.shader = null
            if (!isSelected) return
            circle(9, -1)
            circle(7, color)
        } else {
            // White on a white card needs an edge.
            if (color == Color.WHITE) circle(13, context.getColor(Ui.color.steel))
            circle(if (isSelected && color != Color.WHITE) 13 else 12, color)
        }
    }
}
