package dev.mrwick.magnifier

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import android.os.ParcelFileDescriptor
import android.view.KeyEvent
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.FutureTask
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Uses the camera of the emulator. */
@RunWith(AndroidJUnit4::class)
class MagnifierTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val app = phone.targetContext
    private lateinit var screen: Activity

    private fun <T> main(action: () -> T): T = FutureTask(action).also(phone::runOnMainSync).get()
    private fun picture() = screen.findViewById<PictureView>(R.id.picture)
    private fun live() = screen.findViewById<TextureView>(R.id.live)
    private fun press(id: Int) = main { screen.findViewById<View>(id).performClick() }
    private fun bar() = main { screen.findViewById<SeekBar>(R.id.zoom).progress }

    private fun waitFor(what: String, until: () -> Boolean) {
        val end = System.currentTimeMillis() + 15_000
        while (!main(until)) {
            check(System.currentTimeMillis() < end) { "Waited too long: $what" }
            Thread.sleep(50)
        }
    }

    /** The camera shows something, not one flat color. */
    private fun waitForCamera() = waitFor("the camera") {
        val small = live().getBitmap(20, 20)
        small != null && (0 until 400).map { small.getPixel(it % 20, it / 20) }.toSet().size > 5
    }

    @Before
    fun open() {
        // UiAutomation can grant it only from Android 9.
        ParcelFileDescriptor.AutoCloseInputStream(phone.uiAutomation.executeShellCommand("pm grant ${app.packageName} android.permission.CAMERA")).use { it.readBytes() }
        assertEquals(PERMISSION_GRANTED, app.checkSelfPermission(android.Manifest.permission.CAMERA))
        app.getSharedPreferences("settings", 0).edit().clear().commit()
        start()
    }

    private fun start() {
        screen = phone.startActivitySync(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForCamera()
    }

    @After
    fun close() {
        if (::screen.isInitialized) main { screen.finish() }
    }

    private fun freeze() {
        press(R.id.freeze)
        waitFor("the photo") { picture().photo != null }
    }

    /** The picture on the screen, without the privacy button. */
    private fun seen(): Bitmap {
        phone.waitForIdleSync()
        Thread.sleep(500)
        val at = IntArray(2)
        main { picture().getLocationOnScreen(at) }
        val whole = phone.uiAutomation.takeScreenshot().copy(Bitmap.Config.ARGB_8888, false)
        val top = (80 * app.resources.displayMetrics.density).toInt()
        return Bitmap.createScaledBitmap(Bitmap.createBitmap(whole, at[0], at[1] + top, picture().width, picture().height - top), 40, 40, true)
    }

    private fun difference(one: Bitmap, two: Bitmap): Double {
        fun light(color: Int) = (Color.red(color) + Color.green(color) + Color.blue(color)) / 3
        return (0 until 1600).map { Math.abs(light(one.getPixel(it % 40, it / 40)) - light(two.getPixel(it % 40, it / 40))) }.average()
    }

    private fun turned(picture: Bitmap) = Bitmap.createBitmap(picture, 0, 0, 40, 40, android.graphics.Matrix().apply { setRotate(180f) }, true)

    private fun frozenLooksLikeLive() {
        assumeTrue(Build.VERSION.SDK_INT >= 29) // The camera of the old emulator shows a pattern that moves all the time.
        val before = seen()
        freeze()
        val after = seen()
        val same = difference(before, after)
        val upsideDown = difference(before, turned(after))
        assertTrue("$same against $upsideDown", same < 25 && same < upsideDown * 0.7)
    }

    @Test
    fun theFrozenPictureIsWhatYouSaw() = frozenLooksLikeLive()

    @Test
    fun theFrozenPictureIsWhatYouSawOnItsSide() {
        for (side in listOf(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE)) {
            main { screen.requestedOrientation = side }
            waitFor("the turn") { picture().display.rotation == if (side == ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE) 1 else 3 }
            Thread.sleep(1500)
            frozenLooksLikeLive()
            press(R.id.freeze)
            waitForCamera()
        }
    }

    @Test
    fun youCanFreezeAgainAndAgain() {
        repeat(5) {
            freeze()
            press(R.id.freeze)
            assertNull(main { picture().photo })
            waitFor("the camera again") { screen.findViewById<View>(R.id.freeze).isEnabled }
            Thread.sleep(1500)
        }
        freeze()
        main { @Suppress("DEPRECATION") screen.onBackPressed() }
        assertNull(main { picture().photo })
        assertFalse(main { screen.isFinishing })
    }

    @Test
    fun freezeBeforeTheCameraIsReadyDoesNotBreakTheButton() {
        freeze()
        press(R.id.freeze)
        press(R.id.freeze) // The camera has no time to open.
        waitFor("the button") { screen.findViewById<View>(R.id.freeze).isEnabled }
        if (main { picture().photo } == null) {
            Thread.sleep(2000)
            freeze()
        }
        assertNotNull(main { picture().photo })
    }

    @Test
    fun theZoomStaysInItsLimitsAndIsRemembered() {
        repeat(20) { press(R.id.closer) }
        assertEquals(100, bar())
        repeat(30) { press(R.id.farther) }
        assertEquals(0, bar())
        press(R.id.closer)
        val left = bar()
        assertTrue(left > 0)
        main { screen.findViewById<LinearLayout>(R.id.colors).getChildAt(2).performClick() }
        main { screen.finish() }
        phone.waitForIdleSync()
        waitFor("the end") { screen.isDestroyed }
        start()
        assertEquals(left, bar())
        assertTrue(main { screen.findViewById<LinearLayout>(R.id.colors).getChildAt(2).isSelected })
    }

    @Test
    fun theVolumeButtonsZoom() {
        val start = bar()
        assertTrue(start in 1..99) // There is room to zoom both ways.
        phone.sendKeyDownUpSync(KeyEvent.KEYCODE_VOLUME_UP)
        phone.waitForIdleSync()
        assertTrue(bar() > start)
        phone.sendKeyDownUpSync(KeyEvent.KEYCODE_VOLUME_DOWN)
        phone.waitForIdleSync()
        assertEquals(start, bar())
    }

    @Test
    fun aScreenReaderCanMoveTheFrozenPicture() {
        repeat(5) { press(R.id.closer) }
        freeze()
        val before = seen()
        assertTrue(main { picture().performAccessibilityAction(R.id.look_right, null) })
        assertTrue(difference(before, seen()) > 1)
        repeat(50) { main { picture().performAccessibilityAction(R.id.look_right, null) } }
        val end = seen()
        main { picture().performAccessibilityAction(R.id.look_right, null) }
        assertTrue(difference(end, seen()) < 1) // The photo still fills the screen.
    }

    @Test
    fun theCameraComesBackAfterAnotherApp() {
        phone.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME)
        Thread.sleep(1500)
        app.startActivity(Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        Thread.sleep(1500)
        waitForCamera()
        freeze()
    }

    @Test
    fun theColorsTurnPrintIntoInk() {
        val ink = Color.rgb(50, 50, 55)
        val paper = Color.rgb(205, 200, 190)
        for (colors in Colors.values()) {
            val page = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888).apply { setPixels(intArrayOf(ink, paper), 0, 2, 0, 0, 2, 1) }
            val made = Bitmap.createBitmap(2, 1, Bitmap.Config.ARGB_8888)
            Canvas(made).drawBitmap(page, 0f, 0f, colors.paint)
            val normal = colors == Colors.NORMAL
            assertEquals(if (normal) ink else colors.ink, made.getPixel(0, 0))
            assertEquals(if (normal) paper else colors.paper, made.getPixel(1, 0))
        }
    }

    @Test
    fun theButtonSaysWhatItDoes() {
        val button = main { screen.findViewById<Button>(R.id.freeze) }
        assertEquals(app.getString(R.string.freeze), button.text)
        freeze()
        assertEquals(app.getString(R.string.unfreeze), button.text)
        assertFalse(main { screen.findViewById<View>(R.id.light).isEnabled })
    }
}
