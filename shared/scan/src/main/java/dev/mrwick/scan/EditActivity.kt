package dev.mrwick.scan

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import dev.mrwick.photos.Photo
import dev.mrwick.photos.WHOLE
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.placeParts
import dev.mrwick.ui.setScreen

/** One page: the photo with a handle on each corner of the paper. Each change is saved at once. */
class EditActivity : Activity() {
    private val draft by lazy { Draft.of(this) }
    private lateinit var page: ScanPage
    private lateinit var crop: CropView
    private var warnings = listOf<String>()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page = draft.page(intent.getIntExtra("page", 0)) ?: return finish()
        setScreen(layoutInflater.inflate(R.layout.scan_edit, null))
        placeParts(resources.configuration)
        title = getString(R.string.scan_page_number, draft.pages.indexOf(page) + 1) // TalkBack says it when the screen opens.
        findViewById<TextView>(Ui.id.title).text = title
        crop = findViewById(R.id.crop)
        val corner = findViewById<TextView>(R.id.corner)
        crop.onSelect = { corner.setText(it) }
        crop.onMove = { change { page -> page.change(corners = it) } }
        crop.show(page)

        click(Ui.id.back) { finish() }
        click(R.id.done) { finish() }
        click(R.id.left) { crop.nudge(-1, 0) }
        click(R.id.right) { crop.nudge(1, 0) }
        click(R.id.up) { crop.nudge(0, -1) }
        click(R.id.down) { crop.nudge(0, 1) }
        click(R.id.turn) {
            change { it.change(turns = (it.turns + 1) % 4) }
            crop.announceForAccessibility(getString(Ui.string.turned))
        }
        findViewById<CheckBox>(R.id.black_white).run {
            isChecked = page.blackAndWhite
            setOnCheckedChangeListener { _, on -> change { it.change(blackAndWhite = on) } }
        }
        click(R.id.next) { leave(NEXT) }
        click(R.id.again) { leave(AGAIN) }
        click(R.id.delete) {
            Ask(this, R.string.scan_delete_title, getString(R.string.scan_delete_text), Ui.string.delete) { draft.delete(page.id); finish() }.show()
        }
        load()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        placeParts(config)
    }

    private fun click(button: Int, action: () -> Unit) = findViewById<View>(button).setOnClickListener { action() }

    /** Changes the page as it is now. A search that began before this screen opened can put corners on it at any time. */
    private fun change(edit: (ScanPage) -> ScanPage) {
        page = edit(draft.page(page.id) ?: return)
        draft.change(page)
        crop.show(page)
    }

    private fun leave(result: Int) {
        setResult(result, Intent().putExtra("page", page.id))
        finish()
    }

    private fun load() {
        val file = draft.photo(page.id)
        Draft.worker.execute {
            if (isDestroyed) return@execute
            val photo = Photo(file).flat(WHOLE, 0, most = 1_200_000)
            val found = look(photo)
            runOnUiThread {
                val old = page
                page = draft.page(old.id) ?: return@runOnUiThread
                crop.show(page)
                crop.photo = photo
                warn(found)
                if (!old.found && !page.corners.contentEquals(WHOLE)) say(true)
                draft.search(page.id, photo) { set ->
                    if (isDestroyed) return@search
                    page = draft.page(page.id) ?: return@search
                    crop.show(page)
                    if (set) say(true)
                }
            }
        }
    }

    private fun warn(found: Findings) {
        val sides = found.cut.map { getString(listOf(R.string.scan_side_left, R.string.scan_side_top, R.string.scan_side_right, R.string.scan_side_bottom)[it.ordinal]) }
        warnings = listOfNotNull(
            if (found.blurry) getString(R.string.scan_blurry) else null,
            when (sides.size) {
                0 -> null
                4 -> getString(R.string.scan_too_close)
                else -> getString(R.string.scan_cut_off, sides.joinToString(", "))
            },
        )
        say(false)
    }

    /** The warnings come first, and the corners after them. */
    private fun say(set: Boolean) {
        val lines = warnings + listOfNotNull(if (set) getString(R.string.scan_corners_set) else null)
        if (lines.isNotEmpty()) findViewById<TextView>(R.id.message).text = lines.joinToString("\n")
    }

    companion object {
        /** You want to take a photo of the next page. */
        const val NEXT = RESULT_FIRST_USER

        /** You want to replace the photo of this page. */
        const val AGAIN = RESULT_FIRST_USER + 1
    }
}
