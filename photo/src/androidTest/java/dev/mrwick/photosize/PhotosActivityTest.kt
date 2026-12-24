package dev.mrwick.photosize

import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.view.View
import android.widget.Button
import android.widget.GridView
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.files.Recents
import dev.mrwick.files.clipOf
import dev.mrwick.files.needsFolder
import dev.mrwick.files.savePhoto
import java.io.File
import java.util.concurrent.FutureTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PhotosActivityTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val app = phone.targetContext
    private lateinit var screen: PhotosActivity

    private fun <T> main(action: () -> T): T = FutureTask(action).also(phone::runOnMainSync).get()

    private fun open(vararg files: File) {
        val intent = Intent(app, PhotosActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        intent.clipData = clipOf(files.map(Uri::fromFile))
        screen = phone.startActivitySync(intent) as PhotosActivity
    }

    private val save get() = screen.findViewById<Button>(R.id.save)
    private val message get() = main { screen.findViewById<TextView>(R.id.message).text.toString() }
    private fun size(place: Int) = main { screen.findViewById<GridView>(R.id.grid).getChildAt(place).findViewById<TextView>(R.id.size).text.toString() }

    private fun tap(text: String) = main {
        val found = ArrayList<View>()
        screen.window.decorView.findViewsWithText(found, text, View.FIND_VIEWS_WITH_TEXT)
        found.first { it is Button }.performClick()
    }

    private fun waitFor(what: String, until: () -> Boolean) {
        val end = System.currentTimeMillis() + 30_000
        while (!main(until)) {
            check(System.currentTimeMillis() < end) { "Waited too long: $what. The screen says: $message" }
            Thread.sleep(50)
        }
        phone.waitForIdleSync()
    }

    private fun photo(name: String) = picture(2000, 1500).saveTo(File(app.cacheDir, name))

    @After
    fun close() = main {
        if (::screen.isInitialized) screen.finish()
        Recents(app).clear()
    }

    @Test
    fun aBrokenFileDoesNotStopTheOthers() {
        val broken = File(app.cacheDir, "broken.jpg").apply { writeText("no photo") }
        open(photo("one.jpg"), broken, photo("two.jpg"))
        assertFalse(main { save.isEnabled })
        tap("50 KB")
        tap("100 KB") // You change your mind. Only the last size counts.
        waitFor("the photos") { save.isEnabled }
        assertEquals("Can't open 1 photo. It may be damaged. The other 2 photos are ready to save.", message)
        assertEquals("Can't open", size(1))
        for (place in listOf(0, 2)) assertTrue(size(place), size(place).substringAfter("→ ").removeSuffix(" KB").toInt() in 75..99)
    }

    @Test
    fun savesInPicturesAndShowsItInTheList() {
        assumeFalse(needsFolder) // There you choose a folder in another app.
        open(photo("mine.jpg"))
        tap("200 KB")
        waitFor("the photo") { save.isEnabled }
        assertEquals("Ready to save. The new photo is smaller than 200 KB.", message)
        val grid = screen.findViewById<GridView>(R.id.grid)
        assertFalse(main { grid.adapter.isEnabled(0) })
        main { save.performClick() }
        waitFor("the save") { save.text == "Done" }
        assertFalse(main { screen.findViewById<View>(R.id.choices_1).isShown || screen.findViewById<View>(R.id.choices_2).isShown })
        assertTrue(main { screen.findViewById<View>(R.id.share).isShown })
        waitFor("the place") { screen.findViewById<TextView>(R.id.message).text.contains("Pictures/Teaspoon") }
        val item = Recents(app).all().single()
        assertEquals("content", item.uri.scheme)
        assertTrue(item.name, item.name.startsWith("mine") && item.name.endsWith(".jpg"))
        assertTrue(Recents(app).preview(item.key).exists())
        assertEquals(item.size, app.contentResolver.openInputStream(item.uri)!!.use { it.readBytes().size.toLong() })
        assertTrue(item.size in 150_000..199_999)
        // A tap on the photo opens the new one, and Done closes the screen.
        val viewer = phone.addMonitor(IntentFilter(Intent.ACTION_VIEW, "image/jpeg").apply { addDataScheme("content") }, null, true)
        assertTrue(main { grid.adapter.isEnabled(0) && grid.performItemClick(grid.getChildAt(0), 0, 0) })
        waitFor("the photo app") { viewer.hits == 1 }
        main { save.performClick() }
        assertTrue(main { screen.isFinishing })
        assertEquals(1, app.contentResolver.delete(item.uri, null, null))
    }

    /** Without a date, each photo that comes from Android's photo picker has the same name. */
    @Test
    fun savesManyPhotosWithTheSameName() {
        assumeFalse(needsFolder) // There you choose a folder in another app.
        val photo = photo("same.jpg")
        open(photo)
        val saved = ArrayList<Uri>()
        try {
            repeat(MOST_PHOTOS) { saved += screen.savePhoto(photo, "same.jpg") }
            assertEquals(MOST_PHOTOS, saved.map { nameOf(it) }.toSet().size)
        } finally {
            saved.forEach { app.contentResolver.delete(it, null, null) }
        }
    }

    private fun nameOf(uri: Uri) = app.contentResolver.query(uri, arrayOf("_display_name"), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }
}
