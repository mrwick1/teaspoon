package dev.mrwick.scanner

import android.content.Context
import android.os.Bundle
import android.util.AttributeSet
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.widget.AdapterView
import android.widget.LinearLayout
import dev.mrwick.ui.R as Ui

/**
 * A page in the grid. A screen reader cannot drag, so it gets two actions that call [move] with -1 or 1.
 * It also adds the click itself, because a grid does that only for cells made after the screen reader started.
 */
class Cell(context: Context, attrs: AttributeSet) : LinearLayout(context, attrs) {
    var earlier = false
    var later = false
    var move: (Int) -> Boolean = { false }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isClickable = true
        info.addAction(AccessibilityAction.ACTION_CLICK)
        if (earlier) info.addAction(AccessibilityAction(R.id.move_earlier, resources.getString(Ui.string.move_earlier)))
        if (later) info.addAction(AccessibilityAction(R.id.move_later, resources.getString(Ui.string.move_later)))
    }

    override fun performAccessibilityAction(action: Int, extras: Bundle?) = when (action) {
        AccessibilityNodeInfo.ACTION_CLICK -> (parent as? AdapterView<*>)?.run { performItemClick(this@Cell, getPositionForView(this@Cell), 0) } ?: false
        R.id.move_earlier -> earlier && move(-1)
        R.id.move_later -> later && move(1)
        else -> super.performAccessibilityAction(action, extras)
    }
}
