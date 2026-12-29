package dev.mrwick.passport

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.files.Recents
import dev.mrwick.files.needsFolder
import dev.mrwick.ui.R as Ui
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
class SaveTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val app = phone.targetContext
    private lateinit var screen: Activity

    private fun <T> main(action: () -> T): T = FutureTask(action).also(phone::runOnMainSync).get()
    private fun button(id: Int) = screen.findViewById<Button>(id)
    private fun message() = main { screen.findViewById<TextView>(R.id.message).text.toString() }

    private fun waitFor(what: String, until: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!main(until)) {
            check(System.currentTimeMillis() < end) { "Waited too long: $what" }
            Thread.sleep(50)
        }
    }

    private fun open(place: Int) {
        val wall = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(230, 230, 230)) }
        File(app.filesDir, "photo").outputStream().use { wall.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        screen = phone.startActivitySync(Intent(app, FrameActivity::class.java).putExtra("place", place).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitFor("the photo") { button(R.id.save).isEnabled }
    }

    @After
    fun clean() {
        if (::screen.isInitialized) main { screen.finish() }
        val list = Recents(app)
        if (!needsFolder) list.all().forEach { app.contentResolver.delete(it.uri, null, null) }
        list.clear()
    }

    @Test
    fun withoutAFaceTheAppTellsWhatToDo() {
        open(0)
        assertTrue(message().contains(app.getString(R.string.no_face)))
    }

    @Test
    fun saveMakesAPhotoAndAChangeAsksToSaveAgain() {
        assumeFalse(needsFolder) // There you choose a folder in another app.
        open(0)
        main { button(R.id.save).performClick() }
        waitFor("the save") { button(R.id.save).text == app.getString(Ui.string.done) }
        val saved = Recents(app).all().single()
        val made = app.contentResolver.openInputStream(saved.uri)!!.use { BitmapFactory.decodeStream(it) }
        assertEquals(630, made.width)
        assertEquals(810, made.height)
        assertTrue(saved.size <= 250_000)
        assertTrue(message().contains("Pictures/Teaspoon"))
        assertEquals(View.VISIBLE, main { button(R.id.share).visibility })

        main { screen.findViewById<View>(R.id.sheet).performClick() } // The question about the paper opens, and nothing breaks.
        phone.waitForIdleSync()
        assertTrue(File(app.filesDir, "photo").exists())
        main { screen.finish() }
        waitFor("the photo to go") { !File(app.filesDir, "photo").exists() }
    }

    @Test
    fun anExamPhotoHasNoPrintSheet() {
        open(3)
        assertFalse(main { button(R.id.sheet).visibility == View.VISIBLE })
    }

    @Test
    fun aSignatureHasNoHeadMessageAndNoPrintSheet() {
        open(4)
        val text = message()
        assertEquals(app.getString(R.string.signature_fit), text)
        for (head in listOf(R.string.no_face, R.string.check, R.string.head_good, R.string.wall_dark, R.string.wall_uneven, R.string.wall_colored))
            assertFalse(text.contains(app.getString(head)))
        assertEquals(app.getString(R.string.save_signature), main { button(R.id.save).text.toString() })
        assertFalse(main { button(R.id.sheet).visibility == View.VISIBLE })
    }
}
