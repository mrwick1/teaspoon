package dev.mrwick.pdf

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.files.Recents
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.lock
import dev.mrwick.ui.R as Ui
import java.io.File
import java.util.concurrent.FutureTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The way from the reader to the editor, and back with the new PDF. */
@RunWith(AndroidJUnit4::class)
class ReadAndEditTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val context = phone.targetContext
    private val open = ArrayList<Activity>()

    @Before
    fun clear() = Recents(context).clear()

    @After
    fun finish() = open.forEach(Activity::finish)

    private fun pdf(): File {
        val pdf = PdfDocument()
        for (i in 1..3) pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(200, 300, i).create()))
        return File(context.cacheDir, "three.pdf").also { it.outputStream().use(pdf::writeTo) }
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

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

    private fun reader(file: File, page: Int, password: String? = null): Activity {
        val screen = next(MainActivity::class.java) {
            context.startActivity(readerScreen(context, Uri.fromFile(file), page, password).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        waitFor("reader") { screen.findViewById<View>(R.id.write)?.isLaidOut == true }
        return screen
    }

    private fun click(screen: Activity, id: Int) = phone.runOnMainSync { screen.findViewById<View>(id).performClick() }

    private fun editor(from: Activity): Activity {
        val screen = next(PagesActivity::class.java) { click(from, R.id.write) }
        waitFor("editor") { screen.findViewById<View>(R.id.edit_page).isShown }
        return screen
    }

    private fun title(screen: Activity) = screen.findViewById<View>(R.id.edit_page).rootView.run {
        val all = ArrayList<View>().also { findViewsWithText(it, "Page", View.FIND_VIEWS_WITH_TEXT) }
        all.first { it.id == Ui.id.title && it.isShown }.let { (it as TextView).text.toString() }
    }

    private fun node(label: String): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitFor("find $label") {
            found = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label)?.minByOrNull { it.text?.length ?: 0 }
            found != null
        }
        return found!!
    }

    private fun part(id: String): AccessibilityNodeInfo {
        var found: AccessibilityNodeInfo? = null
        waitFor("find $id") {
            found = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByViewId("com.teaspoonapps.pdf:id/$id")?.singleOrNull()
            found != null
        }
        return found!!
    }

    private fun press(label: String) = assertTrue(label, node(label).performAction(AccessibilityNodeInfo.ACTION_CLICK))

    @Test
    fun thePenOpensThePageThatYouRead() {
        val reader = reader(pdf(), page = 1)
        val editor = editor(reader)
        assertEquals("Page 2 of 3", title(editor))
        phone.runOnMainSync { @Suppress("DEPRECATION") editor.onBackPressed() }
        waitFor("back to the reader, not to the grid") { editor.isFinishing }
        assertFalse(reader.isFinishing)
    }

    @Test
    fun aLockedPdfAsksForItsPasswordOnce() {
        val locked = File(context.cacheDir, "locked.pdf")
        val plain = File(context.cacheDir, "plain.pdf") // [lock] reads only what PDFium writes.
        FutureTask {
            val doc = Pdfium.open(ParcelFileDescriptor.open(pdf(), ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
            plain.outputStream().use { ParcelFileDescriptor.dup(it.fd).use { fd -> assertTrue(Pdfium.saveUnlocked(doc, fd.fd)) } }
            Pdfium.close(doc)
        }.also(Pdfium.thread::execute).get()
        lock(plain, locked, "tea pot")
        editor(reader(locked, page = 0, password = "tea pot"))
    }

    @Test
    fun aSavedPdfReplacesTheOldOneInTheReader() {
        val reader = reader(pdf(), page = 1)
        val editor = editor(reader)
        click(editor, R.id.add_text)
        part("ask_field").performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Hello")
        })
        phone.waitForIdleSync()
        assertTrue(part("ask_yes").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("mark") { editor.findViewById<View>(R.id.delete_mark).isShown }
        click(editor, R.id.edit_done)
        waitFor("grid") { editor.findViewById<View>(R.id.save).isShown }

        val file = File(context.cacheDir, "new.pdf").apply { delete() }
        val picker = IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType("application/pdf") }
        val monitor = phone.addMonitor(picker, Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))), true)
        click(editor, R.id.save)
        node("Lock it with a password")
        assertTrue(part("ask_yes").performAction(AccessibilityNodeInfo.ACTION_CLICK))
        node("Open the new PDF")
        phone.removeMonitor(monitor)

        val new = next(MainActivity::class.java) { press("Open the new PDF") }
        waitFor("reader") { new.findViewById<View>(R.id.write)?.isLaidOut == true }
        assertEquals("new.pdf", new.findViewById<TextView>(Ui.id.title).text.toString())
        assertEquals("Page 2 of 3", title(editor(new)))
        assertTrue(reader.isFinishing)
        assertTrue(editor.isFinishing)
    }
}
