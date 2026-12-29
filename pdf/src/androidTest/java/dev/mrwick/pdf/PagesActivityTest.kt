package dev.mrwick.pdf

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.GridView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.files.Recents
import dev.mrwick.pdfium.Pdfium
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.random.Random
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PagesActivityTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private var screen: Activity = start()

    private fun start(photo: Bitmap? = null): Activity {
        val file = File(phone.targetContext.cacheDir, "six.pdf")
        val pdf = PdfDocument()
        for (i in 1..6) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(200, 300, i).create())
            if (photo != null && i == 1) page.canvas.drawBitmap(photo, null, Rect(0, 0, 200, 200), null)
            pdf.finishPage(page)
        }
        file.outputStream().use(pdf::writeTo)
        val intent = Intent(phone.targetContext, PagesActivity::class.java).setData(Uri.fromFile(file)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return phone.startActivitySync(intent)
    }

    @After
    fun finish() = screen.finish()

    private val grid get() = screen.findViewById<GridView>(R.id.grid)

    /** The page numbers in the file, in the order on the screen. */
    private fun order(): List<Int> {
        var order = listOf<Int>()
        phone.runOnMainSync { order = List(grid.count) { (grid.getItemAtPosition(it) as Page).index + 1 } }
        return order
    }

    /** The page numbers that a save would use. During a drag, [order] is already the new one, but this is not. */
    private fun kept(): List<Int> {
        val state = Bundle()
        phone.runOnMainSync { phone.callActivityOnSaveInstanceState(screen, state) }
        return state.getIntArray("pages")!!.asList().chunked(4) { it[2] + 1 }
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun click(id: Int) = phone.runOnMainSync { screen.findViewById<View>(id).performClick() }

    private fun select(vararg places: Int) = phone.runOnMainSync { places.forEach { grid.performItemClick(grid.getChildAt(it), it, 0) } }

    private fun middle(place: Int): Pair<Float, Float> {
        var middle = 0f to 0f
        phone.runOnMainSync {
            val cell = grid.getChildAt(place)
            val at = IntArray(2).also(cell::getLocationOnScreen)
            middle = at[0] + cell.width / 2f to at[1] + cell.height / 2f
        }
        return middle
    }

    /** A page that you drag is faint in the grid. */
    private fun dragging(): Boolean {
        var faint = false
        phone.runOnMainSync { faint = (0 until grid.childCount).any { grid.getChildAt(it).alpha < 1 } }
        return faint
    }

    private fun drag(from: Int, to: Int) {
        val (x, y) = middle(from)
        val (toX, toY) = middle(to)
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            phone.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, x, y)
        waitFor("start of the drag") { dragging() } // A busy phone can need more time than usual.
        for (i in 1..20) {
            touch(MotionEvent.ACTION_MOVE, x + (toX - x) * i / 20, y + (toY - y) * i / 20)
            SystemClock.sleep(30)
        }
        touch(MotionEvent.ACTION_UP, toX, toY)
        waitFor("end of the drag") { !dragging() }
    }

    @Test
    fun aDragMovesAPage() {
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        drag(0, 4)
        waitFor("forward ${order()}") { kept() == listOf(2, 3, 4, 5, 1, 6) }
        drag(4, 1)
        waitFor("back ${order()}") { kept() == listOf(2, 1, 3, 4, 5, 6) }
        select(0, 5)
        drag(5, 2)
        waitFor("together ${order()}") { kept() == listOf(1, 3, 2, 6, 4, 5) || kept() == listOf(1, 2, 6, 3, 4, 5) }
        click(R.id.undo)
        assertEquals(listOf(2, 1, 3, 4, 5, 6), order())
    }

    private fun node(label: String): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitFor("find $label") {
            // A longer text can hold the label too.
            found = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)?.minByOrNull { it.text?.length ?: 0 }
            found != null
        }
        return found!!
    }

    /** A turn changes no text, so the app must tell a screen reader about it. */
    @Test
    fun saysThatAPageTurned() {
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        select(0)
        phone.uiAutomation.executeAndWaitForEvent({ click(R.id.rotate) }, {
            it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT && it.text.toString() == "[Turned to the right]"
        }, 5000)
    }

    /** Does what a screen reader does: finds things by their label, and never touches the screen. */
    @Test
    fun aScreenReaderCanSelectAndMoveAPage() {
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        val first = node("Page 1")
        assertTrue(first.isCheckable && !first.isChecked && first.isClickable)
        assertTrue(first.performAction(R.id.move_later))
        waitFor("move ${order()}") { order() == listOf(2, 1, 3, 4, 5, 6) }
        assertFalse(node("Page 1").performAction(R.id.move_earlier)) // It is the first one already.
        assertTrue(node("Page 2").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("select") { node("Page 2").isChecked }
        assertTrue(node("Delete").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("delete ${order()}") { order() == listOf(2, 3, 4, 5, 6) }
    }

    @Test
    fun asksBeforeYouLoseChanges() {
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        select(0)
        click(R.id.delete)
        phone.runOnMainSync { screen.onBackPressed() }
        node("Leave without saving?")
        assertTrue(node("Cancel").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("close") { phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Cancel")?.isEmpty() == true }
        assertFalse(screen.isFinishing)
        phone.runOnMainSync { screen.onBackPressed() }
        assertTrue(node("Leave").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("leave") { screen.isFinishing }
    }

    /** Android can end the activity while the file picker is open. */
    @Test
    fun keepsYourChangesWhenTheActivityStartsAgain() {
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        select(1)
        click(R.id.delete)
        select(0)
        click(R.id.rotate)
        val monitor = Instrumentation.ActivityMonitor(PagesActivity::class.java.name, null, false)
        phone.addMonitor(monitor)
        phone.runOnMainSync { screen.recreate() }
        screen = phone.waitForMonitorWithTimeout(monitor, 10_000)!!
        phone.removeMonitor(monitor)
        waitFor("again") { order() == listOf(1, 3, 4, 5, 6) }
        phone.runOnMainSync { assertEquals(1, (grid.getItemAtPosition(0) as Page).turns) }
        assertEquals("1 page selected", screen.findViewById<android.widget.TextView>(dev.mrwick.ui.R.id.title).text)
    }

    /** Saves with the [choice] on the card, and returns the new file. */
    private fun save(choice: String, password: String? = null): File {
        val file = File(phone.targetContext.cacheDir, "new.pdf").apply { delete() }
        val picker = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType("application/pdf") }
        val monitor = phone.addMonitor(picker, Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))), true)
        click(R.id.save)
        assertTrue(node(choice).performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("choose") { node(choice).isChecked }
        fun part(id: String) = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("com.teaspoonapps.pdf:id/$id")?.singleOrNull()
        assertTrue(part("ask_yes")!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        if (password != null) {
            node("Choose a password")
            assertFalse(part("ask_yes")!!.isEnabled)
            part("ask_field")!!.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, password) })
            waitFor("password") { part("ask_yes")?.isEnabled == true }
            assertTrue(part("ask_yes")!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        }
        node("Share")
        phone.removeMonitor(monitor)
        return file
    }

    @Test
    fun savesASmallerPdf() {
        screen.finish()
        val random = Random(1)
        val dots = IntArray(1000 * 1000) { random.nextInt() or (255 shl 24) }
        screen = start(Bitmap.createBitmap(dots, 1000, 1000, Bitmap.Config.ARGB_8888))
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        val full = save("Full quality").length()
        assertTrue("$full", full > 1_000_000)
        assertTrue(node("Done").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("close") { phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Share")?.isEmpty() == true }
        val small = save("Smallest").length()
        assertTrue("$small", small in 1..full / 10)
        node("It was ")
    }

    @Test
    fun savesALockedPdf() {
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        val file = save("Lock it with a password", "tea pot")
        node("It is locked with your password.")
        fun open(password: String?): Long {
            val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd()
            return FutureTask { Pdfium.open(fd, password?.toByteArray()).also { if (!Pdfium.isError(it)) Pdfium.close(it) } }.also(Pdfium.thread::execute).get()
        }
        assertEquals(Pdfium.LOCKED, open(null))
        assertFalse(Pdfium.isError(open("tea pot")))
        val item = Recents(phone.targetContext).all().first()
        assertTrue(item.locked)
        assertFalse(Recents(phone.targetContext).preview(item.key).exists())
    }

    private fun more(row: String) {
        click(R.id.more_all)
        waitFor("find $row") {
            phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(row)?.find { it.text?.toString() == row }?.parent
                ?.takeIf { it.isClickable }?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun part(id: String) = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("com.teaspoonapps.pdf:id/$id")?.singleOrNull()

    private fun fill(text: String) {
        waitFor("input") {
            part("ask_field")?.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }) == true
        }
    }

    private fun yes() {
        waitFor("button") { part("ask_yes")?.isEnabled == true }
        assertTrue(part("ask_yes")!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("close") { screen.hasWindowFocus() }
    }

    private fun page(place: Int): Page {
        var page: Page? = null
        phone.runOnMainSync { page = grid.getItemAtPosition(place) as Page }
        return page!!
    }

    /** Where [text] is on the page as you see it: the middle, from 0 to 1 across and down. */
    private fun find(file: File, index: Int, text: String): Pair<Float, Float> = FutureTask {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
        val boxes = Pdfium.find(doc, index, text)!!.asList().chunked(5)
        Pdfium.close(doc)
        assertTrue("$text on page $index", boxes.isNotEmpty())
        (boxes.minOf { it[1] } + boxes.maxOf { it[3] }) / 2 to (boxes.minOf { it[2] } + boxes.maxOf { it[4] }) / 2
    }.also(Pdfium.thread::execute).get()

    @Test
    fun putsNumbersAndAWatermarkOnEachPage() {
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        select(1)
        click(R.id.rotate)
        select(1)
        more("Page numbers")
        fill("7")
        node("Bottom, on the right").performAction(AccessibilityNodeInfo.ACTION_CLICK)
        yes()
        more("Watermark")
        fill("Copy for tea")
        yes()
        assertEquals(listOf("Copy for tea", "8"), page(1).marks.map { mark -> mark.thing.let { (it as? Watermark)?.text ?: (it as Words).text } })
        val again = marksFromBytes(marksToBytes(listOf(page(1))), listOf(page(1).copy(marks = emptyList()))).single().marks
        assertEquals(page(1).marks.map { it.box }, again.map { it.box })
        more("Watermark")
        fill("Draft") // Takes the place of the old one.
        yes()
        val file = save("Lock it with a password", "tea").let { File(phone.targetContext.cacheDir, "new.pdf") }
        assertTrue(node("Done").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("close") { screen.hasWindowFocus() }
        assertTrue(file.length() > 0)
        val open = save()
        for ((index, number) in listOf(0 to "7", 1 to "8", 5 to "12")) {
            val (x, y) = find(open, index, number)
            assertTrue("$number at $x $y", x in 0.8f..0.97f && y in 0.85f..0.98f)
            val (middleX, middleY) = find(open, index, "Draft")
            assertTrue("$middleX $middleY", middleX in 0.45f..0.55f && middleY in 0.45f..0.55f)
        }
        assertTrue(node("Done").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("close") { screen.hasWindowFocus() }
        more("Watermark")
        assertTrue(node("Take the watermark away").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("away") { page(1).marks.size == 1 }
    }

    /** Saves a small PDF without a choice. */
    private fun save(): File {
        val file = File(phone.targetContext.cacheDir, "new.pdf").apply { delete() }
        val picker = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType("application/pdf") }
        val monitor = phone.addMonitor(picker, Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))), true)
        click(R.id.save)
        waitFor("card") { part("ask_yes") != null }
        assertTrue(part("ask_yes")!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        node("Share")
        phone.removeMonitor(monitor)
        return file
    }

    /** Before Android 10 it asks for a folder. We try that by hand. */
    @Test
    fun savesPagesAsPhotos() {
        org.junit.Assume.assumeTrue(android.os.Build.VERSION.SDK_INT >= 29)
        waitFor("open") { order().size == 6 && grid.childCount == 6 }
        select(0, 2)
        click(R.id.rotate)
        val photos = android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val columns = arrayOf("_id", "_display_name", "width", "height")
        fun found() = phone.targetContext.contentResolver.query(photos, columns, "_display_name LIKE 'six - page %'", null, "_id")!!.use { list ->
            List(list.count) { list.moveToPosition(it); listOf(list.getString(1), list.getInt(2), list.getInt(3)) }
        }
        fun clear() = phone.targetContext.contentResolver.delete(photos, "_display_name LIKE 'six - page %'", null)
        clear()
        more("Save as photos")
        waitFor("photos ${found()}") { found().size == 2 }
        waitFor("done") { screen.findViewById<View>(R.id.save).isEnabled }
        val all = found()
        clear()
        assertEquals(listOf("six - page 1.jpg", "six - page 2.jpg"), all.map { it[0] })
        for ((_, width, height) in all) assertEquals("$width $height", 1.5f, (width as Int).toFloat() / (height as Int), 0.02f) // Turned.
    }
}
