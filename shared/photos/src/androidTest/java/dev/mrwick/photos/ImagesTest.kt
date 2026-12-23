package dev.mrwick.photos

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Pdfium
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.abs
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.runner.RunWith
import org.junit.Test

@RunWith(AndroidJUnit4::class)
class ImagesTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val image = File(phone.targetContext.cacheDir, "image")
    private val pdf = File(phone.targetContext.cacheDir, "image.pdf")

    /** Red, green, blue and black, from the top left corner around to the bottom left. */
    private fun corners(width: Int, height: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val w = width / 2f
        val h = height / 2f
        for ((color, x, y) in listOf(Triple(Color.RED, 0f, 0f), Triple(Color.GREEN, w, 0f), Triple(Color.BLUE, w, h), Triple(Color.BLACK, 0f, h))) {
            canvas.drawRect(x, y, x + w, y + h, Paint().apply { this.color = color })
        }
        return bitmap
    }

    private fun save(bitmap: Bitmap, format: Bitmap.CompressFormat) = image.outputStream().use { bitmap.compress(format, 95, it) }

    /** What a camera writes: its name and how you held it. By hand, because Android 8 cannot add it to our JPEG. */
    private fun addExif(turn: Int) {
        val exif = ByteBuffer.allocate(57).putShort(0xFFE1.toShort()).putShort(55).put("Exif".toByteArray()).putShort(0)
            .put("MM".toByteArray()).putShort(42).putInt(8).putShort(2)
            .putShort(0x110).putShort(2).putInt(9).putInt(38)
            .putShort(0x112).putShort(3).putInt(1).putShort(turn.toShort()).putShort(0)
            .putInt(0).put("MyCamera".toByteArray()).put(0)
        val jpeg = image.readBytes()
        image.writeBytes(jpeg.copyOf(2) + exif.array() + jpeg.copyOfRange(2, jpeg.size))
    }

    /** The size of the page, and the page as a picture that is 200 wide. */
    private fun page(): Pair<FloatArray, Bitmap> {
        imageToPdf(pdf) { image.inputStream() }
        val doc = Pdfium.open(ParcelFileDescriptor.open(pdf, ParcelFileDescriptor.MODE_READ_ONLY).detachFd())
        assertFalse(Pdfium.isError(doc))
        val size = Pdfium.pageSizes(doc)
        val picture = Bitmap.createBitmap(200, (200 * size[1] / size[0]).toInt(), Bitmap.Config.ARGB_8888)
        assertTrue(Pdfium.render(doc, 0, picture, 0, 0, picture.width, picture.height))
        Pdfium.close(doc)
        return size to picture
    }

    private fun near(a: Int, b: Int) = listOf(16, 8, 0).all { abs((a shr it and 255) - (b shr it and 255)) < 40 }

    private fun corner(picture: Bitmap, right: Boolean, bottom: Boolean): String {
        val color = picture.getPixel(if (right) picture.width * 3 / 4 else picture.width / 4, if (bottom) picture.height * 3 / 4 else picture.height / 4)
        return listOf("R" to Color.RED, "G" to Color.GREEN, "B" to Color.BLUE, "K" to Color.BLACK).first { near(it.second, color) }.first
    }

    private fun around(picture: Bitmap) = corner(picture, false, false) + corner(picture, true, false) + corner(picture, true, true) + corner(picture, false, true)

    @Test
    fun turnsAPhotoTheWayYouHeldTheCamera() {
        val expected = listOf("RGBK", "GRKB", "BKRG", "KBGR", "RKBG", "KRGB", "BGRK", "GBKR")
        for ((i, order) in expected.withIndex()) {
            save(corners(1600, 800), Bitmap.CompressFormat.JPEG) // Android 8 cannot read a photo of less than 5 KB.
            assertTrue(image.length() > 5_000)
            addExif(i + 1)
            val (size, picture) = page()
            assertEquals("orientation ${i + 1}", order, around(picture))
            assertEquals("orientation ${i + 1}", i < 4, size[0] > size[1])
        }
    }

    @Test
    fun turnsTheOtherTypesToo() {
        // Older phones cannot read these types, or cannot read how you held the camera.
        for ((name, since) in listOf("turned.heic" to 28, "turned.webp" to 30)) {
            if (Build.VERSION.SDK_INT < since) continue
            image.outputStream().use { phone.context.assets.open(name).copyTo(it) }
            assertEquals("$name as a page", "KRGB", around(page().second))
            val photo = Photo(image)
            assertEquals(name, 320 to 640, photo.width to photo.height)
            assertEquals("$name as a photo", "KRGB", around(photo.flat(WHOLE, 0)))
        }
    }

    @Test
    fun aPhotoStaysAsSharpButLosesItsPlaceAndItsVideo() {
        save(corners(400, 200), Bitmap.CompressFormat.JPEG)
        val before = cleanJpeg(image.readBytes())!!.data
        addExif(1)
        image.appendBytes("A video".toByteArray())
        assertTrue("MyCamera" in image.readText(Charsets.ISO_8859_1))
        page()
        val text = pdf.readText(Charsets.ISO_8859_1)
        assertFalse("MyCamera" in text || "Exif" in text || "A video" in text)
        assertArrayEquals(before, cleanJpeg(image.readBytes())!!.data)
        assertTrue(before.toString(Charsets.ISO_8859_1) in text)
    }

    @Test
    fun aScreenshotKeepsEachPixel() {
        val bitmap = corners(200, 400)
        for (x in 0 until 200) bitmap.setPixel(x, 7, Color.rgb(x, 255 - x, x * 7 % 256))
        save(bitmap, Bitmap.CompressFormat.PNG)
        val (size, picture) = page()
        assertEquals(421f, size[0], 0.5f)
        assertTrue(bitmap.sameAs(picture))
    }

    @Test
    fun aTransparentImageGetsAWhitePage() {
        save(Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888), Bitmap.CompressFormat.PNG)
        assertEquals(Color.WHITE, page().second.getPixel(100, 100))
    }

    @Test
    fun opensTheOtherKindsOfJpeg() {
        for ((name, color) in listOf("gray.jpg" to Color.rgb(153, 153, 153), "cmyk.jpg" to Color.RED)) {
            image.outputStream().use { phone.context.assets.open(name).copyTo(it) }
            val found = page().second.getPixel(100, 50)
            assertTrue("$name ${Integer.toHexString(found)}", near(color, found))
        }
        image.outputStream().use { phone.context.assets.open("progressive.jpg").copyTo(it) }
        val picture = page().second
        assertTrue(near(Color.RED, picture.getPixel(100, 1)) && near(Color.BLUE, picture.getPixel(100, 98)))
    }

    @Test
    fun aVeryBigPhotoGetsSmaller() {
        save(corners(6000, 4000), Bitmap.CompressFormat.JPEG)
        assertEquals("RGBK", around(page().second))
        assertTrue("/Width 3000/Height 2000" in pdf.readText(Charsets.ISO_8859_1))
    }

    @Test
    fun aLongScreenshotKeepsTheWidthOfThePaper() {
        save(corners(100, 1000), Bitmap.CompressFormat.PNG)
        assertArrayEquals(floatArrayOf(595f, 5950f), page().first, 1f)
    }

    @Test
    fun refusesAFileThatIsNotAnImage() {
        image.writeText("hello")
        assertTrue(runCatching { imageToPdf(pdf) { image.inputStream() } }.isFailure)
        save(corners(400, 200), Bitmap.CompressFormat.JPEG)
        val bytes = image.readBytes()
        assertEquals(null, cleanJpeg(bytes.copyOf(bytes.size / 2)))
    }
}
