package dev.mrwick.pdf

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.contents
import dev.mrwick.pdfium.links
import java.io.File
import java.util.concurrent.FutureTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Links, the table of contents, a jump to a page, and copy. */
@RunWith(AndroidJUnit4::class)
class GoAndCopyTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val context = phone.targetContext
    private var screen: Activity? = null

    @Before
    fun seeAllWindows() { // Also the bar for a selection.
        phone.uiAutomation.serviceInfo = phone.uiAutomation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
    }

    @After
    fun finish() { screen?.finish() }

    /**
     * Nine pages of 400 x 600. Page 1 has two lines of text, a link to page 7 and one to a website, and an address that
     * is only text. PDFium builds the table of the objects itself, because this file has none.
     */
    private fun pdf(): File {
        val kids = (0 until 9).joinToString(" ") { "${20 + it} 0 R" }
        val words = "BT /F1 20 Tf 40 500 Td (Green tea is good) Tj 0 -30 Td (Black tea is strong) Tj 0 -270 Td (See www.plain.example/tea now) Tj ET"
        val file = StringBuilder("%PDF-1.4\n")
        file.append("1 0 obj <</Type/Catalog/Pages 2 0 R/Outlines 5 0 R>> endobj\n")
        file.append("2 0 obj <</Type/Pages/Count 9/Kids[$kids]>> endobj\n")
        file.append("3 0 obj <</Type/Font/Subtype/Type1/BaseFont/Helvetica>> endobj\n")
        file.append("4 0 obj <</Length ${words.length}>> stream\n$words\nendstream endobj\n")
        file.append("5 0 obj <</First 6 0 R/Last 8 0 R/Count 3>> endobj\n")
        file.append("6 0 obj <</Title(Green)/Parent 5 0 R/Next 8 0 R/First 7 0 R/Last 7 0 R/Count 1/Dest[20 0 R/Fit]>> endobj\n")
        file.append("7 0 obj <</Title(Sencha)/Parent 6 0 R/Dest[22 0 R/XYZ 0 300 0]>> endobj\n")
        file.append("8 0 obj <</Title(Black)/Parent 5 0 R/Prev 6 0 R/A<</S/GoTo/D[27 0 R/Fit]>>>> endobj\n")
        file.append("9 0 obj <</Type/Annot/Subtype/Link/Rect[40 380 360 420]/Border[0 0 0]/Dest[26 0 R/XYZ 0 600 0]>> endobj\n")
        file.append("10 0 obj <</Type/Annot/Subtype/Link/Rect[40 280 360 320]/Border[0 0 0]/A<</S/URI/URI(https://tea.example/a?b=1)>>>> endobj\n")
        for (i in 0 until 9) {
            val extra = if (i == 0) "/Contents 4 0 R/Annots[9 0 R 10 0 R]/Resources<</Font<</F1 3 0 R>>>>" else ""
            file.append("${20 + i} 0 obj <</Type/Page/Parent 2 0 R/MediaBox[0 0 400 600]$extra>> endobj\n")
        }
        file.append("trailer <</Root 1 0 R>>\n%%EOF\n")
        return File(context.cacheDir, "links.pdf").apply { writeText(file.toString()) }
    }

    private fun <T> onPdfium(job: () -> T): T = FutureTask(job).also(Pdfium.thread::execute).get()

    private fun <T> withDoc(job: (Long) -> T): T = onPdfium {
        val doc = Pdfium.open(ParcelFileDescriptor.open(pdf(), MODE_READ_ONLY).detachFd())
        try { job(doc) } finally { Pdfium.close(doc) }
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun reader(): PagesView {
        val monitor = phone.addMonitor(MainActivity::class.java.name, null, false)
        context.startActivity(readerScreen(context, Uri.fromFile(pdf()), 0, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val main = phone.waitForMonitorWithTimeout(monitor, 10_000)!!
        phone.removeMonitor(monitor)
        screen = main
        waitFor("reader") { main.findViewById<View>(R.id.write)?.isLaidOut == true }
        fun find(view: View): PagesView? = view as? PagesView ?: (view as? android.view.ViewGroup)?.let { group ->
            (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) }
        }
        val pages = find(main.window.decorView)!!
        waitFor("links") { main { pages.linksIn(0, android.graphics.RectF(0f, 0f, 1f, 1f)).size == 3 } }
        waitFor("window") { pages.hasWindowFocus() }
        return pages
    }

    private fun <T> main(job: () -> T): T {
        val task = FutureTask(job)
        phone.runOnMainSync(task)
        return task.get()
    }

    /** Touches a point of page 1, given as a part of the page. */
    private fun touch(pages: PagesView, x: Float, y: Float, long: Boolean = false) {
        val (left, top) = main { pages.spot(0, x, y, x, y).run { left.toFloat() to top.toFloat() } }
        val start = SystemClock.uptimeMillis()
        fun send(action: Int) = main { MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, left, top, 0).also(pages::dispatchTouchEvent).recycle() }
        send(MotionEvent.ACTION_DOWN)
        if (long) waitFor("selection") { main { pages.selection.active } }
        send(MotionEvent.ACTION_UP)
    }

    private fun node(label: String): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitFor("find $label") {
            // The bar for a selection is a window of its own.
            val roots = listOfNotNull(phone.uiAutomation.rootInActiveWindow) + phone.uiAutomation.windows.mapNotNull { it.root }
            found = roots.firstNotNullOfOrNull { root -> root.findAccessibilityNodeInfosByText(label).minByOrNull { it.text?.length ?: 999 } }
            found != null
        }
        return found!!
    }

    private fun press(label: String) {
        var at: AccessibilityNodeInfo? = node(label)
        while (at != null && !at.isClickable) at = at.parent
        assertTrue(label, at!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun back() = main { @Suppress("DEPRECATION") screen!!.onBackPressed() }

    private fun copied() = main { context.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString() }

    @Test
    fun findsTheLinksOfAPage() {
        val links = withDoc { Pdfium.links(it, 0) }
        assertEquals(listOf(null, "https://tea.example/a?b=1"), links.take(2).map { it.address })
        assertEquals(6f, links[0].place, 0.02f)
        assertTrue(links[2].address!!.endsWith("www.plain.example/tea"))
        val box = links[0].boxes.single()
        assertEquals(0.1f, box.left, 0.01f)
        assertEquals(0.3f, box.top, 0.01f) // 420 of 600 from below.
        assertEquals(0, withDoc { Pdfium.links(it, 1) }.size)
    }

    @Test
    fun findsTheContents() {
        val contents = withDoc { Pdfium.contents(it) }
        assertEquals(listOf("Green", "Sencha", "Black"), contents.map { it.title })
        assertEquals(listOf(0, 1, 0), contents.map { it.level })
        assertEquals(listOf(0, 2, 7), contents.map { it.place.toInt() })
        assertEquals(2.5f, contents[1].place, 0.02f)
    }

    @Test
    fun selectsAWordAndCopiesLinesAsOneSentence() {
        val letters = withDoc { doc -> Pdfium.letters(doc, 0)!!.let { Letters(it[0] as String, it[1] as FloatArray) } }
        val word = letters.wordAt(0.14f, 0.155f)!!
        assertEquals("Green", letters.text.substring(word))
        assertNull(letters.wordAt(0.9f, 0.9f))
        val both = 0..letters.text.indexOf("strong") + 5
        assertEquals(2, letters.lines(both).size)
        assertEquals("Green tea is good Black tea is strong", letters.copy(both))
        assertNull(withDoc { Pdfium.letters(it, 1) })
    }

    @Test
    fun aLinkInsideThePdfGoesThereAndBackReturns() {
        val pages = reader()
        main { pages.goTo(0.1f) }
        val before = main { pages.position }
        touch(pages, 0.5f, 0.333f)
        waitFor("page 7") { main { pages.currentPage() } == 6 }
        back()
        waitFor("page 1") { main { pages.currentPage() } == 0 }
        assertEquals(before, main { pages.position }, 0.01f)
        assertFalse(screen!!.isFinishing)
    }

    @Test
    fun aLinkToAWebsiteShowsItsAddressFirst() {
        val pages = reader()
        val browser = phone.addMonitor(IntentFilter(Intent.ACTION_VIEW).apply { addDataScheme("https") }, Instrumentation.ActivityResult(0, null), true)
        touch(pages, 0.5f, 0.5f)
        node("https://tea.example/a?b=1")
        assertEquals(0, browser.hits)
        press("Open")
        waitFor("browser") { browser.hits == 1 }
        phone.removeMonitor(browser)
    }

    @Test
    fun theContentsAndThePageNumberJump() {
        val pages = reader()
        main { screen!!.findViewById<View>(R.id.more).performClick() }
        press("Contents")
        press("Black")
        waitFor("page 8") { main { pages.currentPage() } == 7 }

        main { pages.onNumber() }
        node("From 1 to 9.")
        val field = phone.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("com.teaspoonapps.pdf:id/ask_field").single()
        fun type(text: String) = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        })
        fun yes() = phone.uiAutomation.rootInActiveWindow.findAccessibilityNodeInfosByViewId("com.teaspoonapps.pdf:id/ask_yes").single()
        type("10")
        waitFor("10 is not a page") { !yes().isEnabled }
        type("4")
        waitFor("4 is a page") { yes().isEnabled }
        yes().performAction(AccessibilityNodeInfo.ACTION_CLICK)
        waitFor("page 4") { main { pages.currentPage() } == 3 }
        back()
        waitFor("page 8 again") { main { pages.currentPage() } == 7 }
    }

    /** The first page has three lines, and the others have no text. The test phones have a voice. */
    @Test
    fun readsAloudToTheEnd() {
        val pages = reader()
        fun start() {
            main { screen!!.findViewById<View>(R.id.more).performClick() }
            press("Read aloud")
            waitFor("the first words") { main { pages.reading }?.second?.text?.startsWith("Green tea") == true }
        }
        start()
        assertEquals(0, pages.reading!!.first)
        waitFor("the last words") { main { pages.reading }?.second?.text?.startsWith("See www") == true }
        press("Back")
        waitFor("the first words again") { main { pages.reading }?.second?.text?.startsWith("Green tea") == true }
        waitFor("the end") { main { pages.reading == null && screen!!.findViewById<View>(R.id.aloud_stop) == null } }
        start()
        press("Pause")
        node("Go on")
        back()
        assertNull(main { screen!!.findViewById<View>(R.id.aloud_stop) })
        assertFalse(screen!!.isFinishing)
    }

    @Test
    fun aLongPressCopiesAWord() {
        val pages = reader()
        touch(pages, 0.14f, 0.155f, long = true)
        press("Copy")
        waitFor("copied") { copied() == "Green" }
        assertFalse(main { pages.selection.active })
    }

    @Test
    fun theHandleMakesTheSelectionLonger() {
        val pages = reader()
        val letters = onPdfium { Pdfium.letters(pages.doc, 0)!! }.let { Letters(it[0] as String, it[1] as FloatArray) }
        touch(pages, 0.14f, 0.155f, long = true)
        val low = 12 * context.resources.displayMetrics.density // The handle hangs below the line.
        fun end(word: String) = letters.text.indexOf(word).let { it + word.length - 1 }.let { at ->
            main { pages.spot(0, 0f, 0f, letters.right(at), letters.bottom(at)).run { right.toFloat() to bottom + low } }
        }
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, at: Pair<Float, Float>) = main {
            MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, at.first, at.second, 0).also(pages::dispatchTouchEvent).recycle()
        }
        send(MotionEvent.ACTION_DOWN, end("Green"))
        send(MotionEvent.ACTION_MOVE, end("good"))
        send(MotionEvent.ACTION_UP, end("good"))
        press("Copy")
        waitFor("copied") { copied() == "Green tea is good" }
    }

    @Test
    fun aScreenReaderCopiesAParagraph() {
        val pages = reader()
        val spoken = main { SpokenPages(pages) }
        waitFor("copy with TalkBack") {
            main {
                spoken.createAccessibilityNodeInfo(-1) // The view itself. Asks for the text of the page.
                spoken.performAction(1, R.id.copy_text, null)
            }
        }
        waitFor("copied") { copied()?.startsWith("Green tea is good") == true }
    }
}
