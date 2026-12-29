package dev.mrwick.documents

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Spannable
import android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
import android.text.TextPaint
import android.text.style.BackgroundColorSpan
import android.text.style.ClickableSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.RelativeSizeSpan
import android.text.style.ReplacementSpan
import android.text.style.StrikethroughSpan
import android.text.style.StyleSpan
import android.text.style.SubscriptSpan
import android.text.style.SuperscriptSpan
import android.text.style.TabStopSpan
import android.text.style.UnderlineSpan
import android.util.LruCache
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.TextView
import dev.mrwick.files.disk
import dev.mrwick.ui.R as Ui
import java.util.Collections

/** Turns the looks of the file into the looks of Android, in a size that fits the phone. */
class Painter(private val activity: Activity, private val doc: Doc, val body: Body) {
    /** The size of normal text in sp. */
    var size = 16f
    var openLink: (Link) -> Unit = {}
    var openNote: (Thing.Note) -> Unit = {}
    /** The picture with this name is ready, so [redraw] the paragraphs. */
    var ready: (String) -> Unit = {}

    private val density = activity.resources.displayMetrics.density
    private val surface = activity.getColor(Ui.color.surface)
    private val ink = activity.getColor(Ui.color.text)
    private val quiet = activity.getColor(Ui.color.text_quiet)
    private val accent = activity.getColor(Ui.color.brand_text)
    private val looks = HashMap<String, Look>()

    /** The size of most of the text in half points. A style can say 10 while all the text says 12. */
    private val normal = run {
        val count = HashMap<Int, Int>()
        for (par in body.pars.take(300)) {
            val para = read(par)
            val base = body.styles.look(par.shape.style).size ?: body.styles.size
            for (run in para.runs) count.merge(look(run).size ?: base, 1, Int::plus)
        }
        count.maxByOrNull { it.value }?.key ?: body.styles.size
    }

    /** Plain text cannot keep bold, italic or underline. */
    val plain get() = doc.plain

    fun dp(value: Int) = (value * density).toInt()

    fun read(par: Par) = Para.read(par.bytes, par.from, par.to, body.w, doc::picture)

    /** The look that the text itself has, with its named style. */
    @Synchronized
    fun look(run: Run): Look = looks.getOrPut(run.props) {
        if (run.props.isEmpty()) return@getOrPut Look.PLAIN
        val xml = Xml(run.props.toByteArray(), w = body.w)
        xml.next()
        Look.read(xml).let { body.styles.text(it.style).with(it) }
    }

    /** Sets up [view] for one paragraph. [small] is for tables. */
    fun place(view: TextView, shape: Shape, label: String?, small: Boolean, back: Int?): Extras {
        val base = body.styles.look(shape.style)
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, size * ratio(base.size ?: body.styles.size) * if (small) 0.875f else 1f)
        view.setTypeface(null, if (base.bold == true) (if (base.italic == true) Typeface.BOLD_ITALIC else Typeface.BOLD) else if (base.italic == true) Typeface.ITALIC else Typeface.NORMAL)
        view.setLineSpacing(0f, 1.15f)
        view.setTextColor(color(base.color, shape.back.solid() ?: back))
        view.textDirection = if (shape.rightToLeft == true) View.TEXT_DIRECTION_RTL else View.TEXT_DIRECTION_LTR
        view.layoutDirection = if (shape.rightToLeft == true) View.LAYOUT_DIRECTION_RTL else View.LAYOUT_DIRECTION_LTR
        view.gravity = when (shape.side) { Side.CENTER -> Gravity.CENTER_HORIZONTAL; Side.END -> Gravity.END; else -> Gravity.START }
        val side = if (small) dp(8) else dp(20)
        val most = activity.resources.displayMetrics.widthPixels / if (small) 12 else 4
        // A paper has more room at the sides than a phone, so a step to the side is smaller here.
        fun step(twips: Int?) = ((twips ?: 0) * density / 24).toInt().coerceIn(0, most)
        val extras = Extras(view, label, view.paint.measureText(label.orEmpty()), dp(8))
        val room = if (label == null) 0 else (extras.width + dp(8)).toInt()
        view.setPaddingRelative(side + maxOf(step(shape.start), room), gap(shape.before, small), side + step(shape.end), gap(shape.after, small))
        shape.back.solid()?.let(view::setBackgroundColor)
        return extras
    }

    private fun gap(twips: Int?, small: Boolean) = ((twips ?: 0) * density / 20).toInt().coerceIn(dp(if (small) 3 else 2), dp(24))

    private fun ratio(size: Int) = (size.toFloat() / normal).coerceIn(0.75f, 1.8f)

    private fun Int?.solid() = takeIf { it != null && it != Look.AUTO }

    /** Puts the looks of [para] on [text], and returns them. [links] says if a tap opens a link. */
    fun dress(text: Spannable, para: Para, shape: Shape, back: Int?, room: Int, links: Boolean): List<Any> {
        val spans = ArrayList<Any>()
        fun put(span: Any, from: Int, to: Int) {
            text.setSpan(span, from, to, SPAN_EXCLUSIVE_EXCLUSIVE)
            spans.add(span)
        }
        val base = body.styles.look(shape.style)
        val baseSize = base.size ?: body.styles.size
        var i = 0
        while (i < para.runs.size) {
            val run = para.runs[i]
            var end = i + 1
            while (end < para.runs.size && para.runs[end].same(run)) end++
            val direct = look(run)
            val look = base.with(direct)
            if (look.hidden == true) { put(Nothing, i, end); i = end; continue }
            val style = (if (look.bold == true) Typeface.BOLD else 0) or (if (look.italic == true) Typeface.ITALIC else 0)
            val baseStyle = (if (base.bold == true) Typeface.BOLD else 0) or (if (base.italic == true) Typeface.ITALIC else 0)
            if (style != baseStyle) put(Face(style), i, end)
            if (look.underline == true) put(UnderlineSpan(), i, end)
            if (look.strike == true) put(StrikethroughSpan(), i, end)
            val scale = ratio(look.size ?: baseSize) / ratio(baseSize) * if (look.raised == 1 || look.raised == -1) 0.7f else 1f
            if (scale != 1f) put(RelativeSizeSpan(scale), i, end)
            if (look.raised == 1) put(SuperscriptSpan(), i, end)
            if (look.raised == -1) put(SubscriptSpan(), i, end)
            val behind = look.back.solid()
            if (behind != null) put(BackgroundColorSpan(behind), i, end)
            if (look.color != base.color || behind != null) put(ForegroundColorSpan(color(look.color, behind ?: shape.back.solid() ?: back)), i, end)
            when (val thing = run.thing) {
                null -> Unit
                is Thing.Picture -> put(Shown(thing, room), i, end)
                is Thing.Note -> {
                    put(Said(thing.id), i, end)
                    if (links) put(Tap { openNote(thing) }, i, end)
                }
                is Thing.Sign -> put(Said(thing.text), i, end)
                is Thing.Unknown -> put(Shown(Thing.Picture(null, 0f, 0f, thing.words), room), i, end)
                Thing.PageBreak -> put(Break(room), i, end)
            }
            i = end
        }
        // Marks go from the start of a link to its end.
        var start: Mark? = null
        for (mark in para.marks) {
            if (mark.link != null) start = mark
            else if (mark.closes && start != null) {
                val link = start.link!!
                if (mark.at > start.at) {
                    if (links) put(Tap { openLink(link) }, start.at, mark.at)
                    put(ForegroundColorSpan(accent), start.at, mark.at)
                    put(UnderlineSpan(), start.at, mark.at)
                }
                start = null
            }
        }
        val first = shape.first ?: 0
        if (text.isNotEmpty()) {
            if (first > 0) put(LeadingMarginSpan.Standard((first * density / 24).toInt().coerceAtMost(dp(32)), 0), 0, text.length)
            if ('\t' in para.text) for (stop in 1..8) put(TabStopSpan.Standard(stop * dp(48)), 0, text.length)
        }
        return spans
    }

    /** What a screen reader says for the text and its pictures. */
    fun spoken(para: Para, label: String?): String {
        val all = StringBuilder()
        if (label != null) all.append(label).append(' ')
        para.text.forEachIndexed { i, c ->
            when (val thing = para.runs[i].thing) {
                null -> all.append(c)
                is Thing.Picture -> all.append(' ').append(thing.words ?: activity.getString(R.string.picture)).append(' ')
                is Thing.Unknown -> all.append(' ').append(thing.words ?: activity.getString(R.string.unknown)).append(' ')
                is Thing.Note -> all.append(' ').append(activity.getString(R.string.note, thing.id)).append(' ')
                is Thing.Sign -> all.append(thing.text)
                Thing.PageBreak -> all.append(' ')
            }
        }
        return all.toString()
    }

    /** The color of the file if you can read it on [back], or else a lighter or darker one. */
    private fun color(wanted: Int?, back: Int?): Int {
        val behind = back ?: surface
        if (wanted == null || wanted == Look.AUTO) return if (back == null) ink else if (Color.luminance(back) > 0.4f) Color.BLACK else Color.WHITE
        if (contrast(wanted, behind) >= 3) return wanted
        val hsv = FloatArray(3)
        Color.colorToHSV(wanted, hsv)
        val lighter = Color.luminance(behind) < 0.4f
        repeat(10) {
            if (lighter) { hsv[2] = minOf(1f, hsv[2] + 0.15f); hsv[1] = maxOf(0f, hsv[1] - 0.08f) } else hsv[2] *= 0.8f
            Color.HSVToColor(hsv).let { if (contrast(it, behind) >= 4.5) return it }
        }
        return if (lighter) Color.WHITE else Color.BLACK
    }

    private fun contrast(a: Int, b: Int): Float {
        val x = Color.luminance(a) + 0.05f
        val y = Color.luminance(b) + 0.05f
        return maxOf(x, y) / minOf(x, y)
    }

    // Pictures

    private val pictures = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val loading = Collections.synchronizedSet(HashSet<String>())
    private val broken = Collections.synchronizedSet(HashSet<String>())

    private fun picture(part: String, width: Int): Bitmap? {
        pictures.get(part)?.let { return it }
        if (part in broken || !loading.add(part)) return null
        disk.execute {
            val bitmap = try {
                val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                doc.stream(part)?.use { BitmapFactory.decodeStream(it, null, size) }
                val options = BitmapFactory.Options()
                options.inSampleSize = 1
                while (size.outWidth / (options.inSampleSize * 2) >= width || size.outWidth.toLong() * size.outHeight / options.inSampleSize / options.inSampleSize > 8_000_000) options.inSampleSize *= 2
                doc.stream(part)?.use { BitmapFactory.decodeStream(it, null, options) }
            } catch (e: Exception) { // The document is closed, or the picture is damaged.
                null
            } catch (e: OutOfMemoryError) {
                null
            }
            activity.runOnUiThread {
                if (bitmap == null) broken.add(part) else pictures.put(part, bitmap)
                loading.remove(part)
                ready(part)
            }
        }
        return null
    }

    /** Draws the picture [part] in [view]. A text view keeps its drawing until something in the text changes, so we set the picture again. */
    fun redraw(view: TextView, part: String) {
        val text = view.text as? Spannable ?: return
        for (span in text.getSpans(0, text.length, Shown::class.java)) if (span.thing.part == part) {
            text.setSpan(span, text.getSpanStart(span), text.getSpanEnd(span), SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** A picture as a letter in the text. Without its data, it is a gray box that says what it is. */
    private inner class Shown(val thing: Thing.Picture, room: Int) : ReplacementSpan() {
        private val width: Int
        private val height: Int

        init {
            // On paper, about 450 points of text fit next to each other. Here that is the width of the screen.
            val scale = maxOf(room / 450f, density)
            val wide = (if (thing.width > 0) thing.width * scale else dp(160).toFloat()).coerceAtLeast(1f)
            val high = (if (thing.height > 0) thing.height * scale else dp(48).toFloat()).coerceAtLeast(1f)
            val fit = minOf(1f, room / wide)
            width = (wide * fit).toInt().coerceAtLeast(1)
            height = (high * fit).toInt().coerceIn(1, 4 * activity.resources.displayMetrics.heightPixels)
        }

        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, metrics: Paint.FontMetricsInt?): Int {
            metrics?.run { ascent = -height; top = ascent; descent = 0; bottom = 0 }
            return width
        }

        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val box = RectF(x, y - height.toFloat(), x + width, y.toFloat())
            val bitmap = thing.part?.let { picture(it, width) }
            if (bitmap != null) return canvas.drawBitmap(bitmap, null, box, FILTER)
            val fill = Paint(Paint.ANTI_ALIAS_FLAG)
            fill.color = activity.getColor(Ui.color.background)
            canvas.drawRect(box, fill)
            if (thing.part != null && thing.part !in broken) return // Still loading.
            val words = TextPaint(Paint.ANTI_ALIAS_FLAG)
            words.color = quiet
            words.textSize = 12 * activity.resources.displayMetrics.scaledDensity
            val say = thing.words ?: activity.getString(if (thing.part == null) R.string.unknown else R.string.picture)
            val line = android.text.TextUtils.ellipsize(say, words, width - dp(16).toFloat(), android.text.TextUtils.TruncateAt.END)
            canvas.drawText(line, 0, line.length, x + dp(8), box.centerY() + words.textSize / 3, words)
        }
    }

    /** Text in the place of one letter. */
    private class Said(private val say: String) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, metrics: Paint.FontMetricsInt?): Int {
            if (metrics != null) paint.getFontMetricsInt(metrics)
            return paint.measureText(say).toInt()
        }

        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) =
            canvas.drawText(say, x, y.toFloat(), paint)
    }

    /** A thin line where a new page starts. */
    private inner class Break(private val room: Int) : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, metrics: Paint.FontMetricsInt?) = room - 1

        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) {
            val line = Paint()
            line.color = activity.getColor(Ui.color.steel)
            val middle = (top + bottom) / 2f
            canvas.drawRect(x, middle, x + room, middle + density, line)
        }
    }

    /** Hidden text. It stays in the file. */
    private object Nothing : ReplacementSpan() {
        override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, metrics: Paint.FontMetricsInt?) = 0
        override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int, paint: Paint) = Unit
    }

    /** Bold and italic, also to turn off what the paragraph has. [StyleSpan] can only add. */
    private class Face(private val style: Int) : StyleSpan(style) {
        override fun updateDrawState(paint: TextPaint) = set(paint)
        override fun updateMeasureState(paint: TextPaint) = set(paint)
        private fun set(paint: TextPaint) { paint.typeface = Typeface.create(Typeface.DEFAULT, style) }
    }

    private class Tap(private val act: () -> Unit) : ClickableSpan() {
        override fun onClick(view: View) = act()
        override fun updateDrawState(paint: TextPaint) = Unit
    }

    private companion object {
        val FILTER = Paint(Paint.FILTER_BITMAP_FLAG)
    }
}

/** What a paragraph has besides its text: the number of a list, and the marks of a search. */
class Extras(private val view: TextView, val label: String?, val width: Float, private val space: Int) {
    var found: List<IntRange> = emptyList()
    var chosen: IntRange? = null

    /** Draws below the text. */
    fun draw(canvas: Canvas) {
        val layout = view.layout ?: return
        if (found.isNotEmpty()) {
            val path = android.graphics.Path()
            canvas.save()
            canvas.translate(view.totalPaddingLeft.toFloat(), view.totalPaddingTop.toFloat())
            for (range in found) {
                if (range.last >= layout.text.length) continue
                layout.getSelectionPath(range.first, range.last + 1, path)
                canvas.drawPath(path, Paint().also { it.color = view.context.getColor(if (range == chosen) R.color.mark_selected else R.color.mark) })
            }
            canvas.restore()
        }
        if (label != null) {
            val paint = TextPaint(view.paint)
            paint.color = view.currentTextColor
            val y = view.totalPaddingTop + layout.getLineBaseline(0)
            val x = if (view.layoutDirection == View.LAYOUT_DIRECTION_RTL) view.width - view.totalPaddingRight + space else view.totalPaddingLeft - space - width.toInt()
            canvas.drawText(label, x.toFloat(), y.toFloat(), paint)
        }
    }
}
