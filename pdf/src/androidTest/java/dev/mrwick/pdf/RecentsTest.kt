package dev.mrwick.pdf

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RecentsTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val recents = Recents(context, copyLimit = 250)

    /** Adds 100 bytes that came from an app that gives no lasting access. */
    private fun add(key: String, size: Int = 100) {
        val file = File(context.cacheDir, "source").apply { writeBytes(ByteArray(size) { key[0].code.toByte() }) }
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
            recents.add(key, "$key.pdf", Uri.parse("content://nobody/$key"), 3, it)
        }
    }

    private fun keys() = recents.all().map { it.key }

    @Before
    @After
    fun clear() = recents.clear()

    @Test
    fun keepsTheNewestCopiesWithinTheLimit() {
        add("a")
        add("b")
        add("a")
        assertEquals(listOf("a", "b"), keys())
        add("c")
        assertEquals(listOf("c", "a"), keys())
        add("d", size = 300) // Too big for a copy.
        assertEquals(listOf("c", "a"), keys())
        val copy = Uri.parse("content://dev.mrwick.pdf.copies/a/a.pdf")
        assertArrayEquals(ByteArray(100) { 'a'.code.toByte() }, context.contentResolver.openInputStream(copy)!!.use { it.readBytes() })
    }

    @Test
    fun removeForgetsOneFileOnly() {
        add("a")
        add("b")
        recents.setPosition("a", 1.5f)
        recents.setPosition("b", 2.5f)
        recents.remove(recents.all().first { it.key == "a" }.uri)
        assertEquals(listOf("b"), keys())
        assertEquals(0f, recents.position("a"), 0f)
        assertEquals(2.5f, recents.position("b"), 0f)
        assertEquals(listOf("b.pdf"), File(context.cacheDir, "recent").list()!!.toList())
    }

    @Test
    fun clearLeavesNothing() {
        add("a")
        recents.setPosition("a", 1.5f)
        recents.clear()
        assertEquals(emptyList<String>(), keys())
        assertEquals(0f, recents.position("a"), 0f)
        assertFalse(File(context.cacheDir, "recent").exists())
    }

    @Test
    fun forgetsAnEntryWhenAndroidEmptiesTheCache() {
        add("a")
        File(context.cacheDir, "recent").deleteRecursively()
        assertEquals(emptyList<String>(), keys())
    }
}
