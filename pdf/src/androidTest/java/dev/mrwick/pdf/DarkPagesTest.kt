package dev.mrwick.pdf

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.pdf.PdfDocument
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.MotionEvent.ACTION_DOWN
import android.view.MotionEvent.ACTION_UP
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Pdfium
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DarkPagesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val sky = Color.rgb(40, 110, 200)
    private val dark = Color.rgb(26, 26, 26)

    private fun picture(background: Int, line: Int) = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888).apply {
        eraseColor(background)
        Canvas(this).drawRect(0f, 90f, 300f, 110f, Paint().apply { color = line })
    }

    /** Draws one page of 400 by 600 with [draw], opens it with dark pages and checks the color at each place. */
    private fun check(draw: (Canvas) -> Unit, vararg wanted: Triple<Int, Int, Int>, zoom: Boolean = false) {
        val context = instrumentation.targetContext
        val file = File(context.cacheDir, "dark.pdf")
        val pdf = PdfDocument()
        val page = pdf.startPage(PdfDocument.PageInfo.Builder(400, 600, 1).create())
        draw(page.canvas)
        pdf.finishPage(page)
        file.outputStream().use(pdf::writeTo)
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
        val activity = instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
        lateinit var view: PagesView
        instrumentation.runOnMainSync {
            view = PagesView(activity, doc, Pdfium.pageSizes(doc), 0f)
            activity.setContentView(view)
        }
        instrumentation.waitForIdleSync()
        fun draw(): Bitmap {
            lateinit var screen: Bitmap
            repeat(6) { // Each round draws one more piece.
                instrumentation.runOnMainSync {
                    screen = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
                }
                CountDownLatch(1).also { Pdfium.thread.execute(it::countDown) }.await()
            }
            return screen
        }
        draw() // The page is on the screen before you turn dark pages on.
        instrumentation.runOnMainSync {
            view.dark = true
            if (zoom) doubleTap(view)
        }
        while (zoom && view.zoom < 2.5) Thread.sleep(50)
        val screen = draw()
        val failed = wanted.mapNotNull { (x, y, color) ->
            val spot = Rect()
            instrumentation.runOnMainSync { spot.set(view.spot(0, x / 400f, y / 600f, x / 400f, y / 600f)) }
            val got = screen.getPixel(spot.left, spot.top)
            val far = listOf(Color::red, Color::green, Color::blue).maxOf { abs(it(got) - it(color)) }
            if (far > 6) "at $x, $y: ${Integer.toHexString(got)}, not ${Integer.toHexString(color)}" else null
        }
        instrumentation.runOnMainSync { view.close(); activity.finish() }
        assertTrue(failed.toString(), failed.isEmpty())
    }

    /** Zooms in on the lower edge of the photo. */
    private fun doubleTap(view: PagesView) {
        val at = view.spot(0, 0.5f, 215 / 600f, 0.5f, 215 / 600f)
        val start = SystemClock.uptimeMillis()
        for ((after, action) in listOf(0 to ACTION_DOWN, 20 to ACTION_UP, 100 to ACTION_DOWN, 120 to ACTION_UP)) {
            val down = start + if (after < 100) 0 else 100
            val event = MotionEvent.obtain(down, start + after, action, at.left.toFloat(), at.top.toFloat(), 0)
            view.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    @Test
    fun aPhotoKeepsItsColorsAndThePaperTurnsDark() = check(
        { it.drawBitmap(picture(sky, Color.RED), null, Rect(50, 100, 350, 300), null) },
        Triple(20, 200, dark), Triple(200, 120, sky), Triple(200, 200, Color.RED), Triple(200, 400, dark),
    )

    @Test
    fun aPhotoKeepsItsColorsWhenYouZoomIn() = check(
        { it.drawBitmap(picture(sky, Color.RED), null, Rect(50, 100, 350, 300), null) },
        Triple(200, 120, sky), Triple(200, 310, dark), zoom = true,
    )

    @Test
    fun aDrawingOnWhiteTurnsDark() = check(
        { it.drawBitmap(picture(Color.WHITE, Color.BLACK), null, Rect(50, 100, 350, 300), null) },
        Triple(200, 120, dark), Triple(200, 200, Color.rgb(230, 230, 230)),
    )

    @Test
    fun aScanOfAWholePageTurnsDark() = check(
        { it.drawBitmap(picture(Color.rgb(235, 232, 225), Color.BLACK), null, Rect(0, 0, 400, 600), null) },
        Triple(200, 120, Color.rgb(47, 44, 39)), Triple(200, 300, Color.rgb(230, 230, 230)),
    )

    @Test
    fun onlyThePartOfAPhotoThatYouSeeKeepsItsColors() = check(
        {
            it.save()
            it.clipRect(100, 100, 300, 200)
            it.drawBitmap(picture(sky, sky), null, Rect(50, 50, 350, 550), null)
            it.restore()
        },
        Triple(200, 150, sky), Triple(200, 90, dark), Triple(200, 400, dark), Triple(80, 150, dark),
    )

    @Test
    fun aPhotoInStripsIsOnePhoto() = check(
        {
            it.drawBitmap(picture(sky, sky), null, Rect(50, 100, 350, 200), null)
            it.drawBitmap(picture(Color.WHITE, Color.WHITE), null, Rect(50, 200, 350, 240), null) // A cloud.
            it.drawBitmap(picture(sky, sky), null, Rect(50, 240, 350, 300), null)
        },
        Triple(200, 150, sky), Triple(200, 220, Color.WHITE), Triple(200, 280, sky), Triple(200, 320, dark),
    )
}
