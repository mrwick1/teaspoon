package dev.mrwick.scan

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.GridView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.photos.WHOLE
import dev.mrwick.photos.imagesToPdf
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ScanTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val app = phone.targetContext
    private var draft = Draft.of(app)

    private fun <T> main(action: () -> T): T {
        val task = FutureTask(action)
        phone.runOnMainSync(task)
        return task.get()
    }

    private fun waitForWorker() = FutureTask {}.also(Draft.worker::execute).get()

    private fun again() {
        waitForWorker()
        phone.waitForIdleSync() // The end of a search runs on the main thread.
        Draft.forget()
        draft = Draft.of(app)
    }

    private fun photo(color: Int = Color.WHITE): File {
        val photo = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
        photo.eraseColor(color)
        return photo.saveTo(File(app.cacheDir, "new"))
    }

    private var screen: Activity? = null

    private fun paperFile() = paperPhoto(width = 950).saveTo(File(app.cacheDir, "new"))

    private fun searched() {
        waitForWorker()
        phone.waitForIdleSync()
    }

    @Before
    @After
    fun empty() {
        screen?.let { main { it.finish() } }
        screen = null
        main { draft.clear() }
        waitForWorker()
        File(app.filesDir, "scan").deleteRecursively()
        again()
    }

    @Test
    fun theScanIsStillThereAfterAndroidEndsTheApp() {
        val first = main { draft.add(photo())!! }
        val second = main { draft.add(photo())!! }
        main { draft.change(second.change(corners = PAPER, turns = 3, blackAndWhite = true)) }
        again()
        assertEquals(listOf(first.id, second.id), draft.pages.map { it.id })
        assertArrayEquals(PAPER, draft.pages[1].corners, 0f)
        assertEquals(3 to true, draft.pages[1].run { turns to blackAndWhite })
    }

    @Test
    fun aNewPhotoGetsTheCornersOfThePaper() {
        val page = main { draft.add(paperFile())!! }
        assertFalse(page.found)
        main { draft.search(page.id) }
        searched()
        assertTrue(draft.pages[0].found)
        assertArrayEquals(PAPER, draft.pages[0].corners, 0.02f)
        again()
        assertTrue(draft.pages[0].found)
        assertArrayEquals(PAPER, draft.pages[0].corners, 0.02f)
    }

    @Test
    fun aChangeBeforeTheSearchEndsIsKept() {
        val corners = floatArrayOf(.1f, .1f, .9f, .1f, .9f, .9f, .1f, .9f)
        val first = main { draft.add(paperFile())!! }
        val second = main { draft.add(paperFile())!! }
        main {
            draft.search(first.id)
            draft.search(second.id)
            draft.search(second.id) // Twice is the same as once.
            draft.change(first.change(corners = corners))
            draft.change(second.change(turns = 1))
        }
        searched()
        assertArrayEquals(corners, draft.pages[0].corners, 0f)
        assertArrayEquals(WHOLE, draft.pages[1].corners, 0f)
        assertEquals(1, draft.pages[1].turns)
    }

    @Test
    fun theEditorGetsTheCornersOfASearchThatEndsLater() {
        val hold = CountDownLatch(1)
        Draft.worker.execute { hold.await() }
        val page = main { draft.add(paperFile())!!.also { draft.search(it.id) } }
        val edit = open(EditActivity::class.java, page.id).also { screen = it }
        hold.countDown()
        searched()
        val corner = edit.findViewById<CropView>(R.id.crop).getChildAt(0)
        assertFalse(corner.contentDescription.toString() == app.getString(R.string.scan_corner_place, app.getString(R.string.scan_corner_1), 0, 0))
        assertEquals(app.getString(R.string.scan_corners_set), edit.findViewById<TextView>(R.id.message).text.toString())
        main { edit.findViewById<View>(R.id.turn).performClick() }
        assertEquals(1, draft.pages[0].turns)
        assertArrayEquals(PAPER, draft.pages[0].corners, 0.02f)
    }

    @Test
    fun aPhotoWithoutPaperKeepsTheWholePhoto() {
        val page = main { draft.add(photo())!! }
        main { draft.search(page.id) }
        searched()
        assertTrue(draft.pages[0].found)
        assertArrayEquals(WHOLE, draft.pages[0].corners, 0f)
    }

    @Test
    fun aScanFromAnOldVersionKeepsItsCorners() {
        val page = main { draft.add(photo())!! }
        main { draft.change(page.change(corners = PAPER)) }
        waitForWorker()
        val file = File(app.filesDir, "scan/pages.json")
        val old = JSONArray(file.readText()).also { for (i in 0 until it.length()) it.getJSONObject(i).remove("found") }
        file.writeText(old.toString())
        again()
        assertTrue(draft.pages[0].found)
        assertArrayEquals(PAPER, draft.pages[0].corners, 0f)
    }

    @Test
    fun aPageThatWasNotSearchedIsSearchedWhenTheScreenOpens() {
        main { draft.add(paperFile()) }
        again() // As after Android ended the app before the search ended.
        assertFalse(draft.pages[0].found)
        val scan = open(ScanActivity::class.java, 0)
        searched()
        searched()
        assertTrue(draft.pages[0].found)
        assertArrayEquals(PAPER, draft.pages[0].corners, 0.02f)
        scan.finish()
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun ids() = main { draft.pages.map { it.id } }

    private fun middle(grid: GridView, place: Int): Pair<Float, Float> {
        var middle = 0f to 0f
        phone.runOnMainSync {
            val cell = grid.getChildAt(place)
            val at = IntArray(2).also(cell::getLocationOnScreen)
            middle = at[0] + cell.width / 2f to at[1] + cell.height / 2f
        }
        return middle
    }

    /** A page that you drag is faint in the grid. */
    private fun dragging(grid: GridView): Boolean {
        var faint = false
        phone.runOnMainSync { faint = (0 until grid.childCount).any { grid.getChildAt(it).alpha < 1 } }
        return faint
    }

    private fun drag(grid: GridView, from: Int, to: Int) {
        val (x, y) = middle(grid, from)
        val (toX, toY) = middle(grid, to)
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int, x: Float, y: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            phone.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
        touch(MotionEvent.ACTION_DOWN, x, y)
        waitFor("start of the drag") { dragging(grid) } // A busy phone can need more time than usual.
        for (i in 1..20) {
            touch(MotionEvent.ACTION_MOVE, x + (toX - x) * i / 20, y + (toY - y) * i / 20)
            SystemClock.sleep(30)
        }
        touch(MotionEvent.ACTION_UP, toX, toY)
        waitFor("end of the drag") { !dragging(grid) }
    }

    private fun fivePages(): Pair<List<Int>, GridView> {
        val pages = List(5) { main { draft.add(photo())!!.id } }
        screen = open(ScanActivity::class.java, 0)
        val grid = screen!!.findViewById<GridView>(R.id.grid)
        waitFor("open") { grid.childCount == 5 }
        waitFor("search") { main { draft.pages.all { it.found } } } // A change of the grid would cancel a long press.
        waitFor("layout") { main { !grid.isLayoutRequested } } // A grid that waits for a layout ignores a long press.
        phone.waitForIdleSync()
        return pages to grid
    }

    @Test
    fun aDragMovesAPage() {
        val (pages, grid) = fivePages()
        val (a, b, c, d, e) = pages
        drag(grid, 0, 3)
        waitFor("forward ${ids()}") { ids() == listOf(b, c, d, a, e) }
        drag(grid, 3, 1)
        waitFor("back ${ids()}") { ids() == listOf(b, a, c, d, e) }
        again()
        assertEquals(listOf(b, a, c, d, e), draft.pages.map { it.id })
    }

    @Test
    fun aScreenReaderCanMoveAPage() {
        val (pages, grid) = fivePages()
        fun actions(place: Int) = main { grid.getChildAt(place).createAccessibilityNodeInfo().actionList.map { it.id } }
        fun act(place: Int, action: Int) = main { grid.getChildAt(place).performAccessibilityAction(action, null) }
        assertFalse(R.id.move_earlier in actions(0))
        assertTrue(R.id.move_later in actions(0))
        assertTrue(R.id.move_earlier in actions(4))
        assertFalse(R.id.move_later in actions(4))
        assertTrue(act(1, R.id.move_later))
        assertEquals(listOf(pages[0], pages[2], pages[1], pages[3], pages[4]), ids())
        assertTrue(act(2, R.id.move_earlier))
        assertEquals(pages, ids())
        assertFalse(act(0, R.id.move_earlier))
        assertTrue(AccessibilityNodeInfo.ACTION_CLICK in actions(0)) // It also still opens the page.
        again()
        assertEquals(pages, draft.pages.map { it.id })
    }

    @Test
    fun aNewPhotoTakesThePlaceOfTheOldOne() {
        val ids = List(3) { main { draft.add(photo())!!.id } }
        val new = main { draft.add(photo(), instead = ids[1])!!.id }
        assertEquals(listOf(ids[0], new, ids[2]), draft.pages.map { it.id })
        waitForWorker()
        assertFalse(draft.photo(ids[1]).exists())
    }

    @Test
    fun refusesAFileThatIsNotAPhoto() {
        val file = File(app.cacheDir, "new").apply { writeText("hello") }
        assertNull(main { draft.add(file) })
        assertTrue(draft.pages.isEmpty())
    }

    @Test
    fun makesOnePdfWithAllPagesInOrder() {
        val colors = listOf(Color.RED, Color.GREEN, Color.BLUE)
        colors.forEach { main { draft.add(photo(it)) } }
        val files = FutureTask { draft.pages.map(draft::make) }.also(Draft.worker::execute).get()
        val pdf = File(app.cacheDir, "test.pdf")
        imagesToPdf(pdf, files.map { file -> { file.inputStream() } })
        val found = FutureTask {
            val picture = Bitmap.createBitmap(30, 40, Bitmap.Config.ARGB_8888)
            PdfRenderer(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY)).use { doc ->
                List(doc.pageCount) { place ->
                    doc.openPage(place).use { it.render(picture, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                    picture.getPixel(15, 20)
                }
            }
        }.also(Draft.worker::execute).get()
        assertEquals(3, found.size)
        for ((a, b) in colors.zip(found)) assertTrue(listOf(16, 8, 0).all { kotlin.math.abs((a shr it and 255) - (b shr it and 255)) < 12 })
    }

    @Test
    fun aBrokenPdfIsNotSaved() {
        assumeTrue(Build.VERSION.SDK_INT > Build.VERSION_CODES.O) // There, the next tests could not open a PDF: see opens().
        repeat(3) { main { draft.add(photo()) } }
        val files = FutureTask { draft.pages.map(draft::make) }.also(Draft.worker::execute).get()
        val pdf = File(app.cacheDir, "test.pdf")
        imagesToPdf(pdf, files.map { file -> { file.inputStream() } })
        val good = pdf.readBytes()
        assertTrue(opens(pdf, 3))
        assertFalse(opens(pdf, 2))
        for (broken in listOf(ByteArray(0), "hello".toByteArray(), good.copyOf(good.size / 2))) {
            pdf.writeBytes(broken)
            assertFalse(opens(pdf, 3))
        }
    }

    private fun <T : Activity> open(kind: Class<T>, page: Int): Activity =
        phone.startActivitySync(Intent(app, kind).putExtra("page", page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

    /** Only with the interface that a screen reader uses. */
    @Test
    fun aScreenReaderCanMoveACornerAndOpenAPage() {
        val id = main { draft.add(photo())!!.id }
        val edit = open(EditActivity::class.java, id)
        waitForWorker()
        phone.waitForIdleSync()
        fun press(view: View) = main { view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK, null) }
        val crop = edit.findViewById<CropView>(R.id.crop)
        val corner = List(crop.childCount) { crop.getChildAt(it) }.first { it.contentDescription.startsWith(app.getString(R.string.scan_corner_3)) }
        assertTrue(corner.createAccessibilityNodeInfo().isClickable)
        press(corner)
        repeat(5) { press(edit.findViewById(R.id.left)) }
        repeat(3) { press(edit.findViewById(R.id.up)) }
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 0f, .95f, .97f, 0f, 1f), draft.pages[0].corners, 0.001f)
        assertEquals(app.getString(R.string.scan_corner_place, app.getString(R.string.scan_corner_3), 95, 97), corner.contentDescription.toString())
        press(edit.findViewById(R.id.turn)) // Now the same corner is at the bottom left, and "left" goes to the bottom of the photo.
        assertTrue(corner.contentDescription.startsWith(app.getString(R.string.scan_corner_4)))
        press(edit.findViewById(R.id.right))
        assertArrayEquals(floatArrayOf(.95f, .96f), draft.pages[0].corners.copyOfRange(4, 6), 0.001f)
        edit.finish()

        val scan = open(ScanActivity::class.java, 0)
        val grid = scan.findViewById<GridView>(R.id.grid)
        phone.waitForIdleSync()
        assertEquals(app.getString(R.string.scan_page_number, 1), grid.getChildAt(0).contentDescription)
        scan.finish()
    }
}
