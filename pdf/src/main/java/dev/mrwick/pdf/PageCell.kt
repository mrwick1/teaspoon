package dev.mrwick.pdf

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Bundle
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.AdapterView
import dev.mrwick.ui.R as Ui
import kotlin.math.min

/**
 * A small page with its number below. A selected page has a frame and a tick. A screen reader cannot
 * drag, so it gets two actions that call [move] with -1 or 1.
 */
@SuppressLint("ViewConstructor")
class PageCell(context: Context, private val move: (PageCell, Int) -> Boolean) : View(context) {
    /** The page as it is in the file. This view turns it. */
    var picture: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }
    var page: Page? = null
        private set
    private var number = ""
    private var ratio = 1f // Height by width, before the turns.
    private var points = 0f // The width before the turns, as in the file.
    private var chosen = false

    private val density = resources.displayMetrics.density
    private val paper = Paint().apply { color = Color.WHITE }
    private val smooth = Paint(Paint.FILTER_BITMAP_FLAG)
    private val brand = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = 3 * density }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 2 * density
        strokeCap = Paint.Cap.ROUND
    }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        fontFeatureSettings = "tnum"
    }
    private val box = RectF()

    fun show(page: Page, place: Int, ratio: Float, points: Float, chosen: Boolean) {
        this.page = page
        this.ratio = ratio
        this.points = points
        this.chosen = chosen
        number = "%d".format(place + 1)
        contentDescription = resources.getString(R.string.page_number, place + 1)
        // Read here, so that they follow dark mode.
        brand.color = context.getColor(Ui.color.brand_text)
        text.color = context.getColor(if (chosen) Ui.color.brand_text else Ui.color.text)
        text.textSize = 14 * resources.displayMetrics.scaledDensity
        text.isFakeBoldText = chosen
        invalidate()
    }

    private val textSpace get() = 14 * resources.displayMetrics.scaledDensity + 12 * density

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        setMeasuredDimension(width, (width * 1.25f + textSpace).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val turns = page?.turns ?: return
        val edge = 8 * density
        val roomX = width - 2 * edge
        val roomY = height - textSpace - edge
        val sideways = turns % 2 == 1
        // The size of the page before the turn. After it, the page must fit the room.
        val w = if (sideways) min(roomY, roomX / ratio) else min(roomX, roomY / ratio)
        val h = w * ratio
        val middleX = width / 2f
        val middleY = edge + roomY / 2
        box.set(-w / 2, -h / 2, w / 2, h / 2)
        canvas.save()
        canvas.translate(middleX, middleY)
        canvas.rotate(90f * turns)
        canvas.drawRect(box, paper)
        picture?.let { canvas.drawBitmap(it, null, box, smooth) }
        page?.marks?.takeIf { it.isNotEmpty() }?.let {
            canvas.save()
            canvas.clipRect(box)
            canvas.translate(box.left, box.top)
            canvas.scale(w / points, w / points)
            it.forEach { mark -> mark.draw(canvas) }
            canvas.restore()
        }
        if (chosen) {
            brand.style = Paint.Style.STROKE
            canvas.drawRect(box, brand)
        }
        canvas.restore()
        if (chosen) {
            val x = middleX + (if (sideways) h else w) / 2 - 6 * density
            val y = middleY - (if (sideways) w else h) / 2 + 6 * density
            brand.style = Paint.Style.FILL
            canvas.drawCircle(x, y, 10 * density, brand)
            tick.color = context.getColor(Ui.color.surface)
            canvas.drawLines(
                floatArrayOf(x - 4 * density, y, x - density, y + 3 * density, x - density, y + 3 * density, x + 4.5f * density, y - 3 * density), tick
            )
        }
        canvas.drawText(number, middleX, height - 6 * density - text.descent(), text)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        info.isChecked = chosen
        info.isClickable = true
        info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.move_earlier, resources.getString(Ui.string.move_earlier)))
        info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.move_later, resources.getString(Ui.string.move_later)))
    }

    // The grid adds the click to its cells itself, but not to cells from before the screen reader started.
    override fun performAccessibilityAction(action: Int, extras: Bundle?) = when (action) {
        AccessibilityNodeInfo.ACTION_CLICK -> (parent as? AdapterView<*>)?.run { performItemClick(this@PageCell, getPositionForView(this@PageCell), 0) } ?: false
        R.id.move_earlier -> move(this, -1)
        R.id.move_later -> move(this, 1)
        else -> super.performAccessibilityAction(action, extras)
    }
}
