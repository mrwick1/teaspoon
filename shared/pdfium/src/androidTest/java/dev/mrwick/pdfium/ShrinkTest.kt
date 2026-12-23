package dev.mrwick.pdfium

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.FutureTask
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

private const val SIDE = 600

@RunWith(AndroidJUnit4::class)
class ShrinkTest {
    private val folder = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    private val full = File(folder, "full.pdf")
    private val small = File(folder, "small.pdf")

    private fun <T> engine(work: () -> T): T = FutureTask(work).also(Pdfium.thread::execute).get()

    /** A picture object: its entries, then its data. */
    private class Stream(val entries: String, val data: ByteArray)

    /** Red to blue with some noise, so that no filter makes it small. */
    private fun photo(quality: Int = 95): Stream {
        val bitmap = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        val paint = Paint().apply { shader = LinearGradient(0f, 0f, SIDE.toFloat(), 0f, Color.RED, Color.BLUE, Shader.TileMode.CLAMP) }
        Canvas(bitmap).drawPaint(paint)
        val random = Random(1)
        repeat(40_000) { bitmap.setPixel(random.nextInt(SIDE), random.nextInt(SIDE), Color.rgb(random.nextInt(256), 128, 128)) }
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return Stream("${size()}/ColorSpace/DeviceRGB/BitsPerComponent 8/Filter/DCTDecode", out.toByteArray())
    }

    private fun size(side: Int = SIDE) = "/Type/XObject/Subtype/Image/Width $side/Height $side"

    private val noise = Random(2).let { random -> IntArray(SIDE * SIDE) { random.nextInt(30) } }

    /** PDFium packs a smooth picture so well that there is nothing to gain. */
    private fun noise(x: Int, y: Int) = noise[y * SIDE + x]

    /** Dots with no filter. [dot] gives the bytes at a place. */
    private fun dots(entries: String, bytes: Int, dot: (Int, Int, Int) -> Int) =
        Stream(size() + entries, ByteArray(SIDE * SIDE * bytes) { dot(it / bytes % SIDE, it / bytes / SIDE, it % bytes).toByte() })

    /**
     * Writes [full]: one page of 200 by 200 points for each content. The pictures are P0, P1 and so on. The first page
     * also has a word, a box to fill in, and a bookmark.
     */
    private fun write(pictures: List<Stream>, vararg contents: String, more: String = "") {
        val file = ByteArrayOutputStream()
        fun put(text: String) = file.write(text.toByteArray(Charsets.ISO_8859_1))
        val names = pictures.indices.joinToString("") { "/P$it ${100 + it} 0 R" }
        put("%PDF-1.7\n1 0 obj <</Type/Catalog/Pages 2 0 R/Outlines 3 0 R/AcroForm<</Fields[6 0 R]/DA(/F 0 Tf)/DR<</Font<</F 5 0 R>>>>>>>> endobj\n")
        put("2 0 obj <</Type/Pages/MediaBox[0 0 200 200]/Count ${contents.size}/Kids[${contents.indices.joinToString(" ") { "${10 + it * 2} 0 R" }}]")
        put("/Resources<</Font<</F 5 0 R>>/XObject<<$names/Group 7 0 R>>>>>> endobj\n")
        put("3 0 obj <</Type/Outlines/First 4 0 R/Last 4 0 R/Count 1>> endobj\n")
        put("4 0 obj <</Title(Chapter \\) >> one)/Parent 3 0 R/Dest[10 0 R/Fit]>> endobj\n")
        put("5 0 obj <</Type/Font/Subtype/Type1/BaseFont/Helvetica>> endobj\n")
        put("6 0 obj <</Type/Annot/Subtype/Widget/FT/Tx/T(name)/V(Mint)/Rect[10 170 90 190]/DA(/F 12 Tf)/P 10 0 R>> endobj\n")
        val group = "0.5 0 0 0.5 0 0 cm /P0 Do"
        put("7 0 obj <</Type/XObject/Subtype/Form/BBox[0 0 200 200]/Resources<</XObject<<$names>>>>/Length ${group.length}>> stream\n$group\nendstream endobj\n")
        contents.forEachIndexed { i, content ->
            val all = if (i == 0) "$content BT /F 20 Tf 100 175 Td (teapot) Tj ET" else content
            put("${10 + i * 2} 0 obj <</Type/Page/Parent 2 0 R/Contents ${11 + i * 2} 0 R${if (i == 0) "/Annots[6 0 R]" else ""}>> endobj\n")
            put("${11 + i * 2} 0 obj <</Length ${all.length}>> stream\n$all\nendstream endobj\n")
        }
        pictures.forEachIndexed { i, it ->
            put("${100 + i} 0 obj <<${it.entries}/Length ${it.data.size}>> stream\n")
            file.write(it.data)
            put("\nendstream endobj\n")
        }
        put("$more\ntrailer <</Root 1 0 R>>\n")
        val raw = File(folder, "raw.pdf")
        raw.writeBytes(file.toByteArray())
        val count = contents.size
        use(raw) { doc ->
            ParcelFileDescriptor.open(full, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use {
                assertTrue(Pdfium.save(it.fd, 0, longArrayOf(doc), IntArray(count), IntArray(count) { it }, IntArray(count)))
            }
        }
    }

    private fun <T> use(file: File, work: (Long) -> T): T = engine {
        val doc = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd())
        assertFalse(Pdfium.isError(doc))
        try {
            work(doc)
        } finally {
            Pdfium.close(doc)
        }
    }

    private fun draw(file: File, page: Int) = use(file) { doc ->
        Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888).also {
            it.eraseColor(Color.WHITE)
            assertTrue(Pdfium.render(doc, page, it, 0, 0, 200, 200))
        }
    }

    /** The widths of the pictures on a page, in dots. */
    private fun widths(file: File, page: Int = 0) = use(file) { Pdfium.pictures(it, page, 0).asList().chunked(7).map { it[1].toInt() } }

    private fun shrink(dpi: Int = 150, memory: Long = 100_000_000) = shrink(full, small, dpi, 75, memory)

    private fun assertLooksTheSame(page: Int = 0) {
        val (old, new) = draw(full, page) to draw(small, page)
        var sum = 0L
        for (y in 0 until 200) for (x in 0 until 200) {
            val (a, b) = old.getPixel(x, y) to new.getPixel(x, y)
            sum += abs(Color.red(a) - Color.red(b)) + abs(Color.green(a) - Color.green(b)) + abs(Color.blue(a) - Color.blue(b))
        }
        val average = sum / 120_000.0
        assertTrue("The page looks different: $average", average < 6)
    }

    @Test
    fun makesAPhotoSmallerAndKeepsTheRest() {
        write(listOf(photo()), "144 0 0 144 20 20 cm /P0 Do 1 0 0 1 0 0 cm")
        val steps = ArrayList<Pair<Int, Int>>()
        assertTrue(shrink(full, small, 150, 75, 100_000_000) { done, all -> steps += done to all })
        assertEquals(listOf(0 to 1), steps)
        assertEquals(listOf(300), widths(small)) // 2 inches.
        assertTrue(small.length() < full.length() / 2)
        assertLooksTheSame()
        assertTrue("Chapter" in small.readText(Charsets.ISO_8859_1))
        use(small) { doc ->
            assertTrue(Pdfium.find(doc, 0, "teapot")!!.isNotEmpty())
            assertEquals("Mint", Pdfium.fields(doc, 0).single().value)
        }
    }

    @Test
    fun theLargestUseDecides() {
        // Page 1 has it at 36 points, page 2 in a group at half of 288, page 3 turned at 72.
        write(listOf(photo()), "36 0 0 36 0 0 cm /P0 Do", "288 0 0 288 0 0 cm /Group Do", "0 72 -72 0 100 0 cm /P0 Do")
        assertTrue(shrink())
        assertEquals(listOf(listOf(300), listOf(300), listOf(300)), List(3) { widths(small, it) })
        repeat(3) { assertLooksTheSame(it) }
    }

    @Test
    fun allKindsOfColorsLookTheSame() {
        val palette = "<" + (0..255).joinToString("") { "%02x%02x%02x".format(255 - it, it, 40) } + ">"
        val kinds = listOf(
            dots("/ColorSpace/DeviceGray/BitsPerComponent 8", 1) { x, y, _ -> x / 3 + noise(x, y) },
            dots("/ColorSpace/DeviceGray/BitsPerComponent 8/Decode[1 0]", 1) { x, y, _ -> y / 3 + noise(x, y) },
            dots("/ColorSpace/DeviceRGB/BitsPerComponent 8", 3) { x, y, c -> if (c == 0) 200 else y / 3 + noise(x, y) },
            dots("/ColorSpace/DeviceCMYK/BitsPerComponent 8", 4) { x, y, c -> if (c == 1) x / 3 + noise(x, y) else 20 * c },
            dots("/ColorSpace[/Indexed/DeviceRGB 255 $palette]/BitsPerComponent 8", 1) { x, y, _ -> (x + y) / 6 + noise(x, y) },
            dots("/ColorSpace[/CalRGB<</WhitePoint[0.95 1 1.09]>>]/BitsPerComponent 8", 3) { x, y, c -> x / (3 + c) + noise(x, y) },
        )
        write(kinds, *Array(kinds.size) { "144 0 0 144 20 20 cm /P$it Do" })
        assertTrue(shrink())
        for (page in kinds.indices) {
            assertEquals("$page", listOf(300), widths(small, page))
            assertLooksTheSame(page)
        }
    }

    @Test
    fun clearPartsStayClear() {
        val photo = photo()
        val clear = dots("/ColorSpace/DeviceGray/BitsPerComponent 8", 1) { x, _, _ -> if (x < 300) 0 else 255 }
        write(listOf(Stream("${photo.entries}/SMask 101 0 R", photo.data), clear), "0 1 0 rg 0 0 200 200 re f 144 0 0 144 20 20 cm /P0 Do")
        assertTrue(shrink())
        assertEquals(listOf(300), widths(small))
        assertEquals(Color.GREEN, draw(small, 0).getPixel(50, 100))
        assertLooksTheSame()
    }

    @Test
    fun leavesPicturesThatWouldBreak() {
        val photo = photo()
        val pictures = listOf(
            Stream("${photo.entries}/Mask[0 9 0 9 0 9]", photo.data), // One color is clear.
            Stream("${size()}/ColorSpace/DeviceGray/BitsPerComponent 1", Random(3).nextBytes(SIDE * SIDE / 8)),
            Stream("${size()}/ImageMask true/BitsPerComponent 1", Random(4).nextBytes(SIDE * SIDE / 8)),
            dots("/ColorSpace/DeviceGray/BitsPerComponent 8/SMask 104 0 R", 1) { x, y, _ -> x / 3 + noise(x, y) },
            dots("/ColorSpace/DeviceGray/BitsPerComponent 8/Matte[0]", 1) { x, y, _ -> x / 4 + noise(x, y) },
            // The same bytes with other colors.
            dots("/ColorSpace/DeviceGray/BitsPerComponent 8", 1) { x, y, _ -> y / 4 + noise(x, y) },
            dots("/ColorSpace/DeviceGray/BitsPerComponent 8/Decode[1 0]", 1) { x, y, _ -> y / 4 + noise(x, y) },
        )
        write(pictures, *Array(pictures.size) { "144 0 0 144 20 20 cm /P$it Do" })
        use(full) { doc -> for (page in pictures.indices) assertTrue(Pdfium.pictures(doc, page, 10_000).isNotEmpty()) }
        assertFalse(shrink())
    }

    @Test
    fun changesNothingWithoutAGain() {
        write(listOf(photo(quality = 40)), "300 0 0 300 0 0 cm /P0 Do")
        assertFalse(shrink())
        write(listOf(photo()), "144 0 0 144 0 0 cm /P0 Do")
        assertFalse(shrink(memory = 1_000_000)) // Too little for this picture.
        write(emptyList(), "0 0 9 9 re f")
        assertFalse(shrink())
    }

    @Test
    fun thinLinesStayEven() {
        // Lines of 1 dot, 5 dots apart. A scaler that skips dots loses some of them.
        write(listOf(dots("/ColorSpace/DeviceGray/BitsPerComponent 8", 1) { x, y, _ -> if (x % 5 == 0) 0 else 255 - noise(x, y) }), "144 0 0 144 0 0 cm /P0 Do")
        assertTrue(shrink())
        val picture = Bitmap.createBitmap(300, 300, Bitmap.Config.ARGB_8888)
        use(full) { assertTrue(Pdfium.picture(it, 0, 0, picture)) }
        val row = List(300) { Color.red(picture.getPixel(it, 100)) }
        assertEquals(192.4, row.average(), 2.0) // The noise takes 14.5 from the white.
        assertTrue(row.chunked(5).all { it.sum() in 917..1007 })
    }
}
