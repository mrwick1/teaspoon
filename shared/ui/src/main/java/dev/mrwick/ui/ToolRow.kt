package dev.mrwick.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.View.MeasureSpec.EXACTLY
import android.view.View.MeasureSpec.UNSPECIFIED
import android.view.View.MeasureSpec.makeMeasureSpec
import android.view.ViewGroup
import android.widget.TextView

/**
 * A row of buttons of the same size, with an icon above each text. Each child is a TextView with the style `ToolButton` and an
 * `android:drawableTop`. If a text does not fit, because it is large or the screen is narrow, the buttons go in two rows without icons.
 */
class ToolRow(context: Context, attributes: AttributeSet? = null) : ViewGroup(context, attributes) {
    private var icons = emptyMap<TextView, Drawable?>()
    private var rows = emptyList<List<View>>()
    private var plain = false // The icons are away.

    override fun onFinishInflate() {
        super.onFinishInflate()
        icons = (0 until childCount).map { getChildAt(it) as TextView }.associateWith { it.compoundDrawables[1] }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val shown = icons.keys.filter { it.visibility != GONE }
        val any = makeMeasureSpec(0, UNSPECIFIED)
        val split = shown.size > 1 && shown.any { it.measure(any, any); it.measuredWidth > width / shown.size }
        if (split != plain) for ((button, icon) in icons) button.setCompoundDrawables(null, if (split) null else icon, null, null)
        plain = split
        rows = if (shown.isEmpty()) emptyList() else shown.chunked(if (split) (shown.size + 1) / 2 else shown.size)
        var height = 0
        for (row in rows) {
            val wide = makeMeasureSpec(width / row.size, EXACTLY)
            row.forEach { it.measure(wide, any) }
            val high = row.maxOf { it.measuredHeight }
            row.forEach { it.measure(wide, makeMeasureSpec(high, EXACTLY)) }
            height += high
        }
        setMeasuredDimension(width, resolveSize(height, heightSpec))
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        var y = 0
        for (row in rows) {
            for ((i, button) in row.withIndex()) {
                val x = button.measuredWidth * if (layoutDirection == LAYOUT_DIRECTION_RTL) row.size - 1 - i else i
                button.layout(x, y, x + button.measuredWidth, y + button.measuredHeight)
            }
            y += row[0].measuredHeight
        }
    }
}
