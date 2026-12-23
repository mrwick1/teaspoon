package dev.mrwick.pdf

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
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
}
