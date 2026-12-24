package dev.mrwick.pdf

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.SizeF
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.GridView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.files.Recents
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.scan.Draft
import dev.mrwick.scan.ScanActivity
import java.io.File
import java.util.concurrent.FutureTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The ways to a new PDF: from a scan and from a blank page to the grid of pages. The camera is not a part of it. */
@RunWith(AndroidJUnit4::class)
class ScanToPagesTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val context = phone.targetContext
    private val draft = Draft.of(context)
    private val open = ArrayList<Activity>()
    private val scans = File(context.filesDir, "scans")

    @Before
    fun clear() {
        Recents(context).clear()
        phone.runOnMainSync { draft.clear() }
        draft.camera.delete()
        scans.deleteRecursively()
        File(context.filesDir, "blank").deleteRecursively()
    }

    @After
    fun finish() {
        open.forEach(Activity::finish)
        clear()
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun <T> main(action: () -> T): T = FutureTask(action).also(phone::runOnMainSync).get()

    /** The next activity of this [type] that [action] opens. */
    private fun <T : Activity> next(type: Class<T>, action: () -> Unit): T {
        val monitor = phone.addMonitor(type.name, null, false)
        action()
        val found = phone.waitForMonitorWithTimeout(monitor, 10_000)
        phone.removeMonitor(monitor)
        assertTrue("${type.simpleName} did not open", found != null)
        open += found
        return type.cast(found)!!
    }

    private fun click(screen: Activity, id: Int) = phone.runOnMainSync { screen.findViewById<View>(id).performClick() }

    private fun press(label: String) {
        var found: AccessibilityNodeInfo? = null
        waitFor("find $label") {
            found = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)?.find { it.text?.toString() == label && it.isClickable }
            found != null
        }
        assertTrue(label, found!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    /** Presses "New PDF" and then the row [name] on its card. */
    private fun new(start: Activity, name: String) {
        click(start, dev.mrwick.ui.R.id.second)
        pressRow(name)
    }

    /** The row around the text has the click. */
    private fun pressRow(name: String) {
        var row: AccessibilityNodeInfo? = null
        waitFor("find $name") {
            row = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(name)?.find { it.text?.toString() == name }?.parent
            row?.isClickable == true
        }
        assertTrue(name, row!!.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    private fun addPhotos(count: Int) = repeat(count) {
        val photo = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val file = File(context.cacheDir, "new")
        file.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        main { draft.add(file)!! }
    }

    private fun startScreen() = next(MainActivity::class.java) {
        context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Presses the button of the scan that gives its pages to the next screen. */
    private fun use(scan: Activity) {
        val save = scan.findViewById<TextView>(R.id.save)
        waitFor("corners") { main { save.isEnabled && save.text.startsWith("Use") } }
        assertFalse(main { scan.findViewById<View>(dev.mrwick.scan.R.id.share).isShown }) // The next screen shares and saves.
        click(scan, R.id.save)
    }

    private fun pages(screen: Activity) = main { screen.findViewById<GridView>(R.id.grid).count }

    private fun scanned(count: Int): PagesActivity {
        addPhotos(count)
        val scan = next(ScanActivity::class.java) { new(startScreen(), if (count == 1) "Go on with your scan (1 page)" else "Go on with your scan ($count pages)") }
        val grid = next(PagesActivity::class.java) { use(scan) }
        waitFor("$count pages") { pages(grid) == count }
        return grid
    }

    private fun save(grid: Activity): String {
        val file = File(context.cacheDir, "new.pdf").apply { delete() }
        var name = ""
        val picker = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_CREATE_DOCUMENT) return null
                name = intent.getStringExtra(Intent.EXTRA_TITLE)!!
                return Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file)))
            }
        }
        phone.addMonitor(picker)
        click(grid, R.id.save)
        press("Save")
        waitFor("saved") { file.length() > 0 }
        phone.removeMonitor(picker)
        press("Done")
        return name
    }

    @Test
    fun aScanOpensInTheGridAndIsGoneAfterYouSaveIt() {
        val grid = scanned(2)
        assertEquals(2, draft.pages.size) // Nothing is in a file of yours yet.
        assertTrue(save(grid).matches(Regex("Scan \\d{4}-\\d\\d-\\d\\d\\.pdf")))
        waitFor("clear") { main { draft.pages.isEmpty() } }
        phone.runOnMainSync { @Suppress("DEPRECATION") grid.onBackPressed() }
        waitFor("close") { grid.isDestroyed }
        waitFor("delete the copy") { scans.list().orEmpty().isEmpty() }
    }

    @Test
    fun aScanThatYouDoNotSaveWaitsOnTheStartScreen() {
        val grid = scanned(1)
        phone.runOnMainSync { @Suppress("DEPRECATION") grid.onBackPressed() }
        press("Leave")
        waitFor("close") { grid.isDestroyed }
        assertEquals(1, draft.pages.size)
        val start = open.first { it is MainActivity }
        waitFor("start") { main { start.hasWindowFocus() } }
        next(ScanActivity::class.java) { new(start, "Go on with your scan (1 page)") }
    }

    @Test
    fun aSecondScanAddsOnlyItsOwnPages() {
        val grid = scanned(2)
        // As the camera app does it. Without a photo it would open now.
        val scan = next(ScanActivity::class.java) {
            click(grid, R.id.add)
            val photo = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
            draft.camera.outputStream().use { photo.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            pressRow("Scan paper")
        }
        waitFor("one page") { main { draft.pages.size == 1 } }
        phone.waitForIdleSync()
        waitFor("editor") { phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText("Next page")?.isNotEmpty() == true }
        press("Done")
        use(scan)
        waitFor("3 pages") { pages(grid) == 3 }
        assertEquals("Combined.pdf", save(grid))
        waitFor("clear") { main { draft.pages.isEmpty() } }
    }

    @Test
    fun aScanThatIsNotInTheGridIsNeverDeleted() {
        val grid = scanned(1)
        phone.runOnMainSync { draft.clear() }
        addPhotos(1) // Another scan, which you began and did not finish.
        save(grid)
        phone.waitForIdleSync()
        assertEquals(1, main { draft.pages.size })
    }

    private val blanks = File(context.filesDir, "blank")

    private fun blank(): PagesActivity = next(PagesActivity::class.java) { new(startScreen(), "Blank page") }.also { grid ->
        waitFor("the page") { main { grid.findViewById<View>(R.id.edit_done).isShown } }
    }

    private fun back(screen: Activity) = phone.runOnMainSync { @Suppress("DEPRECATION") screen.onBackPressed() }

    @Test
    fun aBlankPageOpensToWriteOnAndSaves() {
        val grid = blank()
        click(grid, R.id.add_text)
        waitFor("the keyboard field") { phone.uiAutomation.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) != null }
        phone.uiAutomation.findFocus(AccessibilityNodeInfo.FOCUS_INPUT).performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Dear Sir") },
        )
        press("Add")
        click(grid, R.id.edit_done)
        waitFor("grid") { main { grid.findViewById<View>(R.id.save).isShown } }
        assertEquals("New PDF.pdf", save(grid))
        val sizes = FutureTask {
            val doc = Pdfium.open(ParcelFileDescriptor.open(File(context.cacheDir, "new.pdf"), ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
            try { Pdfium.pageSizes(doc).toList() to Pdfium.text(doc, 0)!![0] } finally { Pdfium.close(doc) }
        }.also(Pdfium.thread::execute).get()
        assertEquals(paper().run { listOf(width, height) }, sizes.first)
        assertEquals("Dear Sir", (sizes.second as String).trim())
        back(grid)
        waitFor("delete the page") { blanks.list().orEmpty().isEmpty() }
    }

    @Test
    fun aBlankPageThatStaysEmptyAsksNothing() {
        val grid = blank()
        back(grid)
        waitFor("close") { grid.isDestroyed }
        waitFor("delete the page") { blanks.list().orEmpty().isEmpty() }
    }

    @Test
    fun aBlankPageInTheGridHasTheSizeOfTheLastPage() {
        val grid = scanned(1)
        click(grid, R.id.select_all)
        click(grid, R.id.rotate)
        back(grid) // Selects nothing, so all pages are saved.
        click(grid, R.id.add)
        pressRow("Blank page")
        waitFor("2 pages") { pages(grid) == 2 }
        assertTrue(save(grid).startsWith("Scan "))
        val sizes = FutureTask {
            val doc = Pdfium.open(ParcelFileDescriptor.open(File(context.cacheDir, "new.pdf"), ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
            try { Pdfium.pageSizes(doc) } finally { Pdfium.close(doc) }
        }.also(Pdfium.thread::execute).get()
        assertTrue(sizes[0] > sizes[1]) // On its side.
        assertEquals(sizes[0], sizes[2], 1f)
        assertEquals(sizes[1], sizes[3], 1f)
    }

    @Test
    fun thePaperIsTheOneOfTheCountry() {
        assertEquals(SizeF(612f, 792f), paper("US"))
        assertEquals(SizeF(595f, 842f), paper("IN"))
        assertEquals(SizeF(595f, 842f), paper(""))
    }
}
