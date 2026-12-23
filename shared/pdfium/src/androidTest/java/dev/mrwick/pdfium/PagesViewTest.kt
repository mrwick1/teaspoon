package dev.mrwick.pdfium

import android.view.accessibility.AccessibilityNodeInfo.AccessibilityAction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.ui.R as Ui
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PagesViewTest {
    @Test
    fun keepsThePlaceOnOpenAndOnRotation() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val sizes = FloatArray(200) { if (it % 2 == 0) 600f else 800f } // 100 pages
            val view = PagesView(instrumentation.targetContext, 0, sizes, 41.5f)
            view.layout(0, 0, 1080, 2000)
            assertEquals(41.5f, view.position, 0.01f)
            view.layout(0, 0, 2000, 1080)
            assertEquals(41.5f, view.position, 0.01f)
            view.layout(0, 0, 1080, 2000)
            assertEquals(41.5f, view.position, 0.01f)
        }
    }

    @Test
    fun aPageThatFitsOnlyWithoutTheBarScrolls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val bar = instrumentation.targetContext.resources.getDimension(Ui.dimen.bar)
            val view = PagesView(instrumentation.targetContext, 0, floatArrayOf(1000f, 2000f - bar / 2), 0f)
            view.layout(0, 0, 1000, 2000)
            val actions = view.createAccessibilityNodeInfo().actionList
            assertTrue(AccessibilityAction.ACTION_SCROLL_FORWARD in actions) // The top is below the bar.
            assertFalse(AccessibilityAction.ACTION_SCROLL_BACKWARD in actions)
        }
    }
}
