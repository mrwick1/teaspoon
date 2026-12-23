package dev.mrwick.scanner

import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Photo
import dev.mrwick.pdfium.WHOLE
import dev.mrwick.pdfium.blackAndWhite
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotoTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    private val file = File(folder, "photo")

    private fun Bitmap.at(x: Float, y: Float): String {
        val c = getPixel((x * (width - 1)).toInt(), (y * (height - 1)).toInt())
        val (r, g, b) = listOf(Color.red(c), Color.green(c), Color.blue(c))
        return if (r > g + 60 && r > b + 60) "red" else if (b > r + 60 && b > g + 60) "blue" else "other"
    }

    @Test
    fun makesThePaperFlat() {
        paperPhoto().saveTo(file)
        val page = Photo(file).flat(PAPER, 0)
        // The boxes are straight and in their corners: 1.6 to 16 percent across, 1.1 to 11 percent down.
        assertEquals(listOf("red", "red", "red", "other", "other"), listOf(page.at(.03f, .02f), page.at(.15f, .02f), page.at(.15f, .1f), page.at(.18f, .05f), page.at(.1f, .13f)))
        assertEquals(listOf("blue", "blue", "other"), listOf(page.at(.97f, .98f), page.at(.85f, .9f), page.at(.82f, .95f)))
        assertTrue("${page.width} x ${page.height}", page.height.toFloat() / page.width in 1.2f..1.6f)
        assertTrue(page.width * page.height <= 5_510_000)
    }

    @Test
    fun turnsThePageToTheRight() {
        paperPhoto().saveTo(file)
        val places = List(4) { turns ->
            val page = Photo(file).flat(PAPER, turns, most = 500_000)
            assertEquals(turns % 2 == 1, page.width > page.height)
            listOf(.05f to .05f, .95f to .05f, .95f to .95f, .05f to .95f).indexOfFirst { (x, y) -> page.at(x, y) == "red" }
        }
        assertEquals(listOf(0, 1, 2, 3), places)
    }

    @Test
    fun knowsHowYouHeldTheCamera() {
        // Where the red corner goes for each orientation: 0 is top left, then to the right around.
        for ((i, place) in listOf(0, 1, 2, 3, 0, 1, 2, 3).withIndex()) {
            val photo = Bitmap.createBitmap(1600, 800, Bitmap.Config.ARGB_8888)
            photo.eraseColor(Color.GRAY)
            for (x in 0 until 400) for (y in 0 until 200) photo.setPixel(x, y, Color.RED)
            photo.saveTo(file)
            ExifInterface(file.path).run { setAttribute(ExifInterface.TAG_ORIENTATION, "${i + 1}"); saveAttributes() }
            val page = Photo(file).flat(WHOLE, 0, most = 100_000)
            assertEquals("orientation ${i + 1}", i > 3, page.height > page.width)
            assertEquals("orientation ${i + 1}", place, listOf(.1f to .1f, .9f to .1f, .9f to .9f, .1f to .9f).indexOfFirst { (x, y) -> page.at(x, y) == "red" })
        }
    }

    @Test
    fun blackAndWhiteRemovesTheShadow() {
        paperPhoto().saveTo(file)
        val page = Photo(file).flat(PAPER, 0)
        blackAndWhite(page)
        var paper = 0
        var ink = 0
        for (i in 0 until 100) {
            // Between two lines of text, and over all lines of text.
            if (Color.red(page.getPixel(page.width * (15 + i / 2) / 100, page.height * 95 / 100)) > 245) paper++
            for (x in 0 until page.width step 3) if (Color.red(page.getPixel(x, page.height * (20 + i / 2) / 100)) < 60) { ink++; break }
        }
        assertTrue("$paper", paper > 97)
        assertTrue("$ink", ink > 50)
    }

    private fun find(photo: Bitmap): Findings {
        photo.saveTo(file)
        val small = Photo(file).flat(WHOLE, 0, most = 1_200_000)
        val colors = IntArray(small.width * small.height)
        small.getPixels(colors, 0, small.width, 0, 0, small.width, small.height)
        return look(small).also { Log.i("Teaspoon", "sharpness ${sharpness(IntArray(colors.size) { Color.green(colors[it]) }, small.width, small.height)} cut ${it.cut}") }
    }

    @Test
    fun saysThatAPhotoIsBlurry() {
        assertFalse(find(paperPhoto()).blurry)
        assertFalse(find(paperPhoto(blur = 2)).blurry)
        for (blur in listOf(4, 6, 8, 10, 14, 20, 40)) assertEquals("blur $blur", blur >= 8, find(paperPhoto(blur = blur)).blurry)
    }

    @Test
    fun saysWhereThePaperIsCutOff() {
        assertEquals(emptySet<Side>(), find(paperPhoto()).cut)
        assertEquals(setOf(Side.LEFT), find(paperPhoto(floatArrayOf(-.2f, .1f, .8f, .1f, .8f, .9f, -.2f, .9f))).cut)
        assertEquals(setOf(Side.RIGHT, Side.BOTTOM), find(paperPhoto(floatArrayOf(.2f, .1f, 1.2f, .1f, 1.2f, 1.2f, .2f, 1.2f))).cut)
        assertEquals(Side.entries.toSet(), find(paperPhoto(floatArrayOf(-.1f, -.1f, 1.1f, -.1f, 1.1f, 1.1f, -.1f, 1.1f))).cut)
    }

    @Test
    fun aCornerCannotCrossTheOthers() {
        assertTrue(isPaper(WHOLE) && isPaper(PAPER))
        assertFalse(isPaper(floatArrayOf(.9f, .9f, 1f, 0f, 1f, 1f, 0f, 1f)))
        assertFalse(isPaper(floatArrayOf(1f, 0f, 0f, 0f, 1f, 1f, 0f, 1f)))
    }
}
