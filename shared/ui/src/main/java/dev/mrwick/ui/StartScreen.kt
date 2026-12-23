package dev.mrwick.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Fills the window with [view], but keeps it away from the system bars. */
fun Activity.setScreen(view: View, params: FrameLayout.LayoutParams = FrameLayout.LayoutParams(-1, -1)) {
    val root = FrameLayout(this)
    root.fitsSystemWindows = true
    root.addView(view, params)
    setContentView(root)
}

/**
 * One of your things on the start screen. [picture] shows its page: null is an empty page, and a
 * [locked] thing shows a lock. [progress] goes from 0 to 1 and fills the spoon.
 */
class Row(
    val name: String,
    val detail: String,
    val picture: Bitmap?,
    val locked: Boolean,
    val progress: Float,
    val open: () -> Unit,
    val remove: () -> Unit,
)

/**
 * The start screen of every Teaspoon app: icon and name at the top, then your things and one round
 * button near the thumb. The icon and the name come from the manifest of the app.
 */
@SuppressLint("ViewConstructor")
class StartScreen(private val activity: Activity, heading: Int, empty: Int, button: Int) : LinearLayout(activity) {
    private val scroll: ViewGroup
    private val rows: ViewGroup

    /** The one round button. */
    val button: Button

    /** Clears the whole list. Ask first. */
    val clear: View

    init {
        orientation = VERTICAL
        activity.layoutInflater.inflate(R.layout.start, this)
        scroll = findViewById(R.id.scroll)
        rows = findViewById(R.id.rows)
        this.button = findViewById(R.id.button)
        clear = findViewById(R.id.clear)
        findViewById<ImageView>(R.id.icon).setImageResource(activity.applicationInfo.icon)
        findViewById<TextView>(R.id.app_name).setText(activity.applicationInfo.labelRes)
        findViewById<TextView>(R.id.heading).setText(heading)
        findViewById<TextView>(R.id.empty).setText(empty)
        this.button.setText(button)
        scroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) showNewest()
        }
    }

    fun showMessage(text: Int) = findViewById<TextView>(R.id.message).run {
        setText(text)
        visibility = VISIBLE
    }

    /** Shows [items], which has the newest one first. */
    fun show(items: List<Row>) {
        findViewById<View>(R.id.header).visibility = if (items.isEmpty()) GONE else VISIBLE
        findViewById<View>(R.id.empty).visibility = if (items.isEmpty()) VISIBLE else GONE
        rows.removeAllViews()
        for (item in items.asReversed()) {
            val row = activity.layoutInflater.inflate(R.layout.row, rows, false)
            row.findViewById<TextView>(R.id.name).text = item.name
            row.tooltipText = item.name // A long press shows a name that is too long for the row.
            row.findViewById<TextView>(R.id.detail).text = item.detail
            row.findViewById<ImageView>(R.id.preview).run {
                if (item.locked) {
                    setImageResource(R.drawable.page_locked)
                    contentDescription = resources.getString(R.string.locked)
                } else if (item.picture != null) setImageBitmap(item.picture)
            }
            row.findViewById<ImageView>(R.id.spoon).setImageLevel(4700 + (5300 * item.progress).toInt())
            row.setOnClickListener { item.open() }
            val remove = row.findViewById<View>(R.id.remove)
            remove.contentDescription = resources.getString(R.string.remove, item.name)
            remove.setOnClickListener { item.remove() }
            rows.addView(row)
        }
    }

    /** The newest one is at the bottom, near the thumb. */
    fun showNewest() {
        scroll.post { scroll.scrollTo(0, scroll.getChildAt(0).height) }
    }
}
