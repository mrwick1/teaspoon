package dev.mrwick.scanner

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val WIDTH = 950 // With the height this is about 1.2 million dots, as the app gets them.

@RunWith(AndroidJUnit4::class)
class CornersTest {
    private fun find(what: String, photo: Bitmap): FloatArray? {
        val start = SystemClock.elapsedRealtime()
        val found = findCorners(photo)
        Log.i("Corners", "$what: ${SystemClock.elapsedRealtime() - start} ms, ${found?.joinToString { "%.3f".format(it) }}")
        photo.recycle()
        return found
    }

    private fun error(found: FloatArray, expected: FloatArray) = found.indices.maxOf { abs(found[it] - expected[it]) }

    private fun near(what: String, found: FloatArray?, expected: FloatArray, most: Float) {
        assertNotNull("$what: not found", found)
        Log.i("Corners", "$what: error ${error(found!!, expected)}")
        assertTrue("$what: error ${error(found, expected)}", error(found, expected) < most)
    }

    /** The corners of the paper turned by [degrees] to the right, in the middle of a photo. */
    private fun tilted(degrees: Double): FloatArray {
        val height = WIDTH * 4 / 3
        val w = WIDTH * 0.62
        val h = w * 1.414
        return FloatArray(8) {
            val x = (if (it / 2 % 3 == 0) -w else w) / 2
            val y = (if (it / 2 < 2) -h else h) / 2
            if (it % 2 == 0) ((WIDTH / 2 + x * cos(Math.toRadians(degrees)) - y * sin(Math.toRadians(degrees))) / WIDTH).toFloat()
            else ((height / 2 + x * sin(Math.toRadians(degrees)) + y * cos(Math.toRadians(degrees))) / height).toFloat()
        }
    }

    @Test
    fun findsThePaper() = near("paper", find("paper", paperPhoto(width = WIDTH)), PAPER, 0.015f)

    @Test
    fun findsATurnedPaper() = near("turned", tilted(15.0).let { find("turned", paperPhoto(it, width = WIDTH)) }, tilted(15.0), 0.02f)

    @Test
    fun findsAPaperOnItsSide() {
        val side = floatArrayOf(.08f, .22f, .93f, .2f, .92f, .72f, .09f, .75f)
        // The top of the page is at the right, so the page is turned.
        val page = floatArrayOf(side[2], side[3], side[4], side[5], side[6], side[7], side[0], side[1])
        near("side", find("side", paperPhoto(page, width = WIDTH)), side, 0.02f)
    }

    @Test
    fun findsASmallPaper() {
        val small = floatArrayOf(.25f, .22f, .78f, .24f, .77f, .76f, .24f, .74f)
        near("small", find("small", paperPhoto(small, width = WIDTH)), small, 0.02f)
    }

    @Test
    fun neverGivesAWrongShapeOnALightTable() {
        val found = find("light table", paperPhoto(width = WIDTH, softShadow = true, table = { c, _, _ -> c.drawColor(Color.rgb(200, 196, 188)) }))
        if (found != null) near("light table", found, PAPER, 0.02f)
    }

    @Test
    fun neverGivesAWrongShapeOnAWoodenTable() {
        for (tilt in listOf(0f, 30f, 90f)) {
            val found = find("wood $tilt", paperPhoto(width = WIDTH, table = boards(tilt)))
            if (found != null) near("wood $tilt", found, PAPER, 0.02f)
        }
    }

    /** Forms often have a frame or a big table. It has stronger edges than the paper. */
    @Test
    fun takesThePaperAndNotAFrameOnIt() {
        for ((name, table) in listOf("dark" to 0xFF5C4636.toInt(), "light" to 0xFFC8C4BC.toInt())) for (edge in listOf(40f, 90f, 160f)) {
            val page = paper()
            Canvas(page).drawRect(edge, edge, page.width - edge, page.height - edge, Paint().apply { style = Paint.Style.STROKE; strokeWidth = 8f; color = Color.BLACK })
            val found = find("frame $name $edge", paperPhoto(width = WIDTH, page = page, softShadow = true, table = { c, _, _ -> c.drawColor(table) }))
            if (found != null) near("frame $name $edge", found, PAPER, 0.02f)
        }
    }

    /** Here the edge of the paper is not in the photo. The frame would cut away what is outside it. */
    @Test
    fun findsNothingInAFrameOnAPageThatFillsThePhoto() {
        val height = WIDTH * 4 / 3
        for (inside in listOf(Color.TRANSPARENT, Color.rgb(150, 140, 90))) {
            val page = Bitmap.createScaledBitmap(paper(), WIDTH, height, true)
            val box = RectF(150f, 200f, WIDTH - 100f, height - 250f)
            Canvas(page).drawRect(box, Paint().apply { color = inside })
            Canvas(page).drawRect(box, Paint().apply { style = Paint.Style.STROKE; strokeWidth = 6f })
            assertNull(find("only a frame", page))
        }
    }

    @Test
    fun findsNothingWithoutPaper() {
        val height = WIDTH * 4 / 3
        val plain = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(92, 70, 54)) }
        assertNull(find("plain", plain))
        val random = Random(2)
        val noise = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888)
        noise.setPixels(IntArray(WIDTH * height) { Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256)) }, 0, WIDTH, 0, 0, WIDTH, height)
        assertNull(find("noise", noise))
        val text = paper().let { Bitmap.createScaledBitmap(it, WIDTH, height, true).also { _ -> it.recycle() } }
        assertNull(find("text", text))
    }

    @Test
    fun neverCutsIntoAPaperThatGoesOutOfThePhoto() {
        val out = floatArrayOf(.2f, .12f, .83f, .17f, .9f, .88f, -.12f, .92f)
        val found = find("out", paperPhoto(out, width = WIDTH)) ?: return
        // The three corners in the photo must lie in the shape, or at most 0.02 outside it.
        for (corner in 0..2) {
            for (side in 0..3) {
                val ax = found[side * 2]
                val ay = found[side * 2 + 1]
                val bx = found[(side + 1) % 4 * 2] - ax
                val by = found[(side + 1) % 4 * 2 + 1] - ay
                val inside = (bx * (out[corner * 2 + 1] - ay) - by * (out[corner * 2] - ax)) / hypot(bx, by)
                assertTrue("corner $corner side $side: $inside", inside > -0.02f)
            }
        }
    }
}
