package dev.mrwick.documents

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mrwick.files.Recents
import dev.mrwick.ui.R as Ui
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Types in a document the way a keyboard does, and keeps the changes. */
@RunWith(AndroidJUnit4::class)
class EditTest {
    private val phone = InstrumentationRegistry.getInstrumentation()
    private val context: Context = phone.targetContext
    private val open = ArrayList<Activity>()

    @Before
    fun clear() {
        Recents(context).clear()
        File(context.filesDir, "drafts").deleteRecursively()
        File(context.filesDir, "backups").deleteRecursively()
    }

    @After
    fun finish() = open.forEach { phone.runOnMainSync(it::finish) }

    private fun file(vararg paragraphs: String) = File(context.cacheDir, "test.docx").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
            fun part(name: String, text: String) { zip.putNextEntry(ZipEntry(name)); zip.write(text.toByteArray()) }
            part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>""")
            part("_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>""")
            part("word/document.xml", """<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>${paragraphs.joinToString("") { "<w:p><w:r><w:t>$it</w:t></w:r></w:p>" }}<w:sectPr/></w:body></w:document>""")
        }
    }

    private fun waitFor(what: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000
        while (!check()) {
            assertTrue(what, SystemClock.uptimeMillis() < end)
            SystemClock.sleep(50)
        }
    }

    private fun <T> main(get: () -> T): T {
        var value: T? = null
        phone.runOnMainSync { value = get() }
        @Suppress("UNCHECKED_CAST")
        return value as T
    }

    private fun start(uri: Uri): Activity {
        val monitor = phone.addMonitor(MainActivity::class.java.name, null, false)
        context.startActivity(context.documentScreen(uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        val screen = phone.waitForMonitorWithTimeout(monitor, 10_000)!!
        phone.removeMonitor(monitor)
        open += screen
        return screen
    }

    private fun edit(vararg paragraphs: String): Activity {
        val screen = start(Uri.fromFile(file(*paragraphs)))
        waitFor("reader") { main { screen.findViewById<View>(R.id.edit)?.isLaidOut == true } }
        click(screen, R.id.edit)
        waitFor("cursor") { main { fields(screen).any(View::hasFocus) } }
        return screen
    }

    private fun click(screen: Activity, id: Int) = phone.runOnMainSync { screen.findViewById<View>(id).performClick() }

    private fun fields(screen: Activity): List<EditText> {
        val all = ArrayList<EditText>()
        fun look(view: View) { if (view is EditText && view.id != Ui.id.query) all.add(view) else if (view is ViewGroup) for (i in 0 until view.childCount) look(view.getChildAt(i)) }
        look(screen.findViewById(R.id.place))
        return all.sortedBy { it.top }
    }

    private fun texts(screen: Activity): List<String> {
        phone.waitForIdleSync()
        return main { fields(screen).map { it.text.toString() } }
    }

    /** Does [act] with the field that has the cursor, over the same way as a keyboard. */
    private fun keyboard(screen: Activity, act: android.view.inputmethod.InputConnection.() -> Unit) {
        phone.runOnMainSync { fields(screen).first(View::hasFocus).onCreateInputConnection(EditorInfo())!!.act() }
        phone.waitForIdleSync()
    }

    private fun caret(screen: Activity, paragraph: Int, at: Int) = phone.runOnMainSync { fields(screen)[paragraph].run { requestFocus(); setSelection(at) } }

    @Test
    fun enterAndBackspaceCutAndJoin() {
        val screen = edit("One two", "Three")
        caret(screen, 0, 3)
        keyboard(screen) { commitText("\n", 1) }
        assertEquals(listOf("One", " two", "Three"), texts(screen))
        keyboard(screen) { commitText("New", 1) } // The cursor went along.
        assertEquals(listOf("One", "New two", "Three"), texts(screen))
        caret(screen, 1, 0)
        keyboard(screen) { deleteSurroundingText(1, 0) }
        assertEquals(listOf("OneNew two", "Three"), texts(screen))
        repeat(3) { click(screen, R.id.undo) }
        assertEquals(listOf("One two", "Three"), texts(screen))
        repeat(3) { click(screen, R.id.redo) }
        assertEquals(listOf("OneNew two", "Three"), texts(screen))
    }

    /** Many keyboards write the whole word again with each letter. */
    @Test
    fun composedWordsKeepTheirLook() {
        val screen = edit("Start")
        caret(screen, 0, 5)
        click(screen, R.id.bold)
        keyboard(screen) {
            for (word in listOf(" w", " wo", " wor", " word")) setComposingText(word, 1)
            finishComposingText()
        }
        assertEquals(listOf("Start word"), texts(screen))
        val doc = main { screen.findViewById<ViewGroup>(R.id.place).getChildAt(0) as DocView }
        assertTrue(main { doc.editor()!!.has("b") })
        caret(screen, 0, 2)
        assertFalse(main { doc.editor()!!.has("b") })
    }

    @Test
    fun hardwareKeysWork() {
        val screen = edit("One", "Two")
        caret(screen, 1, 0)
        phone.sendKeyDownUpSync(KeyEvent.KEYCODE_DEL)
        assertEquals(listOf("OneTwo"), texts(screen))
        phone.sendKeyDownUpSync(KeyEvent.KEYCODE_ENTER)
        assertEquals(listOf("One", "Two"), texts(screen))
    }

    /** After each save, you can go back to the version before it, and to the first one. */
    @Test
    fun keepsTheOriginal() {
        val file = file("One")
        val uri = Uri.fromFile(file)
        val screen = start(uri)
        val store = Store(screen)
        val recents = Recents(context)
        fun text(of: File) = Docx(of).run { try { body().pars.map { String(it.bytes, it.from, it.to - it.from).replace(Regex("<[^>]*>"), "") }.toList() } finally { close() } }
        fun save(text: String) {
            val open = store.open(uri, store.draft(uri), recents)
            val par = open.body.pars.first()
            val para = Para.read(par.bytes, par.from, par.to, open.body.w).also { it.change(0, it.text.length, text) }
            open.body.edit(listOf(par), listOf(open.body.new(para, par.box)))
            assertEquals(Store.Saved.YES, store.save(open, open.body.copy(), recents))
            open.docx.close()
        }
        save("Two")
        assertEquals(listOf("One"), text(store.backup(uri)!!))
        assertEquals(null, store.original(uri)) // The same as the version before.
        save("Three")
        save("Four")
        assertEquals(listOf("Three"), text(store.backup(uri)!!))
        assertEquals(listOf("One"), text(store.original(uri)!!))

        val open = store.open(uri, null, recents)
        store.goBack(open, store.original(uri)!!)
        open.docx.close()
        val old = store.open(uri, store.draft(uri), recents)
        assertEquals(Store.Saved.YES, store.save(old, old.body.copy(), recents))
        old.docx.close()
        assertEquals(listOf("One"), text(file))
        assertEquals(listOf("Four"), text(store.backup(uri)!!)) // Going back loses nothing.
        store.forget(uri)
        assertEquals(0, File(context.filesDir, "backups").list()!!.size)
    }

    /** The app goes away while you type, and the changes come back. */
    @Test
    fun changesComeBack() {
        val uri = Uri.fromFile(file("Hello"))
        var screen = start(uri)
        waitFor("reader") { main { screen.findViewById<View>(R.id.edit)?.isLaidOut == true } }
        click(screen, R.id.edit)
        waitFor("cursor") { main { fields(screen).any(View::hasFocus) } }
        caret(screen, 0, 5)
        keyboard(screen) { commitText(" there", 1) }
        phone.runOnMainSync(screen::finish) // onPause keeps the changes.
        waitFor("draft") { Store(screen).drafts().any { it.text.exists() } }
        phone.waitForIdleSync()
        screen = start(uri)
        val ask = phone.uiAutomation
        waitFor("question") { ask.rootInActiveWindow?.findAccessibilityNodeInfosByText(context.getString(R.string.draft_yes)).orEmpty().any { it.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) } }
        waitFor("changes") { main { screen.findViewById<View>(R.id.place) != null && fields(screen).isNotEmpty() } }
        assertEquals(listOf("Hello there"), texts(screen))
    }
}
