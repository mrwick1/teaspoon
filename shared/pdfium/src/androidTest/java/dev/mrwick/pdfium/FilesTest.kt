package dev.mrwick.pdfium

import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.ParcelFileDescriptor.AutoCloseOutputStream
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class FilesTest {
    private val cache: File = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir
    private val bytes = ByteArray(300_000) { (it * 31 % 251).toByte() }

    private fun file(name: String, content: ByteArray) = ParcelFileDescriptor.open(
        File(cache, name).apply { writeBytes(content) }, ParcelFileDescriptor.MODE_READ_ONLY
    )

    @Test
    fun copiesAOneWayStreamAndLeavesNoFile() {
        val (read, write) = ParcelFileDescriptor.createPipe()
        thread { AutoCloseOutputStream(write).use { it.write(bytes) } }
        val copy = seekable(read, cache)
        fingerprint(copy)
        assertArrayEquals(bytes, AutoCloseInputStream(copy).use { it.readBytes() })
        assertEquals(emptyList<File>(), cache.listFiles()!!.filter { it.name.startsWith("open") })
    }

    @Test
    fun fingerprintFollowsTheContentNotTheName() {
        val changed = bytes.copyOf().also { it[it.size - 1]++ }
        assertEquals(fingerprint(file("a", bytes)), fingerprint(file("b", bytes)))
        assertNotEquals(fingerprint(file("a", bytes)), fingerprint(file("c", changed)))
        fingerprint(file("empty", ByteArray(0)))
    }
}
