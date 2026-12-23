package dev.mrwick.scanner

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.CheckBox
import android.widget.TextView
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.setScreen

/** One page: the photo with a handle on each corner of the paper. Each change is saved at once. */
class EditActivity : Activity() {
    private val draft by lazy { Draft.of(this) }
    private lateinit var page: ScanPage
    private lateinit var crop: CropView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        page = draft.page(intent.getIntExtra("page", 0)) ?: return finish()
        setScreen(layoutInflater.inflate(R.layout.edit, null))
        findViewById<TextView>(Ui.id.title).text = getString(R.string.page, draft.pages.indexOf(page) + 1)
        crop = findViewById(R.id.crop)
        val corner = findViewById<TextView>(R.id.corner)
        crop.onSelect = { corner.setText(it) }
        crop.onMove = { change(page.change(corners = it)) }
        crop.show(page)

        click(Ui.id.back) { finish() }
        click(R.id.done) { finish() }
        click(R.id.left) { crop.nudge(-1, 0) }
        click(R.id.right) { crop.nudge(1, 0) }
        click(R.id.up) { crop.nudge(0, -1) }
        click(R.id.down) { crop.nudge(0, 1) }
        click(R.id.turn) { change(page.change(turns = (page.turns + 1) % 4)) }
        findViewById<CheckBox>(R.id.black_white).run {
            isChecked = page.blackAndWhite
            setOnCheckedChangeListener { _, on -> change(page.change(blackAndWhite = on)) }
        }
        click(R.id.next) { leave(NEXT) }
        click(R.id.again) { leave(AGAIN) }
        click(R.id.delete) {
            AlertDialog.Builder(this).setTitle(R.string.delete_title).setMessage(R.string.delete_text)
                .setNegativeButton(Ui.string.cancel, null)
                .setPositiveButton(R.string.delete) { _, _ -> draft.delete(page.id); finish() }
                .show()
        }
        load()
    }

    private fun click(button: Int, action: () -> Unit) = findViewById<View>(button).setOnClickListener { action() }

    private fun change(new: ScanPage) {
        page = new
        draft.change(new)
        crop.show(new)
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
                crop.photo = photo
                warn(found)
            }
        }
    }

    private fun warn(found: Findings) {
        val sides = found.cut.map { getString(listOf(R.string.side_left, R.string.side_top, R.string.side_right, R.string.side_bottom)[it.ordinal]) }
        val warnings = listOfNotNull(
            if (found.blurry) getString(R.string.blurry) else null,
            when (sides.size) {
                0 -> null
                4 -> getString(R.string.too_close)
                else -> getString(R.string.cut_off, sides.joinToString(", "))
            },
        )
        if (warnings.isNotEmpty()) findViewById<TextView>(R.id.message).text = warnings.joinToString("\n")
    }

    companion object {
        /** You want to take a photo of the next page. */
        const val NEXT = RESULT_FIRST_USER

        /** You want to replace the photo of this page. */
        const val AGAIN = RESULT_FIRST_USER + 1
    }
}
