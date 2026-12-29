package dev.mrwick.pdf

import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import android.view.accessibility.AccessibilityNodeProvider
import dev.mrwick.pdfium.Pdfium

/** Room for the parts of one page in the numbers of the parts. */
private const val PARTS = 10_000

/**
 * Gives a screen reader the pages of [view] as parts to step through: for each page its number, then each paragraph.
 * It has only the pages near the screen and near the part that the screen reader is at. Each step moves these along,
 * so you can read on to the end of the document.
 */
class SpokenPages(private val view: PagesView) : AccessibilityNodeProvider() {
    private val texts = HashMap<Int, List<Paragraph>>() // The pages that are ready.
    private val loading = HashSet<Int>()
    private val main = Handler(Looper.getMainLooper())
    private var focused = -1 // The part that the screen reader is at.
    private var told = view.currentPage()
    private var hovered = -1 // The part under the finger.

    private val pages: List<Int>
        get() {
            val near = (view.visiblePages.first - 1..view.visiblePages.last + 1).toMutableSet()
            if (focused >= 0) near += focused / PARTS - 1..focused / PARTS + 1
            return near.filter { it in 0 until view.count }.sorted()
        }

    /** Reads the text of the pages near by, one page at a time, and forgets the other pages. */
    private fun load() {
        val near = pages
        texts.keys.retainAll(near.toSet())
        if (loading.isNotEmpty() || view.closed) return
        // The page that you hear is first, and then the one after it.
        val at = if (focused >= 0) focused / PARTS else view.currentPage()
        val page = near.filter { it !in texts }.minByOrNull { if (it >= at) it - at else view.count + at - it } ?: return
        loading += page
        Pdfium.thread.execute {
            val found = paragraphs(Pdfium.text(view.doc, page))
            main.post {
                loading -= page
                texts[page] = found.take(PARTS - 1)
                changed()
                load()
            }
        }
    }

    /** Tells the screen reader that the parts moved or that there are new ones. */
    fun changed() = view.sendAccessibilityEvent(AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)

    /** Call this after the pages moved. If you moved away from the part that you heard, it says the page. */
    @Suppress("DEPRECATION") // The new way needs a part that changes, and here none does.
    fun moved() {
        changed()
        val page = view.currentPage()
        if (page != told && (focused < 0 || focused / PARTS !in view.visiblePages)) {
            view.announceForAccessibility(view.resources.getString(R.string.page, page + 1, view.count))
        }
        told = page
    }

    /** The numbers of the parts, in reading order. */
    fun children() = pages.flatMap { page -> (0..(texts[page]?.size ?: 0)).map { page * PARTS + it } }

    override fun createAccessibilityNodeInfo(id: Int): AccessibilityNodeInfo? {
        if (id == HOST_VIEW_ID) {
            load()
            val info = AccessibilityNodeInfo.obtain(view)
            view.onInitializeAccessibilityNodeInfo(info)
            info.contentDescription = null // Each page has a part with its number.
            info.liveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE // Or it says all parts again after each change.
            for (part in children()) info.addChild(view, part)
            return info
        }
        val page = id / PARTS
        val text = texts[page]
        val paragraph = if (id % PARTS == 0) null else text?.getOrNull(id % PARTS - 1) ?: return null
        if (id < 0 || page >= view.count) return null
        val info = AccessibilityNodeInfo.obtain(view, id)
        info.setParent(view)
        info.packageName = view.context.packageName
        info.className = "android.widget.TextView"
        info.text = paragraph?.text ?: view.resources.getString(R.string.page, page + 1, view.count).let {
            if (text?.isEmpty() == true) view.resources.getString(R.string.page_no_text, it) else it
        }
        if (paragraph == null && Build.VERSION.SDK_INT >= 28) info.isHeading = true
        info.isEnabled = true
        info.isFocusable = true
        // A screen reader skips what it cannot see, but the next paragraph is often below the screen.
        info.isVisibleToUser = true
        info.isAccessibilityFocused = id == focused
        info.addAction(if (id == focused) AccessibilityAction.ACTION_CLEAR_ACCESSIBILITY_FOCUS else AccessibilityAction.ACTION_ACCESSIBILITY_FOCUS)
        if (paragraph != null) info.addAction(AccessibilityAction(R.id.copy_text, view.resources.getString(R.string.copy)))
        if (links(id).isNotEmpty()) info.addAction(AccessibilityAction(R.id.open_link, view.resources.getString(R.string.follow_link)))
        val spot = spot(id)
        // At least a thin line at the edge of the screen, because an empty box does not count as a part.
        spot.top = spot.top.coerceIn(0, view.height - 2)
        spot.bottom = spot.bottom.coerceIn(spot.top + 2, view.height)
        spot.left = spot.left.coerceIn(0, view.width - 2)
        spot.right = spot.right.coerceIn(spot.left + 2, view.width)
        @Suppress("DEPRECATION") info.setBoundsInParent(spot)
        val corner = IntArray(2).also(view::getLocationOnScreen)
        spot.offset(corner[0], corner[1])
        info.setBoundsInScreen(spot)
        return info
    }

    /** The links in a part. The number of a page has all links of the page, also those on a picture. */
    private fun links(id: Int) = texts[id / PARTS]?.getOrNull(id % PARTS - 1).let {
        view.linksIn(id / PARTS, if (it == null) RectF(0f, 0f, 1f, 1f) else RectF(it.left, it.top, it.right, it.bottom))
    }

    /** The place of a part in the view. The number of a page is at the top of the page. */
    private fun spot(id: Int): Rect {
        val it = texts[id / PARTS]?.getOrNull(id % PARTS - 1)
        return if (it != null) view.spot(id / PARTS, it.left, it.top, it.right, it.bottom)
        else view.spot(id / PARTS, 0f, 0f, 1f, 0.03f)
    }

    override fun performAction(id: Int, action: Int, arguments: Bundle?): Boolean {
        if (id == HOST_VIEW_ID) return view.performAccessibilityAction(action, arguments)
        when (action) {
            AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS -> {
                if (id == focused || id < 0 || id / PARTS >= view.count) return false
                focused = id
                view.show(spot(id))
                load()
                send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED)
                changed()
            }
            AccessibilityNodeInfo.ACTION_CLEAR_ACCESSIBILITY_FOCUS -> {
                if (id != focused) return false
                focused = -1
                send(id, AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUS_CLEARED)
            }
            R.id.copy_text -> view.context.copyText(texts[id / PARTS]?.getOrNull(id % PARTS - 1)?.text ?: return false)
            R.id.open_link -> view.onLinks(links(id).ifEmpty { return false })
            else -> return false
        }
        view.invalidate()
        return true
    }

    override fun findFocus(focus: Int): AccessibilityNodeInfo? =
        if (focus == AccessibilityNodeInfo.FOCUS_ACCESSIBILITY && focused >= 0) createAccessibilityNodeInfo(focused) else null

    /** A finger moves over the page. The screen reader says what is below it. */
    fun hover(event: MotionEvent): Boolean {
        val under = if (event.actionMasked == MotionEvent.ACTION_HOVER_EXIT) -1 else partAt(event.x.toInt(), event.y.toInt())
        if (under == hovered) return under >= 0
        val before = hovered
        hovered = under
        if (under >= 0) send(under, AccessibilityEvent.TYPE_VIEW_HOVER_ENTER)
        if (before >= 0) send(before, AccessibilityEvent.TYPE_VIEW_HOVER_EXIT)
        return true
    }

    private fun partAt(x: Int, y: Int): Int {
        for (page in view.visiblePages) {
            for (part in 1..(texts[page]?.size ?: 0)) {
                if (spot(page * PARTS + part).contains(x, y)) return page * PARTS + part
            }
            if (view.spot(page, 0f, 0f, 1f, 1f).contains(x, y)) return page * PARTS // An empty place says the page.
        }
        return -1
    }

    private fun send(id: Int, type: Int) {
        val event = AccessibilityEvent.obtain(type)
        event.packageName = view.context.packageName
        event.className = "android.widget.TextView"
        event.isEnabled = true
        event.setSource(view, id)
        (view.parent as? ViewGroup)?.requestSendAccessibilityEvent(view, event)
    }
}
