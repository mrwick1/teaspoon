package dev.mrwick.pdf

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.util.SizeF
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.EditText
import android.widget.GridView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Field
import dev.mrwick.pdfium.Pdfium
import dev.mrwick.pdfium.fields
import dev.mrwick.ui.R as Ui
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.math.abs
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Writing and signing on a page, from a tap to the saved file. */
@RunWith(AndroidJUnit4::class)
class EditTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val context = phone.targetContext
    private lateinit var screen: Activity

    @Before
    fun start() {
        phone.uiAutomation.serviceInfo = phone.uiAutomation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        File(context.filesDir, "signatures").deleteRecursively()
        context.getSharedPreferences("settings", 0).edit().clear().commit() // The app remembers your color and pen.
        val file = File(context.cacheDir, "form.pdf")
        val pdf = PdfDocument()
        for (i in 1..2) pdf.finishPage(pdf.startPage(PdfDocument.PageInfo.Builder(400, 600, i).create()))
        file.outputStream().use(pdf::writeTo)
        open(file)
    }

    private fun open(file: File) {
        screen = phone.startActivitySync(Intent(context, PagesActivity::class.java).setData(Uri.fromFile(file)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("open") { grid.count == 2 }
    }

    @After
    fun finish() = screen.finish()

    private val grid get() = screen.findViewById<GridView>(R.id.grid)
    private val sheet get() = screen.findViewById<View>(R.id.edit_page)

    private fun page(place: Int = 0): Page {
        var page: Page? = null
        phone.runOnMainSync { page = grid.adapter.getItem(place) as Page }
        return page!!
    }

    /** The grid gets the marks when you close the editor. */
    private fun marksAfterDone(place: Int = 0): List<Mark> {
        click(R.id.edit_done)
        return page(place).marks
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (true) {
            var done = false
            phone.runOnMainSync { done = check() }
            if (done) return
            assertTrue(what, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun click(id: Int) = phone.runOnMainSync { assertTrue(screen.findViewById<View>(id).performClick()) }

    private fun nodes(label: String) = phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(label).orEmpty()

    private fun press(label: String) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (true) {
            val node = nodes(label).firstOrNull { it.isClickable && (it.text ?: it.contentDescription)?.toString() == label }
            if (node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            assertTrue("find $label", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    /** Presses the row [name] on a card. */
    private fun choose(name: String) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (true) {
            val row = nodes(name).firstOrNull { it.text?.toString() == name && it.parent?.isClickable == true }?.parent
            if (row?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true) return
            assertTrue("find $name", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun write(text: String, button: String = "Add") {
        type(text)
        press(button)
        waitForScreen()
    }

    private fun type(text: String) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (true) {
            val field = phone.uiAutomation.rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (field?.className == EditText::class.java.name) {
                val what = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
                if (field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, what)) break
            }
            assertTrue("find the input box", SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    /** Waits until the card is gone, or a touch would hit it. */
    private fun waitForScreen() {
        waitFor("card closes") { screen.hasWindowFocus() }
        SystemClock.sleep(400) // While the card moves out, it still takes the touches.
        waitFor("keyboard closes") { phone.uiAutomation.windows.none { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } }
        phone.waitForIdleSync()
    }

    /** Taps an empty place, so that nothing is selected. */
    private fun unselect(x: Float, y: Float) {
        touch(at(x, y))
        waitFor("unselect") { screen.findViewById<View>(R.id.for_page).visibility == View.VISIBLE }
    }

    /** From points on the page to the screen. The page fits in the view with an edge of 16 dp. */
    private fun at(x: Float, y: Float, wide: Float = 400f, high: Float = 600f): Pair<Float, Float> {
        val corner = IntArray(2)
        phone.runOnMainSync { sheet.getLocationOnScreen(corner) }
        val edge = 32 * sheet.resources.displayMetrics.density
        val scale = minOf((sheet.width - edge) / wide, (sheet.height - edge) / high)
        return corner[0] + sheet.width / 2f + (x - wide / 2) * scale to corner[1] + sheet.height / 2f + (y - high / 2) * scale
    }

    private fun touch(from: Pair<Float, Float>, to: Pair<Float, Float> = from) {
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, part: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, from.first + (to.first - from.first) * part, from.second + (to.second - from.second) * part, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            phone.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, 0f)
        if (from != to) for (i in 1..13) {
            // Slows down like a finger. Android guesses the next point, and a sudden stop would be wrong by some dots.
            send(MotionEvent.ACTION_MOVE, minOf(i, 10) / 10f)
            SystemClock.sleep(16)
        }
        send(MotionEvent.ACTION_UP, 1f)
        phone.waitForIdleSync()
    }

    /** Answers the file picker of Android with [file]. */
    private fun answer(action: String, file: File) = phone.addMonitor(
        IntentFilter(action).apply { addCategory(Intent.CATEGORY_OPENABLE); addDataType(if (action == Intent.ACTION_CREATE_DOCUMENT) "application/pdf" else "image/*") },
        Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(Uri.fromFile(file))), true
    )

    private fun near(what: String, expected: Float, real: Float, most: Float = 2f) = assertTrue("$what: $expected and not $real", abs(expected - real) <= most)

    @Test
    fun writesWhereYouTap() {
        click(R.id.edit_first)
        touch(at(100f, 200f))
        write("Arjuna")
        unselect(300f, 500f)
        touch(at(100f, 400f))
        write("Second\nline")
        val (first, second) = marksAfterDone()
        near("left", 100f, first.box.left)
        near("middle", 200f, first.box.centerY())
        near("left", 100f, second.box.left)
        assertEquals("Second\nline", (second.thing as Words).text)
        assertTrue(second.box.height() > 1.8f * first.box.height())
    }

    @Test
    fun movesResizesAndChangesAText() {
        click(R.id.edit_first)
        touch(at(100f, 200f))
        write("Hello")
        touch(at(110f, 200f), at(210f, 300f))
        click(R.id.blue)
        touch(at(210f, 300f)) // A tap on the selected text.
        write("Hello you", "Change")
        click(R.id.edit_done)
        val moved = page().marks.single()
        near("left", 200f, moved.box.left, 3f)
        near("middle", 300f, moved.box.centerY(), 3f)
        assertEquals(0xFF1F3FBF.toInt(), moved.color)

        click(R.id.edit_first)
        touch(at(moved.x, moved.y))
        val dp = sheet.resources.displayMetrics.density
        val corner = at(moved.box.right, moved.box.bottom).let { it.first + 8 * dp to it.second + 8 * dp }
        val start = at(moved.box.left, moved.box.top)
        touch(corner, start.first + (corner.first - start.first) * 2 to start.second + (corner.second - start.second) * 2)
        val bigger = marksAfterDone().single()
        near("size", 2f, bigger.scale / moved.scale, 0.1f)
        near("left stays", moved.box.left, bigger.box.left)
        near("top stays", moved.box.top, bigger.box.top)
    }

    /** Two fingers that move apart from the middle, until they are [times] as far from each other. */
    private fun pinch(times: Float) {
        val (x, y) = at(200f, 300f)
        val down = SystemClock.uptimeMillis()
        val fingers = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun send(action: Int, count: Int, away: Float) {
            val places = Array(2) { i -> MotionEvent.PointerCoords().apply { this.x = x + if (i == 0) -away else away; this.y = y; pressure = 1f; size = 1f } }
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, fingers, places, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            phone.uiAutomation.injectInputEvent(event, true)
            event.recycle()
        }
        val start = 120f
        send(MotionEvent.ACTION_DOWN, 1, start)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, start)
        for (i in 0..20) {
            send(MotionEvent.ACTION_MOVE, 2, start * (1 + (times - 1) * i / 20))
            SystemClock.sleep(16)
        }
        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), 2, start * times)
        send(MotionEvent.ACTION_UP, 1, start * times)
        phone.waitForIdleSync()
    }

    @Test
    fun aWatermarkDoesNotCatchYourTaps() {
        click(R.id.more_all)
        choose("Watermark")
        write("Copy")
        click(R.id.edit_first)
        touch(at(200f, 300f)) // On the watermark.
        write("Over it")
        val marks = marksAfterDone()
        assertEquals(listOf("Copy", "Over it"), marks.map { mark -> mark.thing.let { (it as? Watermark)?.text ?: (it as Words).text } })
        near("left", 200f, marks[1].box.left)
        assertEquals(1, page(1).marks.size)
    }

    @Test
    fun writesWhereYouTapAfterAZoom() {
        click(R.id.edit_first)
        pinch(2.9f)
        val (middleX, middleY) = at(200f, 300f)
        val (x, y) = at(260f, 390f)
        touch(middleX to middleY)
        write("a")
        phone.runOnMainSync { screen.onBackPressed() }
        touch(x to y)
        write("b")
        val (a, b) = marksAfterDone()
        near("middle", 200f, a.box.left)
        near("middle", 300f, a.box.centerY())
        val zoom = 60 / (b.box.left - a.box.left)
        assertTrue("zoom $zoom", zoom in 1.3f..2.9f) // Android starts to zoom when the fingers are 27 mm apart.
        near("same zoom down", 90 / zoom, b.box.centerY() - a.box.centerY())
    }

    @Test
    fun undoStopsWhereYouStarted() {
        phone.runOnMainSync { grid.performItemClick(grid.getChildAt(0), 0, 0) }
        click(R.id.rotate)
        click(R.id.edit_selected)
        touch(at(100f, 200f, 600f, 400f))
        write("On its side")
        click(R.id.page_after)
        phone.runOnMainSync { assertEquals("Page 2 of 2", (sheet.parent as View).findViewById<TextView>(Ui.id.title).text) }
        val undo = screen.findViewById<View>(R.id.undo_mark)
        assertEquals(View.VISIBLE, undo.visibility)
        click(R.id.edit_done)
        val mark = page().marks.single()
        assertEquals(3, mark.turns) // The text is straight on the turned page.
        near("across", 200f, mark.x) // 200 down on the screen is 200 from the left of the file.
        near("start", 500f, mark.box.bottom)
        click(R.id.undo)
        assertEquals(0, page().marks.size)
        assertEquals(1, page().turns)
        click(R.id.edit_selected)
        assertEquals(View.INVISIBLE, undo.visibility)
    }

    @Test
    fun savesTextAndASignature() {
        click(R.id.edit_first)
        touch(at(50f, 100f))
        write("Привет teaspoon")
        unselect(300f, 500f)
        click(R.id.sign)
        waitFor("card") { !screen.hasWindowFocus() } // The page also has a button "Draw".
        press("Draw")
        val box = Rect()
        val last = Rect()
        val end = SystemClock.uptimeMillis() + 10_000
        while (box.isEmpty || box != last) { // The card moves in.
            last.set(box)
            SystemClock.sleep(300)
            nodes("Place to draw").firstOrNull()?.getBoundsInScreen(box)
            assertTrue("find the pad", SystemClock.uptimeMillis() < end)
        }
        touch(box.left + 40f to box.top + 40f, box.right - 40f to box.bottom - 40f)
        press("Use")
        waitForScreen()
        waitFor("signature") { screen.findViewById<View>(R.id.for_mark).visibility == View.VISIBLE }
        click(R.id.red)
        click(R.id.edit_done)
        assertEquals(2, page().marks.size)
        assertEquals(1, Signatures(context).all().size)

        val out = save()
        assertTrue("${out.length()}", out.length() < 60_000)
        var red = 0
        val check = FutureTask {
            val doc = Pdfium.open(ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
            assertEquals(listOf(400f, 600f, 400f, 600f), Pdfium.pageSizes(doc).asList())
            assertEquals(5, Pdfium.find(doc, 0, "Привет")!!.size)
            val picture = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
            Pdfium.render(doc, 0, picture, 0, 0, 400, 600)
            for (x in 0 until 400) for (y in 0 until 600) picture.getPixel(x, y).let { if (Color.red(it) > 150 && Color.green(it) < 120) red++ }
            Pdfium.close(doc)
        }
        Pdfium.thread.execute(check)
        check.get()
        assertTrue("red dots: $red", red > 60)
    }

    private fun save(): File {
        val out = File(context.cacheDir, "out.pdf").apply { delete() }
        val monitor = answer(Intent.ACTION_CREATE_DOCUMENT, out.apply { createNewFile() })
        click(R.id.save)
        press("Save") // On the card.
        waitFor("save") { out.length() > 0 && !screen.hasWindowFocus() }
        phone.removeMonitor(monitor)
        return out
    }

    // Forms

    /** Two pages. The first has a name, a color, a tick, notes and a signature, from the top down. Opens it in the editor. */
    private fun openForm() {
        phone.runOnMainSync { screen.finish() }
        val look = "/Type/Annot/Subtype/Widget/F 4/P 3 0 R/DA(/Helv 0 Tf 0 g)"
        val boxes = listOf(
            "/FT/Tx/T(name)/TU(Your name)/MaxLen 12/Rect[100 500 300 520]", "/FT/Ch/Ff 131072/T(color)/Opt[(Red)(Green)(Blue)]/Rect[100 450 300 470]",
            "/FT/Btn/T(agree)/AS/Off/AP<</N<</Yes 12 0 R/Off 13 0 R>>>>/Rect[100 400 112 412]", "/FT/Tx/Ff 4096/T(notes)/MK<</BG[1 1 0]>>/Rect[100 300 300 380]",
            "/FT/Sig/T(sign)/Rect[100 200 300 250]",
        )
        fun picture(content: String) = "<</Type/XObject/Subtype/Form/BBox[0 0 12 12]/Length ${content.length}>> stream\n$content\nendstream"
        val objects = listOf(
            "<</Type/Catalog/Pages 2 0 R/AcroForm<</DR<</Font<</Helv 5 0 R>>>>/Fields[6 0 R 7 0 R 8 0 R 9 0 R 10 0 R]>>>>", "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>",
            "<</Type/Page/Parent 2 0 R/MediaBox[0 0 400 600]/Annots[6 0 R 7 0 R 8 0 R 9 0 R 10 0 R]>>", "<</Type/Page/Parent 2 0 R/MediaBox[0 0 400 600]>>",
            "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>",
        ) + boxes.map { "<<$look$it>>" } + listOf("<<>>", picture("0 0 12 12 re f"), picture("0 0 12 12 re S"))
        val file = File(context.cacheDir, "boxes.pdf")
        file.writeText("%PDF-1.7\n" + objects.withIndex().joinToString("") { (i, it) -> "${i + 1} 0 obj $it endobj\n" } + "trailer <</Root 1 0 R>>\n")
        open(file)
        click(R.id.edit_first)
        waitForBoxes { size == 5 }
    }

    /** The boxes of the page on the screen. They come from the open PDF, so this also checks that it has the answers. */
    private fun waitForBoxes(check: List<Field>.() -> Boolean) = waitFor("boxes") { (sheet as EditView).fields.check() }

    private fun <T> read(file: File, check: (Long) -> T): T = FutureTask {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
        check(doc).also { Pdfium.close(doc) }
    }.also(Pdfium.thread::execute).get()

    @Test
    fun fillsAForm() {
        openForm()
        touch(at(200f, 90f))
        type("Ada Lovelace the first")
        press("Next box")
        press("Green")
        press("Next box")
        type("One\nTwo")
        press("Done")
        waitForScreen()
        touch(at(106f, 194f))
        waitForBoxes { this[2].on }
        assertEquals("a box is not a mark", 0, marksAfterDone().size)
        val fields = read(save()) { Pdfium.fields(it, 0) }
        assertEquals("Ada Lovelace", fields[0].value) // The box takes 12 letters.
        assertEquals("Green", fields[1].options.single { it.on }.text)
        assertTrue(fields[2].on)
        assertEquals("One\nTwo", fields[3].value)
    }

    @Test
    fun undoesEachAnswer() {
        openForm()
        touch(at(200f, 90f))
        write("Ada", "Done")
        touch(at(106f, 194f))
        waitForBoxes { this[2].on && this[0].value == "Ada" }
        click(R.id.page_after)
        waitForBoxes { isEmpty() }
        click(R.id.undo_mark) // Goes back to the page of the answer.
        waitForBoxes { size == 5 && !this[2].on && this[0].value == "Ada" }
        click(R.id.undo_mark)
        waitForBoxes { this[0].value.isEmpty() }
        assertEquals(View.INVISIBLE, screen.findViewById<View>(R.id.undo_mark).visibility)
    }

    /** The font of the phone draws these letters. The yellow box must not cover them. */
    @Test
    fun writesInEachLanguageInABox() {
        openForm()
        touch(at(200f, 260f))
        write("नमस्ते", "Done")
        val mark = marksAfterDone().single()
        near("left", 100f, mark.box.left)
        near("top", 220f, mark.box.top)
        val dark = read(save()) {
            val picture = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
            Pdfium.render(it, 0, picture, 0, 0, 400, 600)
            (100 until 300).sumOf { x -> (220 until 300).count { y -> Color.green(picture.getPixel(x, y)) < 128 } }
        }
        assertTrue("dark dots: $dark", dark > 30)
    }

    @Test
    fun signsInTheBox() {
        Signatures(context).add(Signature.of(listOf(floatArrayOf(0f, 0f, 300f, 100f))))
        openForm()
        touch(at(200f, 375f))
        press("Signature 1")
        waitForScreen()
        val box = marksAfterDone().single().box
        assertTrue("$box", RectF(99f, 349f, 301f, 401f).contains(box))
        near("fills the box", 50f, box.height())
        click(R.id.undo)
        assertEquals(0, page().marks.size)
        assertEquals("one step", View.INVISIBLE, screen.findViewById<View>(R.id.undo).visibility)
    }

    @Test
    fun keepsTheAnswersWhenTheActivityStartsAgain() {
        openForm()
        touch(at(200f, 90f))
        write("Ada", "Done")
        val monitor = Instrumentation.ActivityMonitor(PagesActivity::class.java.name, null, false)
        phone.addMonitor(monitor)
        phone.runOnMainSync { screen.recreate() }
        screen = phone.waitForMonitorWithTimeout(monitor, 10_000)!!
        phone.removeMonitor(monitor)
        waitFor("again") { sheet.isShown }
        waitForBoxes { size == 5 && this[0].value == "Ada" }
    }

    /** Never touches the screen. */
    @Test
    fun aScreenReaderCanFillAForm() {
        openForm()
        press("Your name, empty")
        write("Ada", "Done")
        waitForBoxes { this[0].value == "Ada" }
        press("agree")
        waitForBoxes { this[2].on }
        val node = nodes("agree").first { it.isCheckable }
        node.refresh()
        assertTrue(node.isChecked)
        assertTrue(nodes("Your name, Ada").isNotEmpty())
    }

    // Text that is in the file

    /** Two pages. The first one has three lines and a box to fill in. Opens it in the editor. */
    private fun openLetter() {
        phone.runOnMainSync { screen.finish() }
        val text = "BT /F1 16 Tf 50 500 Td (Meeting on Monday) Tj 0 -40 Td (See you there) Tj 0 -40 Td (Bring a pen) Tj ET"
        val objects = listOf(
            "<</Type/Catalog/Pages 2 0 R/AcroForm<</DR<</Font<</Helv 5 0 R>>>>/Fields[6 0 R]>>>>", "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>",
            "<</Type/Page/Parent 2 0 R/MediaBox[0 0 400 600]/Resources<</Font<</F1 5 0 R>>>>/Contents 7 0 R/Annots[6 0 R]>>", "<</Type/Page/Parent 2 0 R/MediaBox[0 0 400 600]>>",
            "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>",
            "<</Type/Annot/Subtype/Widget/F 4/P 3 0 R/DA(/Helv 0 Tf 0 g)/FT/Tx/T(name)/TU(Your name)/Rect[100 200 300 220]>>", "<</Length ${text.length}>> stream\n$text\nendstream",
        )
        val file = File(context.cacheDir, "letter.pdf")
        file.writeText("%PDF-1.7\n" + objects.withIndex().joinToString("") { (i, it) -> "${i + 1} 0 obj $it endobj\n" } + "trailer <</Root 1 0 R>>\n")
        open(file)
        click(R.id.edit_first)
        waitForLines("Meeting on Monday", "See you there", "Bring a pen")
    }

    /** The lines come from the PDF on the screen, so this also checks that it has the change. */
    private fun waitForLines(vararg lines: String) = waitFor("lines ${lines.asList()}") { (sheet as EditView).lines?.map { it.first } == lines.asList() }

    @Test
    fun changesTextInTheFileAndSavesIt() {
        openLetter()
        touch(at(100f, 95f))
        write("Meeting on Friday", "Change")
        waitForLines("Meeting on Friday", "See you there", "Bring a pen")
        touch(at(47f, 175f)) // Just missed.
        write("Bring two pens", "Change")
        waitForLines("Meeting on Friday", "See you there", "Bring two pens")
        touch(at(200f, 390f))
        write("Ada", "Done")
        assertEquals("no marks", 0, marksAfterDone().size)
        val (text, fields) = read(save()) { (Pdfium.text(it, 0)!![0] as String) to Pdfium.fields(it, 0) }
        assertEquals(listOf("Meeting on Friday", "See you there", "Bring two pens"), text.split('\n').map(String::trim).take(3))
        assertEquals("Ada", fields.single().value)
    }

    @Test
    fun undoesAChangeOfText() {
        openLetter()
        touch(at(100f, 95f))
        write("Meeting on Friday", "Change")
        waitForLines("Meeting on Friday", "See you there", "Bring a pen")
        click(R.id.page_after)
        click(R.id.undo_mark) // Goes back to the page of the change.
        waitForLines("Meeting on Monday", "See you there", "Bring a pen")
        assertEquals(View.INVISIBLE, screen.findViewById<View>(R.id.undo_mark).visibility)
    }

    /** The phone writes the line, and both the empty line and the new text are one step. */
    @Test
    fun writesALineWithNewLettersInAFontOfThePhone() {
        openLetter()
        touch(at(100f, 95f))
        write("Встреча", "Change")
        waitForLines("See you there", "Bring a pen")
        val mark = marksAfterDone().single()
        assertEquals("Встреча", (mark.thing as Words).text)
        near("left", 50f, mark.box.left)
        near("letters", 16f, mark.scale * Words.SIZE, 2.5f)
        near("place", 95f, mark.y, 5f)
        read(save()) {
            assertEquals(5, Pdfium.find(it, 0, "Встреча")!!.size)
            assertEquals(0, Pdfium.find(it, 0, "Monday")!!.size)
        }
        waitForSaved()
        click(R.id.undo)
        assertEquals(0, page().marks.size + page().edits.size)
    }

    private fun waitForSaved() {
        press("Done")
        waitForScreen()
    }

    @Test
    fun keepsTheCardOpenForALineThatIsTooLong() {
        openLetter()
        touch(at(100f, 95f))
        type("Meeting on Monday ".repeat(5))
        press("Change")
        waitFor("still open") { !screen.hasWindowFocus() }
        val end = SystemClock.uptimeMillis() + 10_000
        while (nodes("too long").isEmpty()) assertTrue("says why", SystemClock.uptimeMillis() < end)
        press("Cancel")
        waitForScreen()
        assertEquals(0, page().edits.size)
    }

    @Test
    fun writesNextToOrOnTopOfText() {
        openLetter()
        touch(at(100f, 95f))
        press("Write new text here")
        write("New")
        near("place", 100f, marksAfterDone().single().box.left)
    }

    @Test
    fun keepsTheChangesWhenTheActivityStartsAgain() {
        openLetter()
        touch(at(100f, 135f))
        write("See you soon", "Change")
        val monitor = Instrumentation.ActivityMonitor(PagesActivity::class.java.name, null, false)
        phone.addMonitor(monitor)
        phone.runOnMainSync { screen.recreate() }
        screen = phone.waitForMonitorWithTimeout(monitor, 10_000)!!
        phone.removeMonitor(monitor)
        waitFor("again") { sheet.isShown }
        waitForLines("Meeting on Monday", "See you soon", "Bring a pen")
    }

    /** Never touches the screen. */
    @Test
    fun aScreenReaderChangesALine() {
        openLetter()
        press("See you there")
        write("See you", "Change")
        waitForLines("Meeting on Monday", "See you", "Bring a pen")
        assertTrue(nodes("See you").any { it.isClickable })
    }

    private fun photo(draw: (Canvas, Paint) -> Unit): File {
        val picture = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(picture)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        // Gray paper that gets darker to the right.
        for (x in 0 until 1200) canvas.drawRect(x.toFloat(), 0f, x + 1f, 900f, paint.apply { color = Color.rgb(220 - x / 12, 215 - x / 12, 200 - x / 12) })
        paint.color = 0xFF20307A.toInt()
        paint.strokeWidth = 9f
        draw(canvas, paint)
        return File(context.cacheDir, "photo.png").also { file -> file.outputStream().use { picture.compress(Bitmap.CompressFormat.PNG, 100, it) } }
    }

    @Test
    fun takesTheInkFromAPhoto() {
        val file = photo { canvas, paint ->
            canvas.drawLine(400f, 500f, 900f, 350f, paint)
            canvas.drawLine(400f, 350f, 900f, 500f, paint)
            canvas.drawCircle(60f, 60f, 3f, paint) // Dirt.
        }
        click(R.id.edit_first)
        val monitor = answer(Intent.ACTION_OPEN_DOCUMENT, file)
        click(R.id.sign)
        press("Use a photo")
        waitFor("signature") { screen.findViewById<View>(R.id.for_mark).visibility == View.VISIBLE }
        phone.removeMonitor(monitor)
        val mark = marksAfterDone().single()
        near("form", 500f / 150, mark.thing.width / mark.thing.height, 0.3f)
        val picture = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
        mark.draw(Canvas(picture))
        near("middle has ink", 255f, Color.alpha(picture.getPixel(200, 300)).toFloat(), 60f)
        assertEquals("paper is clear", 0, Color.alpha(picture.getPixel(200, mark.box.top.toInt() + 4)))
    }

    @Test
    fun saysNoToAPhotoWithoutInk() {
        val file = photo { _, _ -> }
        assertNull(Signatures(context).fromPhoto(Uri.fromFile(file)))
        assertNotNull(Signatures(context).run { add(Signature.of(listOf(floatArrayOf(1f, 1f)))) })
    }

    @Test
    fun keepsTheMarksWhenTheActivityStartsAgain() {
        click(R.id.edit_first)
        click(R.id.page_after)
        click(R.id.add_text)
        write("Still here")
        val monitor = Instrumentation.ActivityMonitor(PagesActivity::class.java.name, null, false)
        phone.addMonitor(monitor)
        phone.runOnMainSync { screen.recreate() }
        screen = phone.waitForMonitorWithTimeout(monitor, 10_000)!!
        phone.removeMonitor(monitor)
        waitFor("again") { sheet.isShown }
        val mark = marksAfterDone(1).single()
        assertEquals("Still here", (mark.thing as Words).text)
        near("middle", 200f, mark.x)
        near("middle", 300f, mark.y)
    }

    /** Never touches the screen. */
    @Test
    fun aScreenReaderCanWriteAndMove() {
        click(R.id.edit_first)
        press("Text")
        write("Spoken")
        val before = box()
        val node = nodes("Spoken").first { it.isClickable }
        assertTrue(node.performAction(R.id.move_left))
        assertTrue(node.performAction(R.id.move_up))
        assertTrue(node.performAction(R.id.bigger))
        val after = marksAfterDone().single()
        near("left", before.centerX() - 12, after.x)
        near("up", before.centerY() - 12, after.y)
        assertTrue(after.box.width() > before.width() * 1.05f)
        click(R.id.edit_first)
        assertTrue(nodes("Spoken").first { it.isClickable }.performAction(R.id.erase))
        assertEquals(0, marksAfterDone().size)
    }

    private fun box(): RectF {
        click(R.id.edit_done)
        return page().marks.single().box.also { click(R.id.edit_first) }
    }

    /** Two pages. The first one has two lines of three words, with letters of 14 points. */
    private fun openText() {
        screen.finish()
        val file = File(context.cacheDir, "text.pdf")
        val pdf = PdfDocument()
        val paint = Paint().apply { textSize = 14f }
        for (i in 1..2) {
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(400, 600, i).create())
            if (i == 1) {
                page.canvas.drawText("Morning coffee grounds", 50f, 100f, paint)
                page.canvas.drawText("Evening garden lights", 50f, 120f, paint)
            }
            else page.canvas.drawText("Outside", 50f, 700f, paint) // Nobody can see it.
            pdf.finishPage(page)
        }
        file.outputStream().use(pdf::writeTo)
        open(file)
    }

    private fun highlighter(help: String, row: String = "Highlight") {
        click(R.id.mark_text)
        choose(row)
        waitForScreen()
        waitFor(help) { screen.findViewById<TextView>(R.id.edit_help).text.startsWith(help) && (screen.findViewById<View>(R.id.edit_page) as EditView).text != null }
    }

    private fun boxes(mark: Mark) = (mark.thing as Highlight).boxes.map { RectF(it).apply { offset(mark.box.left, mark.box.top) } }

    @Test
    fun highlightsTheWordsUnderTheFinger() {
        openText()
        click(R.id.edit_first)
        highlighter("Move your finger")
        val paint = Paint().apply { textSize = 14f }
        val coffee = 50 + paint.measureText("Morning ")
        touch(at(60f, 95f)) // A tap marks one word.
        click(R.id.blue) // Green.
        touch(at(coffee + 10, 95f), at(60f, 116f)) // From the second word to the first one on the next line.
        touch(at(200f, 400f)) // Nothing is here.
        click(R.id.edit_done)
        val (word, lines) = page().marks
        val one = boxes(word).single()
        near("left", 50f, one.left)
        near("right", 50 + paint.measureText("Morning"), one.right)
        assertTrue("$one", one.top < 92 && one.bottom > 99 && one.height() < 24)
        assertEquals(0xFFFFEE58.toInt(), word.color)
        val (first, second) = boxes(lines)
        near("left", coffee, first.left)
        near("right", 50 + paint.measureText("Morning coffee grounds"), first.right)
        near("left", 50f, second.left)
        near("right", 50 + paint.measureText("Evening"), second.right)
        assertEquals(0xFFA5E88F.toInt(), lines.color)
    }

    @Test
    fun changesAndDeletesAHighlight() {
        openText()
        click(R.id.edit_first)
        highlighter("Move your finger")
        touch(at(60f, 95f))
        touch(at(60f, 116f))
        phone.runOnMainSync { screen.onBackPressed() } // Leaves the highlighter, not the page.
        assertEquals(View.VISIBLE, screen.findViewById<View>(R.id.for_page).visibility)
        touch(at(60f, 95f), at(200f, 300f)) // It stays on its text.
        touch(at(60f, 95f))
        waitFor("selected") { screen.findViewById<View>(R.id.delete_mark).visibility == View.VISIBLE }
        assertEquals(View.GONE, screen.findViewById<View>(R.id.change_mark).visibility)
        click(R.id.red) // Pink.
        unselect(200f, 400f)
        touch(at(60f, 116f))
        click(R.id.delete_mark)
        click(R.id.undo_mark)
        click(R.id.edit_done)
        val marks = page().marks
        assertEquals(listOf(0xFFFFB3D1.toInt(), 0xFFFFEE58.toInt()), marks.map { it.color })
        near("stays", 50f, marks[0].box.left)
        val again = marksFromBytes(marksToBytes(listOf(page())), listOf(page().copy(marks = emptyList()))).single().marks
        assertEquals(marks.map { it.box to it.color }, again.map { it.box to it.color })
    }

    @Test
    fun highlightsWithABoxOnAScanAndSaves() {
        openText()
        click(R.id.edit_first)
        click(R.id.page_after)
        highlighter("This page is a picture")
        touch(at(100f, 200f), at(200f, 260f))
        click(R.id.page_before)
        waitFor("text") { screen.findViewById<TextView>(R.id.edit_help).text.startsWith("Move your finger") }
        touch(at(60f, 95f))
        click(R.id.edit_done)
        val box = page(1).marks.single().box
        for ((a, b) in listOf(100f to box.left, 200f to box.top, 200f to box.right, 260f to box.bottom)) near("box", a, b, 3f)
        val out = save()
        val check = FutureTask {
            val doc = Pdfium.open(ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
            val picture = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
            Pdfium.render(doc, 1, picture, 0, 0, 400, 600)
            val dots = listOf(picture.getPixel(150, 230), picture.getPixel(150, 280))
            Pdfium.close(doc)
            dots
        }
        Pdfium.thread.execute(check)
        assertEquals(listOf(0xFFFFEE58.toInt(), Color.WHITE), check.get())
        assertEquals(2, Regex("/Subtype ?/Highlight").findAll(out.readText(Charsets.ISO_8859_1)).count())
    }

    @Test
    fun drawsLinesUnderAndThroughText() {
        openText()
        click(R.id.edit_first)
        highlighter("Move your finger", "Underline")
        click(R.id.red)
        touch(at(60f, 95f))
        click(R.id.stop)
        highlighter("Move your finger", "Strike through")
        touch(at(60f, 116f))
        click(R.id.edit_done)
        val marks = page().marks
        assertEquals(listOf(Highlight.UNDER, Highlight.THROUGH), marks.map { (it.thing as Highlight).style })
        assertEquals(List(2) { 0xFFC62828.toInt() }, marks.map { it.color })
        val again = marksFromBytes(marksToBytes(listOf(page())), listOf(page().copy(marks = emptyList()))).single().marks
        assertEquals(marks.map { it.box to (it.thing as Highlight).style }, again.map { it.box to (it.thing as Highlight).style })
        val out = save()
        val text = out.readText(Charsets.ISO_8859_1)
        for (kind in listOf("Underline", "StrikeOut")) assertEquals(kind, 1, Regex("/Subtype ?/$kind").findAll(text).count())
        // The screen and the file show the lines in the same place.
        val drawn = Bitmap.createBitmap(1600, 2400, Bitmap.Config.ARGB_8888)
        Canvas(drawn).run { drawColor(Color.WHITE); scale(4f, 4f); marks.forEach { it.draw(this) } }
        val saved = picture(out, 1600, 2400)
        for (mark in marks) {
            val x = (mark.box.right * 4).toInt() - 2
            fun red(picture: Bitmap) = ((mark.box.top * 4).toInt() - 4..(mark.box.bottom * 4).toInt() + 4).filter { y -> picture.getPixel(x, y).let { Color.red(it) > 150 && Color.green(it) < 120 } }
            assertTrue(red(drawn).isNotEmpty())
            near("top of the line", red(drawn).first().toFloat(), red(saved).first().toFloat(), 1.5f)
            near("bottom of the line", red(drawn).last().toFloat(), red(saved).last().toFloat(), 1.5f)
        }
    }

    /** The first page has secret text and a secret picture. The second page draws another picture, but has both in its list. */
    @Test
    fun whatYouBlackOutIsNotInTheNewFile() {
        phone.runOnMainSync { screen.finish() }
        val list = "/Resources<</Font<</F1 5 0 R>>/XObject 8 0 R>>"
        fun stream(entries: String, data: String) = "<<$entries/Length ${data.length}>> stream\n$data\nendstream"
        val image = "/Type/XObject/Subtype/Image/Width 4/Height 4/ColorSpace/DeviceGray/BitsPerComponent 8"
        val objects = listOf(
            "<</Type/Catalog/Pages 2 0 R/Outlines 11 0 R>>", "<</Type/Pages/Kids[3 0 R 4 0 R]/Count 2>>",
            "<</Type/Page/Parent 2 0 R/MediaBox[0 0 400 600]$list/Contents 6 0 R/Annots[13 0 R]>>",
            "<</Type/Page/Parent 2 0 R/MediaBox[0 0 400 600]$list/Contents 7 0 R/Annots[14 0 R]>>",
            "<</Type/Font/Subtype/Type1/BaseFont/Helvetica/Encoding/WinAnsiEncoding>>",
            stream("", "BT /F1 16 Tf 50 500 Td (Password Rumpel) Tj ET q 100 0 0 100 50 200 cm /Secret Do Q"),
            stream("", "BT /F1 16 Tf 50 500 Td (Nothing to hide) Tj ET q 100 0 0 100 50 200 cm /Open Do Q"),
            "<</Secret 9 0 R/Open 10 0 R>>", stream(image, "SecretPictureABC"), stream(image, "PublicPictureABC"),
            "<</First 12 0 R/Last 12 0 R/Count 1>>", "<</Title(Rumpel chapter)/Parent 11 0 R/Dest[3 0 R/Fit]>>",
            "<</Type/Annot/Subtype/Text/Rect[10 10 30 30]/Contents(Rumpel note)/P 3 0 R>>",
            "<</Type/Annot/Subtype/Link/Rect[40 480 360 520]/Border[0 0 0]/Dest[3 0 R/Fit]>>",
        )
        val file = File(context.cacheDir, "secret.pdf")
        file.writeText("%PDF-1.7\n" + objects.withIndex().joinToString("") { (i, it) -> "${i + 1} 0 obj $it endobj\n" } + "trailer <</Root 1 0 R>>\n")
        open(file)
        click(R.id.edit_first)
        highlighter("Cover text", "Black out")
        assertEquals(View.GONE, screen.findViewById<View>(R.id.red).visibility)
        touch(at(60f, 95f), at(150f, 95f))
        touch(at(40f, 290f), at(160f, 410f)) // The picture is not near the text.
        click(R.id.edit_done)
        val (words, box) = page().marks
        assertEquals(listOf(Highlight.HIDES, Highlight.HIDES), listOf(words, box).map { (it.thing as Highlight).style })
        assertEquals(Color.BLACK, words.color)
        val out = save()
        // The file, and then each part of it that is packed.
        val bytes = out.readText(Charsets.ISO_8859_1).let { file ->
            file + Regex("stream\r\n").findAll(file).joinToString("") {
                try { java.util.zip.InflaterInputStream(file.substring(it.range.last + 1).byteInputStream(Charsets.ISO_8859_1)).readBytes().toString(Charsets.ISO_8859_1) } catch (e: java.io.IOException) { "" }
            }
        }
        for (secret in listOf("Rumpel", "SecretPictureABC")) assertFalse(secret, secret in bytes)
        for (open in listOf("Nothing to hide", "PublicPictureABC")) assertTrue(open, open in bytes)
        read(out) { doc ->
            assertEquals(listOf(400f, 600f, 400f, 600f), Pdfium.pageSizes(doc).asList())
            assertNull(Pdfium.text(doc, 0))
            assertTrue("Nothing to hide" in Pdfium.text(doc, 1)!![0] as String)
            val picture = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
            Pdfium.render(doc, 0, picture, 0, 0, 400, 600)
            for ((x, y) in listOf(60 to 95, 150 to 97, 100 to 350)) assertTrue("$x, $y", Color.red(picture.getPixel(x, y)) < 40)
            assertTrue(Color.red(picture.getPixel(300, 95)) > 230)
            Pdfium.render(doc, 1, picture, 0, 0, 400, 600)
            assertTrue(Color.red(picture.getPixel(100, 350)) in 40..200) // The letters of its data are gray.
        }
    }

    private fun picture(file: File, width: Int, height: Int): Bitmap = FutureTask {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
            Pdfium.render(doc, 0, it, 0, 0, width, height)
            Pdfium.close(doc)
        }
    }.also(Pdfium.thread::execute).get()

    @Test
    fun writesBoldAndTakesItAway() {
        context.getSharedPreferences("settings", 0).edit().remove("bold").commit()
        click(R.id.edit_first)
        click(R.id.add_text)
        type("A loud and clear word")
        press("Bold")
        press("Add")
        waitForScreen()
        waitFor("bold") { screen.findViewById<View>(R.id.change_mark).isShown }
        val wide = box().width()
        assertEquals(Words.BOLD, (page().marks.single().thing as Words).font)
        touch(at(200f, 300f)) // Selects it.
        click(R.id.change_mark)
        press("Bold")
        press("Change")
        waitForScreen()
        val mark = marksAfterDone().single()
        assertEquals(0, (mark.thing as Words).font)
        assertTrue("${mark.box.width()} $wide", mark.box.width() < wide)
        click(R.id.edit_first)
        click(R.id.undo_mark)
        // The next text is bold too.
        click(R.id.add_text)
        write("Again")
        assertEquals(Words.BOLD, (marksAfterDone().last().thing as Words).font)
        context.getSharedPreferences("settings", 0).edit().remove("bold").commit()
    }

    private val kept get() = File(context.filesDir, "pictures").list().orEmpty().size

    /** Puts [file] on the page as you do, but the file picker answers at once. */
    private fun putPhoto(file: File) {
        val monitor = answer(Intent.ACTION_OPEN_DOCUMENT, file)
        click(R.id.photo)
        waitFor("photo") { screen.findViewById<View>(R.id.delete_mark).isShown }
        phone.removeMonitor(monitor)
        phone.waitForIdleSync()
    }

    @Test
    fun putsAPhotoOnThePageAndSavesItSmall() {
        // Noise, as in a real photo. Without a JPEG it would take millions of bytes.
        val random = java.util.Random(1)
        val photo = Bitmap.createBitmap(1600, 1200, Bitmap.Config.ARGB_8888)
        photo.setPixels(IntArray(1600 * 1200) { Color.rgb(180 + random.nextInt(20), 40 + random.nextInt(20), 40 + random.nextInt(20)) }, 0, 1600, 0, 0, 1600, 1200)
        val file = File(context.cacheDir, "photo.png").also { file -> file.outputStream().use { photo.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        val before = kept
        click(R.id.edit_first)
        putPhoto(file)
        assertFalse(visible(R.id.black))
        touch(at(200f, 300f), at(150f, 200f))
        val mark = marksAfterDone().single()
        near("form", 4 / 3f, mark.box.width() / mark.box.height(), 0.02f)
        near("middle", 150f, mark.x)
        near("middle", 200f, mark.y)
        assertEquals(before + 1, kept)
        val out = save()
        assertTrue("${out.length()}", out.length() < 700_000)
        assertTrue("/DCTDecode" in out.readText(Charsets.ISO_8859_1))
        val picture = picture(out, 400, 600)
        assertTrue(picture.getPixel(150, 200).let { Color.red(it) > 160 && Color.green(it) < 90 })
        assertEquals(Color.WHITE, picture.getPixel(300, 450))
        press("Done")
        waitForScreen()
        phone.runOnMainSync { screen.finish() }
        waitFor("no copy stays") { kept == before }
    }

    @Test
    fun aStampStaysClearAlsoWhenTheActivityStartsAgain() {
        val stamp = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        Canvas(stamp).drawCircle(200f, 200f, 180f, Paint().apply { color = Color.BLUE; style = Paint.Style.STROKE; strokeWidth = 40f })
        val file = File(context.cacheDir, "stamp.png").also { file -> file.outputStream().use { stamp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        openText()
        click(R.id.edit_first)
        putPhoto(file)
        touch(at(200f, 300f), at(100f, 110f)) // Over the text.
        val monitor = Instrumentation.ActivityMonitor(PagesActivity::class.java.name, null, false)
        phone.addMonitor(monitor)
        phone.runOnMainSync { screen.recreate() }
        screen = phone.waitForMonitorWithTimeout(monitor, 10_000)!!
        phone.removeMonitor(monitor)
        waitFor("again") { sheet.isShown }
        val mark = marksAfterDone().single()
        near("middle", 100f, mark.x)
        val picture = picture(save(), 400, 600)
        val dark = (60 until 140).sumOf { x -> (88 until 124).count { y -> picture.getPixel(x, y).let { Color.red(it) < 100 && Color.blue(it) < 100 } } }
        assertTrue("the text shows through: $dark", dark > 60)
        val edge = (mark.box.left + mark.box.width() * 0.05f).toInt()
        assertTrue(picture.getPixel(edge, mark.y.toInt()).let { Color.blue(it) > 200 && Color.red(it) < 60 })
    }

    @Test
    fun saysNoToAFileThatIsNoPhoto() {
        val before = kept
        val bad = File(context.cacheDir, "bad.png").apply { writeText("no photo") }
        assertTrue(runCatching { Pictures(context).add(Uri.fromFile(bad)) }.isFailure)
        assertEquals(before, kept)
    }

    @Test
    fun aScreenReaderHighlightsALine() {
        openText()
        click(R.id.edit_first)
        highlighter("Move your finger")
        press("Evening garden lights")
        click(R.id.edit_done)
        assertTrue(boxes(page().marks.single()).single().let { it.top > 100 && it.right > 160 })
    }

    @Test
    fun twoFingersDoNotHighlight() {
        click(R.id.edit_first)
        highlighter("This page is a picture")
        pinch(2f)
        assertEquals(0, marksAfterDone().size)
    }

    private fun visible(id: Int) = screen.findViewById<View>(id).visibility == View.VISIBLE

    @Test
    fun drawsWithOneFinger() {
        click(R.id.edit_first)
        click(R.id.draw)
        touch(at(100f, 200f), at(300f, 260f))
        touch(at(200f, 230f)) // On the line. While you draw, a tap is a dot and selects nothing.
        pinch(1.5f)
        click(R.id.undo_mark)
        assertTrue("still drawing", visible(R.id.stop))
        click(R.id.stop)
        assertTrue(visible(R.id.for_page))
        val mark = marksAfterDone().single()
        val pen = (mark.thing as Line).wide / 2
        for ((a, b) in listOf(100f - pen to mark.box.left, 200f - pen to mark.box.top, 300f + pen to mark.box.right, 260f + pen to mark.box.bottom)) near("line", a, b, 3f)
    }

    @Test
    fun tapsInsideACircleThatYouDrew() {
        click(R.id.edit_first)
        click(R.id.draw)
        for ((from, to) in listOf(100f to 200f, 300f to 200f, 300f to 400f, 100f to 400f, 100f to 200f).zipWithNext()) touch(at(from.first, from.second), at(to.first, to.second))
        click(R.id.stop)
        touch(at(200f, 300f))
        write("Inside")
        unselect(200f, 550f)
        touch(at(300f, 300f)) // On a line.
        waitFor("selected") { visible(R.id.delete_mark) }
        assertEquals(View.GONE, screen.findViewById<View>(R.id.change_mark).visibility)
        click(R.id.delete_mark)
        val marks = marksAfterDone()
        assertEquals(listOf("Line", "Line", "Line", "Words"), marks.map { it.thing.javaClass.simpleName })
        near("left", 200f, marks.last().box.left)
    }

    @Test
    fun choosesAnyColorAndRemembersIt() {
        click(R.id.edit_first)
        click(R.id.draw)
        click(R.id.pen) // Thick.
        click(R.id.any_color)
        press("Green, shade 2 of 5")
        waitForScreen()
        touch(at(100f, 200f), at(300f, 200f))
        click(R.id.stop)
        click(R.id.add_text)
        write("Same color")
        click(R.id.any_color)
        press("Pink, shade 2 of 5")
        waitForScreen()
        val (line, text) = marksAfterDone()
        val green = 0xFF2E7D32.toInt()
        assertEquals(green, line.color)
        assertEquals(0xFFC2186B.toInt(), text.color)
        assertEquals(0xFFC2186B.toInt(), context.getSharedPreferences("settings", 0).getInt("ink", 0))
        val out = save()
        val dots = read(out) { doc ->
            val picture = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888)
            Pdfium.render(doc, 0, picture, 0, 0, 400, 600)
            listOf(picture.getPixel(200, 200), picture.getPixel(200, 220))
        }
        assertEquals(listOf(green, Color.WHITE), dots)
    }

    @Test
    fun keepsADrawingWhenTheActivityStartsAgain() {
        val old = Line.on(floatArrayOf(50f, 60f, 350f, 90f, 200f, 500f), 2.5f, Color.BLUE)
        val dot = Line.on(floatArrayOf(10f, 10f), 1.2f, Color.RED)
        val (newOld, newDot) = marksFromBytes(marksToBytes(listOf(Page(7, 0, 0, marks = listOf(old, dot)))), listOf(Page(7, 0, 0))).single().marks
        for ((a, b) in listOf(old to newOld, dot to newDot)) {
            assertEquals(a.copy(thing = b.thing), b)
            val points = (a.thing as Line).points.zip((b.thing as Line).points)
            assertEquals(a.thing.points.size, points.size)
            points.forEach { (x, y) -> near("point", x, y, 0.01f) }
            assertEquals(a.thing.wide, b.thing.wide)
        }
        val smaller = dot.resized(0.5f, SizeF(400f, 600f))
        assertTrue("does not jump to a big dot", smaller.scale <= dot.scale)
    }
}
