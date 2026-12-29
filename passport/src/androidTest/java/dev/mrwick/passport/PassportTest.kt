package dev.mrwick.passport

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.photos.Photo
import java.io.File
import java.util.Random
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PassportTest {
    private val app = InstrumentationRegistry.getInstrumentation().targetContext
    private val sizes = app.sizes()
    private val file = File(app.cacheDir, "test.jpg")

    /** A simple head on a wall of 1200 by 1600 dots. The hair starts at 400 and the chin is at 1000. */
    private fun person(wall: Int = Color.rgb(225, 225, 225)): Bitmap {
        val photo = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)
        photo.eraseColor(wall)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        fun oval(color: Int, left: Float, top: Float, right: Float, bottom: Float) = Canvas(photo).drawOval(RectF(left, top, right, bottom), paint.apply { this.color = color })
        oval(Color.rgb(40, 60, 120), 250f, 1080f, 950f, 2200f)
        oval(Color.rgb(200, 150, 120), 510f, 850f, 690f, 1200f)
        oval(Color.rgb(50, 35, 30), 375f, 400f, 825f, 900f)
        oval(Color.rgb(215, 165, 135), 400f, 480f, 800f, 1000f)
        for (x in listOf(510f, 690f)) {
            oval(Color.rgb(70, 45, 35), x - 55, 655f, x + 55, 680f)
            oval(Color.WHITE, x - 42, 700f, x + 42, 745f)
            oval(Color.rgb(40, 25, 20), x - 22, 700f, x + 22, 745f)
        }
        oval(Color.rgb(170, 115, 95), 570f, 800f, 630f, 830f)
        oval(Color.rgb(150, 60, 60), 530f, 875f, 670f, 910f)
        return photo
    }

    private fun save(photo: Bitmap) = file.also { it.outputStream().use { out -> photo.compress(Bitmap.CompressFormat.JPEG, 95, out) } }

    @Test
    fun theHeadHasTheHeightThatEachOfficeWants() {
        val photo = person()
        val face = findFace(photo)
        assertNotNull(face)
        assertEquals(400f, face!!.crown * 1600, 15f)
        for (size in sizes.filter { it.head != null }) { // A signature has no head.
            val crop = Crop(1200f, 1600f, size)
            crop.place(Face(face.middle, face.eyes, 400 / 1600f, 1000 / 1600f))
            assertTrue(size.name, 600 / crop.height in size.head!!)
            assertEquals(size.name, size.width.toFloat() / size.height, crop.width / crop.height, 0.001f)
        }
        assertNull(findFace(Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)))
    }

    @Test
    fun eachFileHasTheRightDotsAndBytes() {
        // Noise needs many bytes, and an empty wall needs few.
        val noise = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)
        val random = Random(1)
        noise.setPixels(IntArray(1200 * 1600) { random.nextInt() or (255 shl 24) }, 0, 1200, 0, 0, 1200, 1600)
        val wall = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        for (from in listOf(person(), wall)) for (size in sizes) {
            val photo = Photo(save(from))
            val made = cut(photo, Crop(1200f, 1600f, size).corners, size)
            val to = File(app.cacheDir, "made.jpg")
            assertTrue(writeJpeg(made, to, size.dotsPerInch, size.most, size.least))
            assertTrue("${size.name}: ${to.length()}", to.length() in size.least..size.most)
            val opened = BitmapFactory.decodeFile(to.path)
            assertEquals(size.width, opened.width)
            assertEquals(size.height, opened.height)
            val bytes = to.readBytes()
            assertEquals(size.dotsPerInch, (bytes[14].toInt() and 255) * 256 + (bytes[15].toInt() and 255))
        }
        assertFalse(writeJpeg(noise, File(app.cacheDir, "made.jpg"), 300, most = 5_000))
    }

    @Test
    fun aSignatureHasTheDotsAndBytesOfTheExam() {
        val size = sizes[4]
        val paper = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 12f }
        val scribble = android.graphics.Path().apply {
            moveTo(100f, 800f)
            for (i in 1..10) cubicTo(100f + i * 100f - 60f, 650f, 100f + i * 100f - 30f, 950f, 100f + i * 100f, 800f)
        }
        Canvas(paper).drawPath(scribble, ink)
        val made = cut(Photo(save(paper)), Crop(1200f, 1600f, size).corners, size)
        val to = File(app.cacheDir, "signature.jpg")
        assertTrue(writeJpeg(made, to, size.dotsPerInch, size.most, size.least))
        assertTrue("${to.length()}", to.length() in 10_240L..20_000L)
        val opened = BitmapFactory.decodeFile(to.path)
        assertEquals(140, opened.width)
        assertEquals(60, opened.height)
    }

    @Test
    fun theSizeOnPaperIsRight() {
        val india = sizes[0]
        assertEquals(45f, india.high, 0.01f)
        assertEquals(457, india.dotsPerInch) // 630 dots on 35 mm.
        assertEquals(300, sizes[1].dotsPerInch) // 600 dots on 2 inches.
        for (size in sizes.filter { it.wide > 0 }) for (paper in Paper.values()) {
            val sheet = Sheet(size, paper)
            assertTrue(sheet.places.size >= 2)
            for ((i, place) in sheet.places.withIndex()) {
                assertEquals(size.wide, place.width(), 0.01f)
                assertEquals(size.high, place.height(), 0.05f)
                assertTrue(place.left >= 3.9f && place.top >= 3.9f && place.right <= sheet.wide - 3.9f && place.bottom <= sheet.high - 3.9f)
                assertTrue(sheet.places.drop(i + 1).none { RectF.intersects(it, place) })
            }
        }
        assertEquals(8, Sheet(india, Paper.PHOTO).places.size)
        val page = draw(Sheet(india, Paper.PHOTO), person())
        assertEquals(1800, page.width)
        assertEquals(1200, page.height)
    }

    @Test
    fun theFrameNeverLeavesThePhoto() {
        val crop = Crop(1200f, 1600f, sizes[1])
        repeat(50) {
            crop.zoom(if (it % 3 == 0) 1.4f else 0.8f, 0.9f, 0.1f)
            crop.move(300f * (it % 5 - 2), 500f * (it % 3 - 1))
            assertTrue(crop.left >= 0 && crop.top >= 0 && crop.left + crop.width <= 1200.5f && crop.top + crop.height <= 1600.5f)
        }
        assertFalse(crop.place(Face(0.5f, 0.1f, 0f, 0.3f))) // The hair touches the edge of the photo.
        crop.set(100f, 100f, 400f)
        crop.zoom(0.5f, 0.25f, 0.75f)
        assertTrue(abs(crop.left + crop.width * 0.25f - 200f) < 0.1f) // The place below the fingers stays there.
        assertTrue(abs(crop.top + crop.height * 0.75f - 400f) < 0.1f)
    }

    @Test
    fun aBadWallGivesAHint() {
        fun wall(photo: Bitmap) = wallOf(photo, Crop(1200f, 1600f, sizes[2]).apply { place(Face(0.5f, 0.45f, 0.25f, 0.625f)) })
        assertEquals(Wall.GOOD, wall(person()))
        assertEquals(Wall.DARK, wall(person(Color.rgb(90, 90, 90))))
        assertEquals(Wall.COLORED, wall(person(Color.rgb(130, 180, 230))))
        val shadow = person()
        Canvas(shadow).drawRect(700f, 0f, 1200f, 1600f, Paint().apply { color = 0x88000000.toInt() })
        assertEquals(Wall.UNEVEN, wall(shadow))
    }
}
