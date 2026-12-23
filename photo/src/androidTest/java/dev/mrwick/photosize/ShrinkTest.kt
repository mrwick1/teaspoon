package dev.mrwick.photosize

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.ExifInterface
import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.Random
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val DATE = "2024:05:01 14:32:10"

/** A picture with large and small parts, so that it is about as hard to shrink as a real photo. The top left part is red. */
fun picture(width: Int, height: Int): Bitmap {
    val random = Random(1)
    val picture = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(picture)
    canvas.drawColor(Color.GRAY)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    repeat(6000) {
        paint.color = Color.rgb(random.nextInt(256), random.nextInt(256), random.nextInt(256))
        canvas.drawCircle(random.nextFloat() * width, random.nextFloat() * height, random.nextFloat() * width / 60, paint)
    }
    paint.color = Color.RED
    canvas.drawRect(0f, 0f, width / 4f, height / 4f, paint)
    return picture
}

fun Bitmap.saveTo(file: File, type: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG, quality: Int = 95): File {
    file.outputStream().use { compress(type, quality, it) }
    recycle()
    return file
}

@RunWith(AndroidJUnit4::class)
class ShrinkTest {
    private val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    private val from = File(cache, "from")
    private val to = File(cache, "to")

    private fun tag(photo: File, vararg tags: Pair<String, String>) = ExifInterface(photo.path).run {
        tags.forEach { (tag, value) -> setAttribute(tag, value) }
        saveAttributes()
    }

    private fun isRed(color: Int) = Color.red(color) > 200 && Color.green(color) < 60 && Color.blue(color) < 60

    @Test
    fun aPhotoIsJustSmallerThanEachSize() {
        picture(4000, 3000).saveTo(from)
        for (limit in listOf(5_000L, 20_000, 50_000, 200_000, 1_000_000)) {
            assertTrue("$limit", shrink(from, to, limit))
            assertTrue("$limit gave ${to.length()}", to.length() < limit)
            if (limit >= 20_000) assertTrue("$limit gave only ${to.length()}", to.length() > limit * 0.75)
            val small = BitmapFactory.decodeFile(to.path)
            assertEquals(4 / 3f, small.width.toFloat() / small.height, 0.03f)
        }
    }

    @Test
    fun theDateStaysAndThePlaceGoes() {
        picture(2000, 1500).saveTo(from)
        val place = arrayOf(ExifInterface.TAG_GPS_LATITUDE to "10/1,1/1,1/1", ExifInterface.TAG_GPS_LATITUDE_REF to "N", "Model" to "Phone")
        tag(from, "DateTimeOriginal" to DATE, "DateTime" to DATE, *place)
        // First a photo that must shrink, then one that is small enough already.
        for (limit in listOf(100_000L, 10_000_000)) {
            assertTrue(shrink(from, to, limit))
            val exif = ExifInterface(to.path)
            assertEquals(DATE, exif.getAttribute("DateTimeOriginal"))
            assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
            assertNull(exif.getAttribute("Model"))
        }
    }

    @Test
    fun aHeicPhotoIsUprightAndKeepsItsDate() {
        assumeTrue(Build.VERSION.SDK_INT >= 28) // Older phones cannot read it.
        from.outputStream().use { InstrumentationRegistry.getInstrumentation().context.assets.open("turned.heic").copyTo(it) }
        assertTrue(shrink(from, to, 50_000))
        val exif = ExifInterface(to.path)
        assertEquals("2024:05:01 10:11:12", exif.getAttribute("DateTimeOriginal"))
        assertNull(exif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        val small = BitmapFactory.decodeFile(to.path)
        assertTrue(small.height > small.width && isRed(small.getPixel(small.width * 3 / 4, small.height / 4)))
    }

    @Test
    fun aPhotoThatIsSmallEnoughKeepsItsPicture() {
        picture(1000, 700).saveTo(from, quality = 80)
        tag(from, "Orientation" to "6")
        assertTrue(shrink(from, to, 5_000_000))
        assertTrue(to.length() <= from.length())
        assertTrue(BitmapFactory.decodeFile(from.path).sameAs(BitmapFactory.decodeFile(to.path)))
        assertEquals("6", ExifInterface(to.path).getAttribute("Orientation"))
    }

    @Test
    fun aTurnedPhotoIsUpright() {
        picture(2000, 1500).saveTo(from)
        tag(from, "Orientation" to "6") // A quarter turn to the right: the red part goes to the top right.
        assertTrue(shrink(from, to, 50_000))
        val small = BitmapFactory.decodeFile(to.path)
        assertTrue(small.height > small.width)
        assertTrue(isRed(small.getPixel(small.width * 9 / 10, small.height / 10)))
        assertEquals(1, ExifInterface(to.path).getAttributeInt("Orientation", 1).coerceAtLeast(1))
    }

    @Test
    fun aScreenshotBecomesAJpegOnWhite() {
        val clear = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)
        Canvas(clear).drawText("Hello", 400f, 1200f, Paint().apply { textSize = 90f })
        clear.saveTo(from, Bitmap.CompressFormat.PNG)
        assertTrue(shrink(from, to, 200_000))
        val small = BitmapFactory.decodeFile(to.path)
        assertEquals(1080 to 2400, small.width to small.height) // It fits, so it keeps all its dots.
        assertTrue(abs(Color.green(small.getPixel(5, 5)) - 255) < 3)
        assertEquals(listOf(0xFF, 0xD8), to.readBytes().take(2).map { it.toInt() and 255 })
    }

    @Test
    fun tooSmallASizeSaysSo() {
        picture(3000, 3000).saveTo(from)
        assertFalse(shrink(from, to, 1_600))
    }

    @Test
    fun aFileThatIsNoPhotoThrows() {
        from.writeText("not a photo")
        assertTrue(runCatching { shrink(from, to, 50_000) }.isFailure)
    }

    @Test
    fun aNumberFromThePhotoPickerIsNotAName() {
        assertEquals("IMG_12.jpg", jpegName("IMG_12.HEIC", DATE))
        assertEquals("Photo 2024-05-01 14.32.10.jpg", jpegName("1000000033.jpg", DATE))
        assertEquals("Photo.jpg", jpegName("33.png", null))
    }
}
