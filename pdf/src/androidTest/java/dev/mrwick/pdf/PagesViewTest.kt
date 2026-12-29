package dev.mrwick.pdf

import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.ui.R as Ui
import java.io.File
import java.util.concurrent.CountDownLatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PagesViewTest {
    @Test
    fun keepsThePlaceOnOpenAndOnRotation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val sizes = FloatArray(200) { if (it % 2 == 0) 600f else 800f } // 100 pages
            val view = PagesView(instrumentation.targetContext, 0, sizes, 41.5f)
            view.layout(0, 0, 1080, 2000)
            assertEquals(41.5f, view.position, 0.01f)
            view.layout(0, 0, 2000, 1080)
            assertEquals(41.5f, view.position, 0.01f)
            view.layout(0, 0, 1080, 2000)
            assertEquals(41.5f, view.position, 0.01f)
        }
    }

    @Test
    fun aPageThatFitsOnlyWithoutTheBarScrolls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val bar = instrumentation.targetContext.resources.getDimension(Ui.dimen.bar)
            val view = PagesView(instrumentation.targetContext, 0, floatArrayOf(1000f, 2000f - bar / 2), 0f)
            view.layout(0, 0, 1000, 2000)
            val actions = view.createAccessibilityNodeInfo().actionList
            assertTrue(AccessibilityAction.ACTION_SCROLL_FORWARD in actions) // The top is below the bar.
            assertFalse(AccessibilityAction.ACTION_SCROLL_BACKWARD in actions)
        }
    }

    @Test
    fun aScreenReaderCanStepThroughAllPages() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val file = File(context.cacheDir, "spoken.pdf")
        val pdf = PdfDocument()
        for (i in 1..12) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(400, 600, i).create())
            if (i != 5) page.canvas.drawText("Tea number $i", 40f, 500f, Paint()) // Page 5 is like a scan.
            pdf.finishPage(page)
        }
        file.outputStream().use(pdf::writeTo)
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
        lateinit var view: PagesView
        lateinit var spoken: SpokenPages
        instrumentation.runOnMainSync {
            view = PagesView(context, doc, Pdfium.pageSizes(doc), 0f)
            view.layout(0, 0, 720, 1200)
            spoken = SpokenPages(view)
        }
        val heard = ArrayList<String>()
        var id = 0
        while (true) {
            var children = emptyList<Int>()
            instrumentation.runOnMainSync {
                spoken.performAction(id, AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
            }
            repeat(4) { // The text of the pages near by comes one page at a time.
                CountDownLatch(1).also { Pdfium.thread.execute(it::countDown) }.await()
                instrumentation.runOnMainSync {}
            }
            instrumentation.runOnMainSync {
                heard += spoken.createAccessibilityNodeInfo(id)!!.text.toString()
                children = spoken.children()
                val spot = Rect().also(spoken.createAccessibilityNodeInfo(id)!!::getBoundsInScreen)
                assertTrue(spot.height() > 2) // It scrolled to the part.
            }
            id = children.getOrNull(children.indexOf(id) + 1) ?: break
        }
        val wanted = (1..12).flatMap {
            if (it == 5) listOf("Page 5 of 12. There is no text to read on this page.") else listOf("Page $it of 12", "Tea number $it")
        }
        assertEquals(wanted, heard)
        instrumentation.runOnMainSync(view::close)
    }

    /** Five pages with a block of ink in the middle, 200 by 400 on a page of 400 by 600. The third one has ink from edge to edge. */
    @Test
    fun hidesTheWhiteEdgesAndKeepsThePlace() {
        val phone = InstrumentationRegistry.getInstrumentation()
        val file = File(phone.targetContext.cacheDir, "edges.pdf")
        val pdf = PdfDocument()
        for (i in 0 until 5) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(400, 600, i + 1).create())
            if (i == 2) page.canvas.drawColor(android.graphics.Color.BLUE) else page.canvas.drawRect(60f, 100f, 340f, 500f, Paint())
            pdf.finishPage(page)
        }
        file.outputStream().use(pdf::writeTo)
        lateinit var view: PagesView
        val picture = android.graphics.Bitmap.createBitmap(400, 600, android.graphics.Bitmap.Config.ARGB_8888)
        fun <T> main(job: () -> T): T = java.util.concurrent.FutureTask(job).also(phone::runOnMainSync).get()
        fun <T> engine(job: () -> T): T = java.util.concurrent.FutureTask(job).also(Pdfium.thread::execute).get()
        val doc = engine { Pdfium.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd()) }
        val sizes = engine { Pdfium.pageSizes(doc) }
        val screen = phone.startActivitySync(android.content.Intent(phone.targetContext, MainActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        main {
            view = PagesView(screen, doc, sizes, 3.5f)
            screen.setContentView(android.widget.FrameLayout(screen).apply { addView(view, 400, 600) })
        }
        phone.waitForIdleSync()
        /** Draws until all that is on the screen is ready. */
        fun draw() = repeat(12) {
            main { view.draw(android.graphics.Canvas(picture)) }
            engine { }
            main { }
        }
        fun wide(page: Int) = main { view.spot(page, 0f, 0f, 1f, 1f) }.width()
        draw()
        assertEquals(400, wide(3))
        val before = main { view.spot(3, 0f, 0.6f, 0f, 0.6f).top }
        main { view.cut = true }
        draw()
        // The ink is 0.7 of the width, and a little white stays on both sides.
        assertEquals(400 / 0.74f, wide(3).toFloat(), 8f)
        val ink = main { view.spot(3, 0.15f, 1f / 6, 0.85f, 5f / 6) }
        assertEquals(11f, ink.left.toFloat(), 4f)
        assertEquals(389f, ink.right.toFloat(), 4f)
        val top = main { view.spot(3, 0f, 0.5f, 0f, 0.5f).top }
        assertTrue("$before $top", top in -300..500)
        // What the view draws is where [spot] says that it is.
        assertEquals(android.graphics.Color.BLACK, picture.getPixel(20, 300))
        assertEquals(android.graphics.Color.WHITE, picture.getPixel(4, 300))
        main { view.goTo(2f) }
        draw()
        assertEquals(400, wide(2))
        assertEquals(android.graphics.Color.BLUE, picture.getPixel(2, 300))
        main { view.goTo(3.5f, below = false) }
        draw()
        assertEquals(3.5f, main { view.position }, 0.02f)
        main { view.cut = false }
        draw()
        assertEquals(400, wide(3))
        main { view.close(); screen.finish() }
    }
}
