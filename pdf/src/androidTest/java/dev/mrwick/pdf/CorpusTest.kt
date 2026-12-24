package dev.mrwick.pdf

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_CREATE
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.ParcelFileDescriptor.MODE_READ_WRITE
import android.os.ParcelFileDescriptor.MODE_TRUNCATE
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.pdfium.Pdfium
import java.io.File
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.system.measureTimeMillis
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Opens, draws, searches and saves every PDF in a folder on the phone, to find crashes and slow files.
 * It runs only if you name the folder: `am instrument -e corpus /data/local/tmp/corpus ...`. The log tag
 * is "corpus". A crash ends the run. The last line of the log names the file. `-e skip 120` starts later.
 */
@RunWith(AndroidJUnit4::class)
class CorpusTest {
    @Test
    fun survivesEveryFile() {
        val arguments = InstrumentationRegistry.getArguments()
        val folder = arguments.getString("corpus")
        assumeTrue(folder != null)
        val out = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "unlocked.pdf")
        val files = File(folder!!, "list.txt").readLines()
        for (i in (arguments.getString("skip") ?: "0").toInt() until files.size) {
            Log.i("corpus", "$i\tstart\t${files[i]}")
            Log.i("corpus", "$i\tdone\t${files[i]}\t${check(File(folder, files[i]), out)}")
        }
    }

    private fun check(file: File, out: File): String {
        var doc = 0L
        val open = measureTimeMillis { doc = Pdfium.open(ParcelFileDescriptor.open(file, MODE_READ_ONLY).detachFd()) }
        if (Pdfium.isError(doc)) return "error $doc"
        val sizes = Pdfium.pageSizes(doc)
        val pages = sizes.size / 2
        var slowest = 0L
        var failed = 0
        var blank = 0
        var photos = 0
        var photoTime = 0L
        for (page in 0 until min(pages, 5)) {
            val ratio = (sizes[page * 2 + 1] / sizes[page * 2]).let { if (it.isFinite() && it > 0) it else 1.4f }
            val height = min(1080.0 * ratio, 7400.0).roundToInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(1080, height, Bitmap.Config.ARGB_8888)
            slowest = maxOf(slowest, measureTimeMillis { if (!Pdfium.render(doc, page, bitmap, 0, 0, 1080, height)) failed++ })
            val pixels = IntArray(1080 * height).also { bitmap.getPixels(it, 0, 1080, 0, 0, 1080, height) }
            if (pixels.all { it == pixels[0] }) blank++
            photoTime = maxOf(photoTime, measureTimeMillis { photos += photos(Pdfium.pictureBoxes(doc, page), bitmap).size })
            bitmap.recycle()
        }
        val find = measureTimeMillis { for (page in 0 until min(pages, 5)) Pdfium.find(doc, page, "the") }
        val text = measureTimeMillis { for (page in 0 until min(pages, 5)) paragraphs(Pdfium.text(doc, page)) }
        val saved = ParcelFileDescriptor.open(out, MODE_CREATE or MODE_TRUNCATE or MODE_READ_WRITE).use { Pdfium.saveUnlocked(doc, it.fd) }
        Pdfium.close(doc)
        return "ok pages=$pages open=$open draw=$slowest find=$find text=$text photos=$photos photoTime=$photoTime failed=$failed blank=$blank saved=$saved"
    }
}
