package dev.mrwick.photosize

import android.app.Activity
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PrivacyTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private lateinit var screen: Activity

    private fun find(text: String): List<AccessibilityNodeInfo> =
        phone.uiAutomation.rootInActiveWindow?.findAccessibilityNodeInfosByText(text).orEmpty()

    private fun waitFor(what: String, until: () -> Boolean) {
        val end = System.currentTimeMillis() + 10_000
        while (!until()) {
            check(System.currentTimeMillis() < end) { "Waited too long: $what" }
            Thread.sleep(50)
        }
    }

    @After
    fun close() {
        if (::screen.isInitialized) phone.runOnMainSync { screen.finish() }
    }

    @Test
    fun theLinkOpensTheShortPolicyAndCloseHidesIt() {
        val intent = Intent(phone.targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        screen = phone.startActivitySync(intent)
        waitFor("the link") { find("Privacy").isNotEmpty() }
        val link = find("Privacy").single()
        assertTrue(link.className.toString().endsWith("Button"))
        assertTrue(link.performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("the card") { find("This app collects nothing. It has no internet permission").isNotEmpty() }
        assertTrue(find("Read all").isNotEmpty())
        assertTrue(find("Close").single().performAction(AccessibilityNodeInfo.ACTION_CLICK))
        waitFor("the card to go") { find("This app collects nothing").isEmpty() }
    }
}
