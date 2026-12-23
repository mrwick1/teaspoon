package dev.mrwick.ui

import android.view.DragEvent
import android.view.View
import android.widget.GridView
import kotlin.math.roundToInt

/**
 * Lets people drag the cells of a [GridView] to other places. The cells are numbered by an id. Call [start] when a long press
 * starts a drag. The other cells make space while you drag, so you see the new order before you let go. The grid scrolls
 * when you are near its edge.
 *
 * [show] gets the order to show and the ids that you drag, and the grid must show exactly that. The dragged cells should look faint.
 * [end] gets the final order after a drop, or null if the drag ended without one, such as outside the grid. Then the grid
 * must show the old order again.
 */
class GridDrag(
    private val grid: GridView,
    private val show: (order: List<Int>, dragged: Set<Int>) -> Unit,
    private val end: (order: List<Int>?) -> Unit,
) : View.OnDragListener {
    private var order = listOf<Int>()
    private var dragged = setOf<Int>()
    private var x = 0f
    private var y = 0f
    private var dropped = false
    private val scroll = object : Runnable {
        override fun run() {
            val edge = 56 * grid.resources.displayMetrics.density
            val step = when {
                y < edge -> y - edge
                y > grid.height - edge -> y - grid.height + edge
                else -> return
            }
            grid.scrollListBy((step / 4).roundToInt())
            move()
            grid.postOnAnimation(this)
        }
    }

    init {
        grid.setOnDragListener(this)
    }

    /** Starts to drag the cell [cell] with the ids [moving] together. [ids] is the order that the grid shows now. Returns false if it did not start. */
    fun start(cell: View, ids: List<Int>, moving: Set<Int>): Boolean {
        if (!cell.startDragAndDrop(null, View.DragShadowBuilder(cell), this, 0)) return false
        order = ids
        dragged = moving
        show(order, dragged)
        return true
    }

    private fun move() {
        val place = grid.pointToPosition(x.toInt(), y.toInt())
        if (place < 0 || order[place] in dragged) return
        // Count the places without the dragged cells, or a move to the right would stop one place early.
        val first = order.indexOfFirst { it in dragged }
        val before = order.take(place).count { it !in dragged }
        val new = moved(order, dragged, if (place > first) before + 1 else before)
        if (new == order) return
        order = new
        show(order, dragged)
    }

    override fun onDrag(view: View, event: DragEvent): Boolean {
        if (event.localState !== this) return false // Something from another app, or from another grid.
        when (event.action) {
            DragEvent.ACTION_DRAG_STARTED -> dropped = false
            DragEvent.ACTION_DRAG_LOCATION -> {
                x = event.x
                y = event.y
                move()
                grid.removeCallbacks(scroll)
                grid.postOnAnimation(scroll)
            }
            DragEvent.ACTION_DRAG_EXITED -> grid.removeCallbacks(scroll)
            DragEvent.ACTION_DROP -> dropped = true
            DragEvent.ACTION_DRAG_ENDED -> {
                grid.removeCallbacks(scroll)
                dragged = emptySet()
                end(if (dropped) order else null)
            }
        }
        return true
    }

    companion object {
        /** [order] with the ids [moving] together at place [to], counted after you take them out. */
        fun moved(order: List<Int>, moving: Set<Int>, to: Int): List<Int> {
            val (taken, rest) = order.partition { it in moving }
            val at = to.coerceIn(0, rest.size)
            return rest.take(at) + taken + rest.drop(at)
        }
    }
}
