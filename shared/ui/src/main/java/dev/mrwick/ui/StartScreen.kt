package dev.mrwick.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextView
import java.io.File

private const val PRIVACY_POLICY = "https://github.com/mrwick1/teaspoon/blob/main/docs/privacy.md"

/** Fills the window with [view], but keeps it away from the system bars. */
fun Activity.setScreen(view: View, params: FrameLayout.LayoutParams = FrameLayout.LayoutParams(-1, -1)) {
    val root = FrameLayout(this)
    root.fitsSystemWindows = true
    root.addView(view, params)
    setContentView(root)
}

/** A short version of the privacy policy. "Read all" opens the whole policy in the browser. [onError] gets the text for a phone without a browser. */
fun Activity.askPrivacy(onError: (Int) -> Unit) = Ask(this, R.string.privacy, getString(R.string.privacy_text), R.string.privacy_read, R.string.privacy_close) {
    try {
        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(PRIVACY_POLICY)))
    } catch (e: RuntimeException) { // No browser on the phone.
        onError(R.string.privacy_cannot_open)
    }
}.show()

/**
 * One of your things on the start screen. [picture] is the file with its page: without it the page is
 * empty, and a [locked] thing shows a lock. [progress] goes from 0 to 1 and fills the line, and
 * without it there is no line. [short] is [detail]
 * for a tile, which has less space.
 */
class Row(
    val name: String,
    val detail: String,
    val picture: File?,
    val locked: Boolean,
    val progress: Float?,
    val open: () -> Unit,
    val remove: () -> Unit,
    val short: String = detail,
)

/**
 * The start screen of every Teaspoon app: icon and name at the top, then your things and one round
 * button near the thumb. An app with two ways to begin has a white [second] button next to it. Only the list scrolls. The icon and the name come from the manifest of the app.
 */
@SuppressLint("ViewConstructor")
class StartScreen(private val activity: Activity, heading: Int, empty: Int, button: Int, second: Int? = null) : LinearLayout(activity) {
    private val scroll: ViewGroup
    private val rows: ViewGroup
    private val settings = activity.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var items = emptyList<Row>()

    /** The main button. */
    val button: Button

    /** Hidden if the app has only one. */
    val second: Button

    /** Clears the whole list. Ask first. */
    val clear: View

    init {
        orientation = VERTICAL
        activity.layoutInflater.inflate(R.layout.start, this)
        scroll = findViewById(R.id.scroll)
        rows = findViewById(R.id.rows)
        this.button = findViewById(R.id.button)
        this.second = findViewById(R.id.second)
        clear = findViewById(R.id.clear)
        findViewById<ImageView>(R.id.icon).setImageResource(activity.applicationInfo.icon)
        findViewById<TextView>(R.id.app_name).setText(activity.applicationInfo.labelRes)
        findViewById<TextView>(R.id.heading).setText(heading)
        findViewById<TextView>(R.id.empty).setText(empty)
        this.button.setText(button)
        if (second == null) this.second.visibility = GONE else this.second.setText(second)
        showBrand(resources.configuration)
        for (link in listOf(R.id.privacy, R.id.privacy_small)) findViewById<View>(link).setOnClickListener { activity.askPrivacy(::showMessage) }
        findViewById<View>(R.id.view).setOnClickListener {
            settings.edit().putBoolean("tiles", !settings.getBoolean("tiles", false)).apply()
            show(items)
            showNewest()
        }
        scroll.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) showNewest()
        }
    }

    // The activity keeps this view when you turn the phone.
    override fun onConfigurationChanged(new: Configuration) {
        super.onConfigurationChanged(new)
        showBrand(new)
        show(items) // Another number of tiles fits next to each other.
    }

    /** On a phone on its side, the icon and the name would leave no space for the list. */
    private fun showBrand(screen: Configuration) {
        findViewById<View>(R.id.brand).visibility = if (screen.screenHeightDp < 480) GONE else VISIBLE
    }

    /** Large with the promise while the list is empty. With things in the list, one small line, so they get the space. */
    private fun sizeBrand(small: Boolean) {
        fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
        val side = resources.getDimensionPixelSize(R.dimen.side)
        findViewById<View>(R.id.brand).setPaddingRelative(side, dp(if (small) 16 else 32), side, 0)
        findViewById<LinearLayout>(R.id.name_line).orientation = if (small) HORIZONTAL else VERTICAL
        val size = dp(if (small) 32 else 48)
        findViewById<View>(R.id.icon).layoutParams = LayoutParams(size, size)
        findViewById<View>(R.id.app_name).layoutParams = LayoutParams(if (small) 0 else LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, if (small) 1f else 0f).apply {
            if (small) marginStart = dp(12) else topMargin = dp(12)
        }
        findViewById<View>(R.id.promise).visibility = if (small) GONE else VISIBLE
        findViewById<View>(R.id.privacy).visibility = if (small) GONE else VISIBLE
        findViewById<View>(R.id.privacy_small).visibility = if (small) VISIBLE else GONE
    }

    fun showMessage(text: Int) = findViewById<TextView>(R.id.message).run {
        setText(text)
        visibility = VISIBLE
    }

    /** Shows [items], which has the newest one first. */
    fun show(items: List<Row>) {
        this.items = items
        sizeBrand(small = items.isNotEmpty())
        val tiles = settings.getBoolean("tiles", false)
        findViewById<View>(R.id.header).visibility = if (items.isEmpty()) GONE else VISIBLE
        findViewById<View>(R.id.empty).visibility = if (items.isEmpty()) VISIBLE else GONE
        findViewById<ImageView>(R.id.view).run {
            setImageResource(if (tiles) R.drawable.as_list else R.drawable.as_tiles)
            contentDescription = resources.getString(if (tiles) R.string.as_list else R.string.as_tiles)
            tooltipText = contentDescription
        }
        rows.removeAllViews()
        if (!tiles) return items.asReversed().forEach { rows.addView(fill(R.layout.row, rows, it)) }
        // The rows start 12 dp left of the text on this screen, and a tile has that space on its left.
        val gap = (12 * resources.displayMetrics.density).toInt()
        val space = resources.displayMetrics.widthPixels - 2 * resources.getDimensionPixelSize(R.dimen.side) + gap
        val columns = (space / (9 * gap)).coerceAtLeast(2)
        // The newest one is at the end of the last line, so only the first line can have empty places.
        for (line in items.chunked(columns).asReversed()) {
            val box = LinearLayout(activity)
            box.setPaddingRelative(0, 0, gap, 0)
            line.asReversed().forEach { box.addView(fill(R.layout.tile, box, it)) }
            repeat(columns - line.size) { box.addView(Space(activity), LayoutParams(0, 0, 1f)) }
            rows.addView(box)
        }
    }

    private fun fill(layout: Int, parent: ViewGroup, item: Row): View {
        val view = activity.layoutInflater.inflate(layout, parent, false)
        view.findViewById<TextView>(R.id.name).text = item.name
        view.tooltipText = item.name // A long press shows a name that is too long.
        // Without this, a screen reader says the name twice.
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                if (Build.VERSION.SDK_INT >= 28) info.tooltipText = null
            }
        }
        view.findViewById<TextView>(R.id.detail).run {
            text = if (layout == R.layout.tile) item.short else item.detail
            contentDescription = item.detail
        }
        view.findViewById<ImageView>(R.id.preview).run {
            if (item.locked) {
                setImageResource(R.drawable.page_locked)
                contentDescription = resources.getString(R.string.locked)
            } else item.picture?.let { BitmapFactory.decodeFile(it.path) }?.let {
                // The file has the size of a tile. To shrink it once for a row is faster than on each draw.
                val scale = minOf(layoutParams.width.toFloat() / it.width, layoutParams.height.toFloat() / it.height)
                setImageBitmap(if (scale >= 1) it else Bitmap.createScaledBitmap(it, (it.width * scale).toInt().coerceAtLeast(1), (it.height * scale).toInt().coerceAtLeast(1), true))
            }
        }
        // At level 0, Android can show a full line.
        view.findViewById<ImageView>(R.id.progress).run {
            if (item.progress == null) visibility = GONE else setImageLevel((10000 * item.progress).toInt().coerceAtLeast(1))
        }
        view.setOnClickListener { item.open() }
        val remove = view.findViewById<View>(R.id.remove)
        remove.contentDescription = resources.getString(R.string.remove, item.name)
        remove.setOnClickListener { item.remove() }
        return view
    }

    /** The newest one is at the bottom, near the thumb. */
    fun showNewest() {
        scroll.post { scroll.scrollTo(0, scroll.getChildAt(0).height) }
    }
}
