package dev.mrwick.documents

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.OverScroller
import android.widget.TextView
import dev.mrwick.ui.R as Ui
import java.util.IdentityHashMap
import kotlin.math.abs

/**
 * The text of the document, one paragraph below the other. Only the ones on the screen have a view, so
 * a long document needs no more memory than a short one.
 */
@SuppressLint("ViewConstructor")
class DocView(private val activity: Activity, private val painter: Painter) : ViewGroup(activity) {
    private val body = painter.body

    /** Something changed: the text, or the paragraph that you type in. */
    var onChange: () -> Unit = {}
    /** You tried to change a part that you can only read. */
    var onLocked: () -> Unit = {}
    var onSize: (Float) -> Unit = {}
    /** The places of the search for a paragraph, and the one that is chosen. */
    var finds: (Par) -> Pair<List<IntRange>, IntRange?> = { emptyList<IntRange>() to null }

    private val views = IdentityHashMap<Item, View>()
    private var first = 0 // The first item on the screen.
    private var top = 0 // Where it starts. Less than 0 if a part of it is above the screen.
    private var last = 0 // The last item on the screen.
    private var goal = -1f // A place to go to, once we know our size.

    var editing = false
        set(value) {
            if (field == value) return
            commit()
            field = value
            rebuild()
        }

    init {
        setBackgroundColor(activity.getColor(Ui.color.surface))
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        clipToPadding = false
    }

    // Place

    /** The place in the document: the number of the first item, and how much of it is above the screen. */
    var position: Float
        get() = if (goal >= 0) goal else first + (views[body.items.getOrNull(first)]?.height?.takeIf { it > 0 }?.let { (-top.toFloat() / it).coerceIn(0f, 0.999f) } ?: 0f)
        set(value) {
            goal = value
            requestLayout()
        }

    /** The last item that you can see. */
    val end get() = last

    fun goTo(item: Item) {
        val at = body.items.indexOfFirst { it === item }
        if (at < 0) return
        val view = views[item]
        if (at in first..last && view != null && view.top >= 0 && view.bottom <= height) return
        first = at
        top = height / 5 // Some text above it says where you are.
        scroller.forceFinished(true)
        requestLayout()
    }

    fun itemOf(par: Par): Item = par.box.row ?: par

    // Layout

    override fun onMeasure(width: Int, height: Int) = setMeasuredDimension(MeasureSpec.getSize(width), MeasureSpec.getSize(height))

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        if (width != oldWidth && oldWidth > 0) post(::rebuild) // The pictures and the tables have another size now.
        if (height < oldHeight) post { editor()?.showCaret() } // The keyboard came up.
    }

    private fun view(at: Int): View {
        val item = body.items[at]
        val view = views.getOrPut(item) { build(item).also { addViewInLayout(it, -1, generateDefaultLayoutParams(), true) } }
        view.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED))
        return view
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val size = body.items.size
        if (size == 0 || width == 0) return
        val edge = painter.dp(16)
        if (goal >= 0) {
            first = goal.toInt().coerceIn(0, size - 1)
            top = -((goal - goal.toInt()) * view(first).measuredHeight).toInt()
            if (goal == 0f) top = edge
            goal = -1f
        }
        first = first.coerceIn(0, size - 1)
        fillUp(edge)
        while (first < size - 1) {
            val height = view(first).measuredHeight
            if (top + height >= 0) break
            top += height
            first++
        }
        var y = down()
        if (last == size - 1 && y < height - 3 * edge) { // Below the end, there is only a small space.
            top += height - 3 * edge - y
            fillUp(edge)
            y = down()
        }
        var at = top
        val shown = IdentityHashMap<Item, Boolean>()
        for (i in first..last) {
            val view = view(i)
            view.layout(0, at, width, at + view.measuredHeight)
            at += view.measuredHeight
            shown[body.items[i]] = true
        }
        for ((item, view) in views.entries.toList()) if (item !in shown) {
            if (view.hasFocus()) view.layout(0, -view.measuredHeight - height, width, -height) // The keyboard would close without it.
            else {
                views.remove(item)
                removeViewInLayout(view)
            }
        }
    }

    private fun fillUp(edge: Int) {
        while (top > 0 && first > 0) top -= view(--first).measuredHeight
        if (first == 0 && top > edge) top = edge
    }

    /** Finds the last item on the screen. Returns where it ends. */
    private fun down(): Int {
        var y = top
        last = first
        while (true) {
            y += view(last).measuredHeight
            if (y >= height || last == body.items.size - 1) return y
            last++
        }
    }

    /** Makes all views again. You stay at the same place. */
    fun rebuild() {
        val place = position
        val focus = editor()
        val par = focus?.par
        val caret = focus?.selectionStart ?: 0
        views.clear()
        removeAllViewsInLayout()
        position = place
        if (par != null && editing) focus(par, caret)
        invalidate()
    }

    /** The search changed. */
    fun showFinds() {
        for (view in texts()) {
            val (all, chosen) = finds(view.tag as Par)
            val extras = view.extras()
            extras.found = all
            extras.chosen = chosen
            view.invalidate()
        }
    }

    private fun TextView.extras() = if (this is ParaEdit) extras else (this as ParaView).extras

    private fun texts(): List<TextView> {
        val all = ArrayList<TextView>()
        fun look(view: View) {
            if (view.tag is Par) all.add(view as TextView)
            else if (view is ViewGroup) for (i in 0 until view.childCount) look(view.getChildAt(i))
        }
        look(this)
        return all
    }

    fun redraw(part: String) = texts().forEach { painter.redraw(it, part) }

    // Views

    private fun build(item: Item): View = when (item) {
        is Par -> text(item, false, null, width)
        is Row -> row(item)
    }

    private fun text(par: Par, small: Boolean, back: Int?, width: Int): View {
        val para = painter.read(par)
        val shape = body.shape(par)
        val view = if (editing && para.editable && !par.locked) ParaEdit(par, para, shape, small, back, width) else ParaView(par, para, shape, small, back, width)
        if (para.boxes.isEmpty()) return view
        // A box floats somewhere on the paper. Here its text is below the paragraph.
        val all = LinearLayout(activity)
        all.orientation = LinearLayout.VERTICAL
        if (para.text.isNotBlank()) all.addView(view)
        for (text in para.boxes) all.addView(TextView(activity).apply {
            this.text = text
            textSize = painter.size * 0.875f
            setTextColor(activity.getColor(Ui.color.text))
            setTextIsSelectable(true)
            setBackgroundColor(activity.getColor(Ui.color.background))
            setPadding(painter.dp(12), painter.dp(8), painter.dp(12), painter.dp(8))
        }, LinearLayout.LayoutParams(-1, -2).apply { setMargins(painter.dp(if (small) 8 else 20), painter.dp(4), painter.dp(if (small) 8 else 20), painter.dp(4)) })
        return all
    }

    private fun row(row: Row): View {
        val table = row.table
        val side = painter.dp(20)
        val space = width - 2 * side
        val count = maxOf(table.columns.size, row.before + row.cells.sumOf { it.columns })
        val wanted = List(count) { table.columns.getOrNull(it)?.takeIf { w -> w > 0 } ?: 1000 }
        val all = wanted.sum()
        // The table gets the width of the screen, but no column gets too narrow to read. Then you can move it to the side.
        val least = (painter.dp(88) * painter.size / 16 * resources.configuration.fontScale).toInt()
        val widths = wanted.map { maxOf((space.toLong() * it / all).toInt(), minOf(least, (it * resources.displayMetrics.density / 12).toInt())) }
        val line = LinearLayout(activity)
        line.layoutDirection = if (table.rightToLeft) LAYOUT_DIRECTION_RTL else LAYOUT_DIRECTION_LTR
        var column = row.before
        if (row.before > 0) line.addView(View(activity), LinearLayout.LayoutParams(widths.take(row.before).sum(), 1))
        for (cell in row.cells) {
            val width = widths.subList(column.coerceAtMost(count), (column + cell.columns).coerceAtMost(count)).sum().coerceAtLeast(1)
            column += cell.columns
            val box = CellView(cell)
            val back = cell.back?.takeIf { it != Look.AUTO }
            if (back != null) box.setBackgroundColor(back)
            for (par in cell.pars) box.addView(text(par, true, back, width))
            line.addView(box, LinearLayout.LayoutParams(width, -1))
        }
        val holder = LinearLayout(activity) // Keeps the space at both sides when the row is narrower than the screen.
        holder.setPadding(side, 0, side, 0)
        holder.addView(line)
        if (widths.sum() <= space) return holder
        return RowView(table).apply { addView(holder) }
    }

    private inner class CellView(private val cell: Cell) : LinearLayout(activity) {
        private val line = Paint().also { it.color = activity.getColor(Ui.color.steel) }

        init {
            orientation = VERTICAL
            setPadding(0, painter.dp(4), 0, painter.dp(4))
            setWillNotDraw(false)
        }

        override fun onDraw(canvas: Canvas) {
            val one = resources.displayMetrics.density
            val w = width.toFloat()
            val h = height.toFloat()
            if (!cell.goesOn) canvas.drawRect(0f, 0f, w, one, line)
            canvas.drawRect(0f, 0f, one, h, line)
            canvas.drawRect(w - one, 0f, w, h, line)
            if (body.items.getOrNull(body.items.indexOfFirst { it === cell.box.row } + 1).let { it !is Row || it.table !== cell.box.row!!.table }) canvas.drawRect(0f, h - one, w, h, line)
        }
    }

    /** A row of a wide table. All rows of the table move to the side together. */
    private inner class RowView(val table: Table) : HorizontalScrollView(activity) {
        init {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            if (table.rightToLeft && table.scroll == 0) table.scroll = getChildAt(0).width - width
            scrollTo(table.scroll, 0)
        }

        override fun onScrollChanged(x: Int, y: Int, oldX: Int, oldY: Int) {
            super.onScrollChanged(x, y, oldX, oldY)
            if (x == table.scroll) return
            table.scroll = x
            for (view in views.values) if (view is RowView && view.table === table) view.scrollTo(x, 0)
        }
    }

    /** A paragraph to read. */
    private inner class ParaView(par: Par, para: Para, shape: Shape, small: Boolean, back: Int?, width: Int) : TextView(activity) {
        val extras: Extras

        init {
            tag = par
            extras = painter.place(this, shape, par.label, small, back)
            val dressed = SpannableStringBuilder(para.text)
            painter.dress(dressed, para, shape, back, (width - paddingLeft - paddingRight).coerceAtLeast(1), links = !editing)
            setText(dressed, BufferType.SPANNABLE)
            if (!editing) {
                setTextIsSelectable(true)
                if (para.marks.any { it.link != null } || para.runs.any { it.thing is Thing.Note }) movementMethod = LinkMovementMethod.getInstance()
                isFocusable = para.text.isNotEmpty()
            } else setOnClickListener { onLocked() }
            if (par.label != null || para.runs.any { it.thing != null }) contentDescription = painter.spoken(para, par.label)
            if (para.text.isBlank()) importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            if (Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = shape.outline.let { it != null && it < 9 }
            finds(par).let { extras.found = it.first; extras.chosen = it.second }
        }

        override fun onDraw(canvas: Canvas) {
            extras.draw(canvas)
            super.onDraw(canvas)
        }
    }

    /** The paragraphs that you can change. Each one has its own cursor, and Enter and Delete go over their borders. */
    @SuppressLint("AppCompatCustomView")
    inner class ParaEdit(par: Par, private var para: Para, private val shape: Shape, small: Boolean, private val back: Int?, width: Int) : EditText(activity) {
        var par = par
            private set
        val extras: Extras
        private val room: Int
        private var spans = emptyList<Any>()
        private var dirty = false
        /** You typed something that is not in the document yet. */
        val changed get() = dirty
        private var next: Run? = null // The look for the next letter, after a tap on Bold without a selection.
        private val soon = Runnable { commit() }

        init {
            tag = par
            background = null // Without the line below the text.
            extras = painter.place(this, shape, par.label, small, back)
            room = (width - paddingLeft - paddingRight).coerceAtLeast(1)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
            imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
            if (Build.VERSION.SDK_INT >= 26) importantForAutofill = IMPORTANT_FOR_AUTOFILL_NO
            if (Build.VERSION.SDK_INT >= 35) isLocalePreferredLineHeightForMinimumUsed = false // The lines stay where they were for reading.
            setText(para.text, BufferType.EDITABLE)
            dress()
            finds(par).let { extras.found = it.first; extras.chosen = it.second }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(text: CharSequence, start: Int, count: Int, after: Int) = Unit

                override fun onTextChanged(text: CharSequence, start: Int, before: Int, count: Int) = typed(text, start, before, count)

                override fun afterTextChanged(text: Editable) {
                    dress()
                    if ('\r' in para.text) post(::cut)
                }
            })
        }

        private fun dress() {
            val text = text
            spans.forEach(text::removeSpan)
            spans = painter.dress(text as Spannable, para, shape, back, room, links = false)
        }

        /** Keyboards change text in many ways, and often write a whole word again. So we compare, and change only what is new. */
        private fun typed(text: CharSequence, start: Int, before: Int, count: Int) {
            var from = start
            var old = before
            var new = count
            while (old > 0 && new > 0 && para.text[from] == text[from]) { from++; old--; new-- }
            while (old > 0 && new > 0 && para.text[from + old - 1] == text[from + new - 1]) { old--; new-- }
            if (old == 0 && new == 0) return
            // A line break from the keyboard starts a new paragraph. Until then it is \r here, because \n is a line break inside of one.
            val fresh = text.substring(from, from + new).replace('\n', '\r').replace("\uFFFC", " ")
            val look = next
            if (look != null && old == 0) para.change(from, 0, fresh, look) else para.change(from, old, fresh)
            next = null
            extras.found = emptyList()
            if (!dirty) postDelayed(soon, 1500)
            dirty = true
            onChange()
        }

        /** Puts what you typed in the document. */
        fun commit() {
            removeCallbacks(soon)
            if (!dirty || '\r' in para.text) return
            dirty = false
            val old = par
            par = body.new(para, old.box)
            tag = par
            body.edit(listOf(old), listOf(par))
            views.remove(old)?.let { views[par] = it }
            onChange()
        }

        private fun cut() {
            if ('\r' !in para.text) return
            removeCallbacks(soon)
            dirty = false
            val caret = selectionStart
            if (para.text.length == 1 && par.label != null) { // Enter in an empty line of a list ends the list.
                para.change(0, 1, "")
                return swap(listOf(par), listOf(para.unlisted()), 0, 0)
            }
            val parts = ArrayList<Para>()
            var rest = para
            var before = 0
            var focus = 0
            while (true) {
                val at = rest.text.indexOf('\r')
                if (at < 0) break
                rest.change(at, 1, "")
                val heading = shape.outline.let { it != null && it < 9 }
                val (a, b) = rest.split(at, normal = heading && at == rest.text.length && at > 0)
                parts.add(a)
                rest = b
                if (caret > before + at) { before += at + 1; focus = parts.size }
            }
            parts.add(rest)
            swap(listOf(par), parts, focus, (caret - before).coerceAtLeast(0))
        }

        /** Delete at the start of a paragraph. First it leaves its list, and then it goes to the end of the one before. */
        private fun deleteBack(): Boolean {
            if (selectionStart != 0 || selectionEnd != 0 || '\r' in para.text) return false
            commit()
            if (par.label != null) {
                swap(listOf(par), listOf(para.unlisted()), 0, 0)
                return true
            }
            val before = body.before(par) ?: return true
            val first = painter.read(before)
            if (!first.editable || before.locked) {
                if (para.text.isNotEmpty() || para.marks.isNotEmpty()) onLocked()
                return true
            }
            swap(listOf(before, par), listOf(first.join(para)), 0, first.text.length)
            return true
        }

        private fun swap(old: List<Par>, new: List<Para>, focus: Int, caret: Int) {
            val pars = new.map { body.new(it, par.box) }
            body.edit(old, pars)
            sync(pars[focus], caret)
            onChange()
        }

        fun has(flag: String): Boolean {
            val from = minOf(selectionStart, selectionEnd).coerceAtLeast(0)
            val to = maxOf(selectionStart, selectionEnd)
            val runs = if (to > from) para.runs.subList(from, minOf(to, para.runs.size)).filter { it.thing == null } else listOf(next ?: para.typing(from))
            return runs.isNotEmpty() && runs.all { painter.look(it).flag(flag) ?: inherited(flag) }
        }

        private fun Look.flag(flag: String) = when (flag) { "b" -> bold; "i" -> italic; else -> underline }

        private fun inherited(flag: String) = body.styles.look(par.shape.style).flag(flag) == true

        /** Without its own tag, the text looks like its styles say. */
        private fun inherited(run: Run, flag: String): Boolean = body.styles.text(painter.look(run).style).flag(flag) ?: inherited(flag)

        fun toggle(flag: String) {
            val on = !has(flag)
            val from = minOf(selectionStart, selectionEnd).coerceAtLeast(0)
            val to = maxOf(selectionStart, selectionEnd)
            if (from == to) {
                val now = next ?: para.typing(from)
                next = para.run { now.with(flag, on, inherited(now, flag)) }
            } else {
                para.format(from, to, flag, on) { inherited(it, flag) }
                dirty = true
                dress()
                commit()
            }
            onChange()
        }

        override fun onSelectionChanged(start: Int, end: Int) {
            super.onSelectionChanged(start, end)
            if (isAttachedToWindow && !dirty) next = null
            if (isAttachedToWindow) this@DocView.onChange()
        }

        override fun onFocusChanged(focused: Boolean, direction: Int, previous: Rect?) {
            super.onFocusChanged(focused, direction, previous)
            if (!focused) commit()
            onChange()
        }

        /** The looks of other apps do not fit in this file, so only the text comes in. */
        override fun onTextContextMenuItem(id: Int) = super.onTextContextMenuItem(if (id == android.R.id.paste) android.R.id.pasteAsPlainText else id)

        override fun onKeyDown(key: Int, event: KeyEvent): Boolean {
            if (key == KeyEvent.KEYCODE_DEL && deleteBack()) return true
            if (event.isCtrlPressed) when (key) {
                KeyEvent.KEYCODE_B -> if (!painter.plain) { toggle("b"); return true }
                KeyEvent.KEYCODE_I -> if (!painter.plain) { toggle("i"); return true }
                KeyEvent.KEYCODE_U -> if (!painter.plain) { toggle("u"); return true }
                KeyEvent.KEYCODE_Z -> { if (event.isShiftPressed) redo() else undo(); return true }
            }
            return super.onKeyDown(key, event)
        }

        override fun onKeyShortcut(key: Int, event: KeyEvent): Boolean {
            if (key == KeyEvent.KEYCODE_Z) { if (event.isShiftPressed) redo() else undo(); return true } // Android has its own undo, and that one knows only this paragraph.
            return super.onKeyShortcut(key, event)
        }

        override fun onCreateInputConnection(info: EditorInfo): InputConnection? {
            val connection = super.onCreateInputConnection(info) ?: return null
            info.imeOptions = info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION.inv() or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            return object : InputConnectionWrapper(connection, true) {
                override fun deleteSurroundingText(before: Int, after: Int) = before > 0 && after == 0 && deleteBack() || super.deleteSurroundingText(before, after)
                override fun deleteSurroundingTextInCodePoints(before: Int, after: Int) =
                    before > 0 && after == 0 && deleteBack() || super.deleteSurroundingTextInCodePoints(before, after)
            }
        }

        fun showCaret() {
            layout?.let { bringPointIntoView(selectionEnd.coerceAtLeast(0)) }
        }

        override fun onDraw(canvas: Canvas) {
            extras.draw(canvas)
            super.onDraw(canvas)
        }

        override fun onDetachedFromWindow() {
            removeCallbacks(soon)
            super.onDetachedFromWindow()
        }
    }

    // Changes

    /** The paragraph with the cursor. */
    fun editor(): ParaEdit? = findFocus() as? ParaEdit

    /** Puts the last typed letters in the document. */
    fun commit() = texts().forEach { (it as? ParaEdit)?.commit() }

    fun undo() {
        commit()
        after(body.undo() ?: return)
    }

    fun redo() {
        commit()
        after(body.redo() ?: return)
    }

    private fun after(edit: Body.Edit) {
        // The cursor goes behind the first thing that is different.
        val old = edit.old.joinToString("\n") { painter.read(it).text }
        val new = edit.new.map { painter.read(it).text.toString() }
        val same = new.joinToString("\n").let { all -> all.commonSuffixWith(old.drop(all.commonPrefixWith(old).length)).length.let { all.length - it } }
        var at = same
        var index = 0
        while (index < new.size - 1 && at > new[index].length) at -= new[index++].length + 1
        sync(edit.new[index], at)
        onChange()
    }

    /** Shows the items as they are now, and puts the cursor in [par]. */
    private fun sync(par: Par, caret: Int) {
        val now = IdentityHashMap<Item, Boolean>()
        body.items.forEach { now[it] = true }
        val stale = views.entries.filter { (item, view) ->
            item !in now || item is Row && (item === par.box.row || cells(view) != item.cells.flatMap { it.pars }) || item is Par && label(view) != item.label
        }.map { it.key to it.value }
        stale.forEach { views.remove(it.first) }
        focus(par, caret) // First the new cursor, so the keyboard stays open.
        stale.forEach { removeViewInLayout(it.second) }
        requestLayout()
        invalidate()
    }

    private fun cells(view: View): List<Any?> {
        val all = ArrayList<Any?>()
        fun look(view: View) { if (view.tag is Par) all.add(view.tag) else if (view is ViewGroup) for (i in 0 until view.childCount) look(view.getChildAt(i)) }
        look(view)
        return all
    }

    private fun label(view: View): String? = (view as? TextView)?.extras()?.label ?: ((view as? ViewGroup)?.getChildAt(0)?.takeIf { it.tag is Par } as? TextView)?.extras()?.label

    fun focus(par: Par, caret: Int) {
        val at = body.items.indexOfFirst { it === itemOf(par) }
        if (at < 0) return
        if (at !in first..last) { first = at; top = height / 5 }
        if (width == 0) return
        val view = view(at)
        val field = view.findViewWithTag<View>(par) as? ParaEdit ?: return
        field.requestFocus()
        field.setSelection(caret.coerceIn(0, field.length()))
        requestLayout()
        post { if (field.isAttachedToWindow) field.showCaret() }
    }

    /** Puts the cursor in the first paragraph on the screen that you can change. */
    fun focusFirst() = post {
        val field = texts().filterIsInstance<ParaEdit>().firstOrNull { val at = Rect(); it.getGlobalVisibleRect(at) && at.height() >= it.lineHeight }
        if (field == null) onLocked()
        else {
            field.requestFocus()
            activity.getSystemService(android.view.inputmethod.InputMethodManager::class.java).showSoftInput(field, 0)
        }
    }

    // Touch

    private val slop = ViewConfiguration.get(activity).scaledTouchSlop
    private val fastest = ViewConfiguration.get(activity).scaledMaximumFlingVelocity.toFloat()
    private val slowest = ViewConfiguration.get(activity).scaledMinimumFlingVelocity
    private val scroller = OverScroller(activity)
    private var speed: VelocityTracker? = null
    private var downY = 0f
    private var downX = 0f
    private var lastY = 0f
    private var moving = false
    private var onThumb = false
    private var flungTo = 0

    private val pinch = ScaleGestureDetector(activity, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        private var grown = 1f
        override fun onScaleBegin(detector: ScaleGestureDetector) = true.also { grown = 1f }
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            grown *= detector.scaleFactor
            if (grown in 0.92f..1.09f) return true
            resize(painter.size * grown)
            grown = 1f
            return true
        }
    }).apply { isQuickScaleEnabled = false }

    /** Changes the size of the text. */
    fun resize(size: Float) {
        val new = size.coerceIn(12f, 40f)
        if (new == painter.size) return
        commit()
        painter.size = new
        rebuild()
        onSize(new)
    }

    override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                lastY = event.y
                onThumb = thumbShown() && event.x > width - painter.dp(40) && abs(event.y - thumbY()) < painter.dp(36)
                moving = !scroller.isFinished || onThumb // A touch stops the page, and does nothing else.
                scroller.forceFinished(true)
                track(event, true)
            }
            MotionEvent.ACTION_POINTER_DOWN -> moving = true
            MotionEvent.ACTION_MOVE -> {
                track(event)
                if (!moving && abs(event.y - downY) > slop && abs(event.y - downY) > abs(event.x - downX)) {
                    moving = true
                    lastY = event.y
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> moving = false
        }
        return moving
    }

    private fun track(event: MotionEvent, new: Boolean = false) {
        if (new) { speed?.recycle(); speed = null }
        (speed ?: VelocityTracker.obtain().also { speed = it }).addMovement(event)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinch.onTouchEvent(event)
        track(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> lastY = event.y
            MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> lastY = Float.NaN
            MotionEvent.ACTION_MOVE -> {
                if (onThumb) {
                    val all = (body.items.size - 1).coerceAtLeast(1)
                    position = ((event.y - painter.dp(32)) / (height - painter.dp(64)).coerceAtLeast(1)).coerceIn(0f, 1f) * all
                    showThumb()
                } else if (event.pointerCount == 1) {
                    if (!moving && abs(event.y - downY) > slop) moving = true
                    if (moving && !lastY.isNaN()) move((lastY - event.y).toInt()).also { lastY = event.y } else if (moving) lastY = event.y
                }
            }
            MotionEvent.ACTION_UP -> {
                speed?.computeCurrentVelocity(1000, fastest)
                val y = speed?.yVelocity ?: 0f
                if (!onThumb && moving && abs(y) > slowest && !lastY.isNaN()) {
                    flungTo = 0
                    scroller.fling(0, 0, 0, -y.toInt(), 0, 0, Int.MIN_VALUE / 2, Int.MAX_VALUE / 2)
                    postInvalidateOnAnimation()
                }
                moving = false
                onThumb = false
            }
            MotionEvent.ACTION_CANCEL -> { moving = false; onThumb = false }
        }
        return true
    }

    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.actionMasked != MotionEvent.ACTION_SCROLL) return super.onGenericMotionEvent(event)
        move((-event.getAxisValue(MotionEvent.AXIS_VSCROLL) * painter.dp(64)).toInt())
        return true
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        move(scroller.currY - flungTo)
        flungTo = scroller.currY
        val atEnd = first == 0 && top >= 0 && scroller.finalY < 0 || last == body.items.size - 1 && scroller.finalY > 0 && !canScrollVertically(1)
        if (atEnd) scroller.forceFinished(true) else postInvalidateOnAnimation()
    }

    private fun move(by: Int) {
        if (by == 0) return
        top -= by
        showThumb()
        requestLayout()
        if (accessible.isEnabled) sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SCROLLED)
    }

    override fun canScrollVertically(direction: Int): Boolean =
        if (direction < 0) first > 0 || top < 0
        else last < body.items.size - 1 || (views[body.items.getOrNull(last)]?.bottom ?: 0) > height

    override fun requestChildRectangleOnScreen(child: View, box: Rect, now: Boolean): Boolean {
        if (moving || !scroller.isFinished) return false
        val item = views.entries.find { it.value === child }?.key ?: return false
        if (child.bottom <= -height / 2) { // It is far above or below, and you typed a letter.
            goTo(item)
            return true
        }
        val edge = painter.dp(24)
        val from = child.top + box.top
        val to = child.top + box.bottom
        val by = if (to + edge > height) to + edge - height else if (from < 0) from - edge else 0
        if (by != 0) move(by)
        return by != 0
    }

    // The handle at the side, for a fast way through a long document

    private var thumbUntil = 0L
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = activity.getColor(Ui.color.text_quiet) }

    private fun showThumb() {
        if (last - first > body.items.size / 3) return // Nearly all of it is on the screen.
        thumbUntil = System.currentTimeMillis() + 1500
        postInvalidateDelayed(1600)
    }

    private fun thumbShown() = System.currentTimeMillis() < thumbUntil

    private fun thumbY(): Float {
        val all = (body.items.size - 1 - (last - first)).coerceAtLeast(1)
        return painter.dp(32) + (height - painter.dp(64)) * (position / all).coerceIn(0f, 1f)
    }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        if (!thumbShown() && !onThumb) return
        val x = width - painter.dp(4).toFloat()
        val half = painter.dp(20)
        val wide = painter.dp(if (onThumb) 8 else 5).toFloat()
        canvas.drawRoundRect(x - wide, thumbY() - half, x, thumbY() + half, wide, wide, thumbPaint)
    }

    // Screen reader

    private val accessible = activity.getSystemService(Context.ACCESSIBILITY_SERVICE) as android.view.accessibility.AccessibilityManager

    /** The views are in the order in which they came. A screen reader needs the order of the text. */
    override fun addChildrenForAccessibility(children: ArrayList<View>) {
        super.addChildrenForAccessibility(children)
        val order = (0 until childCount).associate { getChildAt(it) to getChildAt(it).top }
        fun place(view: View): Int = order[view] ?: (view.parent as? View)?.let(::place) ?: 0
        children.sortBy(::place) // The things inside of a row stay in their order.
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.ListView"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isScrollable = true
        if (canScrollVertically(1)) info.addAction(AccessibilityAction.ACTION_SCROLL_FORWARD)
        if (canScrollVertically(-1)) info.addAction(AccessibilityAction.ACTION_SCROLL_BACKWARD)
    }

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.isScrollable = true
        event.fromIndex = first
        event.toIndex = last
        event.itemCount = body.items.size
    }

    override fun performAccessibilityAction(action: Int, arguments: Bundle?): Boolean {
        val way = when (action) {
            AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> 1
            AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -1
            else -> return super.performAccessibilityAction(action, arguments)
        }
        if (!canScrollVertically(way)) return false
        move(way * height * 4 / 5)
        return true
    }

    /** A small picture of the text for the list of recent files. */
    fun picture(width: Int, height: Int): android.graphics.Bitmap? {
        if (this.width == 0 || childCount == 0) return null
        val picture = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.RGB_565)
        val canvas = Canvas(picture)
        canvas.drawColor(Color.WHITE)
        canvas.scale(width.toFloat() / this.width, width.toFloat() / this.width)
        thumbUntil = 0
        draw(canvas)
        return picture
    }
}
