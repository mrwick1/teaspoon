package dev.mrwick.pdftools

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.text.InputFilter
import android.text.InputType
import android.util.AttributeSet
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import dev.mrwick.pdfium.disk
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private val inks = listOf(R.id.black to 0xFF000000.toInt(), R.id.blue to 0xFF1F3FBF.toInt(), R.id.red to 0xFFC62828.toInt())

/** Shows one page over the page grid. You write and sign on it. Each step goes to [pages], so Undo works as in the grid. */
class EditScreen(
    private val activity: Activity,
    private val pages: Pages,
    private val size: (Page) -> SizeF?,
    private val picture: (Page, RectF, Float) -> Bitmap,
    private val choosePhoto: (Intent) -> Unit,
    private val chooseFolder: (Intent) -> Unit,
    private val closed: () -> Unit,
) : EditView.Listener {
    val view: View = activity.layoutInflater.inflate(R.layout.edit, null)

    /** The page on the screen, or -1 if the grid shows. */
    var id = -1
        private set
    private val sheet: EditView = view.findViewById(R.id.edit_page)
    private val signatures = Signatures(activity)
    private var selected = -1
    private var stepsBefore = 0
    private var color = inks[0].second
    private var textSize = 0f // The size of your last text, so that all answers on a form look the same.
    private var waiting: Signature? = null // From a photo. The page may not be open again yet.

    init {
        sheet.listener = this
        view.findViewById<View>(Ui.id.title).accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        click(Ui.id.back) { close() }
        click(R.id.edit_done) { close() }
        click(R.id.undo_mark) { undo() }
        click(R.id.page_before) { step(-1) }
        click(R.id.page_after) { step(1) }
        click(R.id.add_text) { askText(null) }
        click(R.id.sign) { sign() }
        click(R.id.change_mark) { askChange() }
        click(R.id.delete_mark) { act(selected, R.id.erase) }
        for ((button, ink) in inks) {
            view.findViewById<ColorDot>(button).color = ink
            click(button) {
                color = ink
                change(selected, page!!.marks[selected].copy(color = ink))
            }
        }
    }

    private fun click(button: Int, action: () -> Unit) = view.findViewById<View>(button).setOnClickListener { action() }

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
        view.visibility = View.GONE
        closed()
    }

    fun back() {
        if (selected < 0) return close()
        select(-1)
    }

    private fun show() {
        val page = page ?: return close()
        sheet.show(page, size(page)!!, selected)
        val place = pages.all.indexOf(page)
        val mark = page.marks.getOrNull(selected)
        view.findViewById<TextView>(Ui.id.title).run {
            val new = activity.getString(R.string.page_of, place + 1, pages.all.size)
            if (text.toString() != new) text = new // A screen reader says each change.
        }
        fun show(id: Int, on: Boolean, off: Int = View.GONE) {
            view.findViewById<View>(id).visibility = if (on) View.VISIBLE else off
        }
        show(R.id.undo_mark, pages.steps > stepsBefore, View.INVISIBLE)
        show(R.id.page_before, pages.all.size > 1)
        show(R.id.page_after, pages.all.size > 1)
        for ((button, on) in listOf(R.id.page_before to (place > 0), R.id.page_after to (place < pages.all.size - 1))) view.findViewById<View>(button).run {
            isEnabled = on
            alpha = if (on) 1f else 0.4f
        }
        show(R.id.for_page, mark == null)
        show(R.id.for_mark, mark != null)
        show(R.id.change_mark, mark?.thing is Words)
        view.findViewById<TextView>(R.id.edit_help).setText(if (mark == null) R.string.edit_help else R.string.mark_help)
        for ((button, ink) in inks) view.findViewById<View>(button).isSelected = mark?.color == ink
    }

    private fun select(place: Int) {
        selected = place
        show()
    }

    private fun step(by: Int) {
        var place = pages.all.indexOfFirst { it.id == id } + by
        while (place in pages.all.indices && size(pages.all[place]) == null) place += by
        val next = pages.all.getOrNull(place) ?: return tell(R.string.cannot_edit)
        id = next.id
        select(-1)
    }

    private fun undo() {
        val old = pages.all
        pages.undo()
        // The step can be on another page. Show that one.
        pages.all.zip(old).find { (now, before) -> now != before }?.let { id = it.first.id }
        select(-1)
    }

    private fun change(marks: List<Mark>) {
        pages.change(pages.all.map { if (it.id == id) it.copy(marks = marks) else it })
        show()
    }

    // What you do on the page

    override fun picture(page: Page, part: RectF, scale: Float) = picture.invoke(page, part, scale)

    override fun tapPage(x: Float, y: Float) {
        val size = size(page ?: return)!!
        if (selected >= 0) select(-1)
        else if (x in 0f..size.width && y in 0f..size.height) askText(x to y)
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

    // Text

    /** Asks for a new text. Without a place it goes to the middle of what you see. */
    private fun askText(at: Pair<Float, Float>?) = askText(R.string.text_title, R.string.put, "") { text ->
        val page = page ?: return@askText
        val size = size(page)!!
        val seen = if (page.turns % 2 == 0) size.width else size.height
        val scale = if (textSize > 0) textSize else 12 / Words.SIZE * min(size.width, size.height) / 595 // As 12 points on A4.
        val words = Words(text, seen * 0.9f / scale)
        val (x, y) = at ?: sheet.middle()
        // The text starts where you tapped.
        val (stepX, stepY) = if (at == null) 0f to 0f else turnStep(words.width * scale / 2, (words.height - words.line) * scale / 2, -page.turns)
        put(Mark(words, x + stepX, y + stepY, scale, (-page.turns).mod(4), color))
    }

    private fun askChange() {
        val place = selected
        val mark = page?.marks?.getOrNull(place) ?: return
        val old = mark.thing as? Words ?: return
        askText(R.string.text_title, R.string.change, old.text) { text ->
            val new = Words(text, old.wrap)
            // The start of the text stays where it is.
            val (x, y) = turnStep((new.width - old.width) * mark.scale / 2, (new.height - old.height) * mark.scale / 2, mark.turns)
            if (page?.marks?.getOrNull(place) == mark) change(place, mark.copy(thing = new, x = mark.x + x, y = mark.y + y).inside(size(page!!)!!))
        }
    }

    private fun askText(title: Int, yes: Int, text: String, done: (String) -> Unit) {
        lateinit var ask: Ask
        ask = Ask(activity, title, "", yes) {
            ask.findViewById<TextView>(Ui.id.ask_field).text.toString().trim().takeIf { it.isNotEmpty() }?.let(done)
        }
        ask.input(R.string.text_hint, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES).run {
            maxLines = 5
            filters = arrayOf(InputFilter.LengthFilter(2000))
            setText(text)
            setSelection(length())
        }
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

    private fun put(signature: Signature) {
        val page = page ?: return
        val size = size(page)!!
        val seen = if (page.turns % 2 == 0) size.width else size.height
        val (x, y) = sheet.middle()
        put(Mark(signature, x, y, min(seen * 0.35f / signature.width, seen * 0.2f / signature.height), (-page.turns).mod(4), color))
    }

    private fun sign() = disk.execute {
        val all = signatures.all().map { (file, signature) -> Triple(file, signature, signature.picture(600)) }
        activity.runOnUiThread {
            if (activity.isDestroyed || id < 0) return@runOnUiThread
            val ask = Ask(activity, R.string.sign, activity.getString(if (all.isEmpty()) R.string.sign_first else R.string.sign_again), R.string.draw) { draw() }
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
                choosePhoto(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"))
            })
            if (all.isNotEmpty()) ask.add(textButton(R.string.export) {
                ask.dismiss()
                chooseFolder(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE))
            })
            ask.show()
        }
    }

    private fun textButton(text: Int, action: () -> Unit) = TextView(activity, null, 0, Ui.style.TextButton).apply {
        setText(text)
        setOnClickListener { action() }
        layoutParams = ViewGroup.MarginLayoutParams(-1, -2).apply { topMargin = (8 * resources.displayMetrics.density).toInt() }
    }

    private fun draw() {
        lateinit var pad: Pad
        lateinit var clear: View
        val ask = Ask(activity, R.string.draw_title, "", R.string.use) { keep { signatures.add(pad.bytes) } }
        fun update() {
            for (button in listOf(ask.yes, clear)) {
                button.isEnabled = !pad.isEmpty
                button.alpha = if (pad.isEmpty) 0.4f else 1f
            }
        }
        pad = Pad(activity, ::update)
        pad.layoutParams = ViewGroup.MarginLayoutParams(-1, -2).apply { topMargin = (16 * activity.resources.displayMetrics.density).toInt() }
        clear = textButton(R.string.pad_clear) { pad.clear() }
        ask.add(pad)
        ask.add(clear)
        update()
        ask.setCanceledOnTouchOutside(false) // A line can end next to the card.
        ask.show()
    }

    fun usePhoto(uri: Uri) = keep { signatures.fromPhoto(uri) }

    /** Makes a signature, and then puts it on the page. */
    private fun keep(make: () -> Signature?) = disk.execute {
        var why = R.string.no_signature
        val new = try {
            make()
        } catch (e: Exception) { // Not a photo, or no space.
            why = R.string.cannot_keep
            null
        } catch (e: OutOfMemoryError) {
            null
        }
        activity.runOnUiThread {
            if (activity.isDestroyed) return@runOnUiThread
            if (new == null) tell(why) else if (id < 0) waiting = new else put(new)
        }
    }

    fun export(to: Uri) = disk.execute {
        val done = runCatching { signatures.export(to) }.isSuccess
        activity.runOnUiThread { tell(if (done) R.string.exported else R.string.cannot_export) }
    }

    private fun tell(text: Int) = Toast.makeText(activity.applicationContext, text, Toast.LENGTH_LONG).show()
}

/** A color to choose. It lies on white, like ink on paper, and the chosen one has a ring. */
class ColorDot(context: Context, attributes: AttributeSet) : View(context, attributes) {
    var color = 0
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        setBackgroundResource(android.util.TypedValue().also { context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, it, true) }.resourceId)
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
        circle(if (isSelected) 13 else 12, color)
    }
}
