package dev.mrwick.passport

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.format.Formatter
import android.text.style.StyleSpan
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import dev.mrwick.files.Recents
import dev.mrwick.files.cameraPhoto
import dev.mrwick.files.chosen
import dev.mrwick.files.takePhoto
import dev.mrwick.files.viewPhoto
import dev.mrwick.photos.Photo
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.Row
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.setScreen
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.roundToInt

private const val CAMERA = 0
private const val CHOOSE = 1
private const val UK_RULES = "https://www.gov.uk/photos-for-passports"

/** One thing at a time, because a weak phone does not have the memory for two photos. */
val worker: ExecutorService = Executors.newSingleThreadExecutor()

/** The photo that you work on. */
val Activity.photoFile get() = File(filesDir, "photo")

/** The start screen: the photos that you saved, and the button for a new one. It asks for the size first, and then for the photo. */
class MainActivity : Activity() {
    private lateinit var start: StartScreen
    private val saved by lazy { Recents(this) }
    private var place = 0 // The size that you chose, as its place in sizes(). The place after the last one is your own size.

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        place = state?.getInt("place") ?: 0
        start = StartScreen(this, heading = R.string.saved_heading, empty = R.string.empty, button = R.string.new_photo)
        start.button.setOnClickListener { askSize() }
        start.clear.setOnClickListener {
            Ask(this, R.string.clear_title, getString(R.string.clear_text), Ui.string.clear) { saved.clear(); showSaved() }.show()
        }
        setScreen(start)
    }

    override fun onSaveInstanceState(out: Bundle) { // Android can end the app while the camera is open.
        super.onSaveInstanceState(out)
        out.putInt("place", place)
    }

    private fun tell(text: Int) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()

    private fun showSaved(): Unit = start.show(saved.all().map { item ->
        Row(
            item.name, Formatter.formatShortFileSize(this, item.size), saved.preview(item.key), locked = false, progress = null,
            open = { if (!viewPhoto(item.uri)) tell(R.string.cannot_open) },
            remove = { saved.remove(item.uri); showSaved() },
        )
    })

    override fun onResume() {
        super.onResume()
        showSaved()
        start.showNewest()
    }

    // The size

    private fun askSize() {
        val ask = Ask(this, R.string.size_title, "", Ui.string.done) {}
        ask.yes.visibility = View.GONE // A tap on a size is the answer.
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        fun add(name: String, about: String, action: () -> Unit) {
            val button = layoutInflater.inflate(R.layout.size, list, false) as Button
            button.text = SpannableStringBuilder(name).apply {
                setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                append("\n").append(about)
            }
            button.setOnClickListener { ask.dismiss(); action() }
            list.addView(button)
        }
        sizes().forEachIndexed { i, size -> add(size.name, about(size)) { place = i; askPhoto(size) } }
        add(getString(R.string.uk), getString(R.string.uk_about), ::tellUk)
        add(getString(R.string.own), getString(R.string.own_about), ::askOwnSize)
        ask.add(list)
        ask.show()
    }

    /** Such as "35 × 45 mm, 630 × 810 dots, up to 250 kB". */
    private fun about(size: Size) = listOfNotNull(
        if (size.wide > 50) getString(R.string.two_inches) else if (size.wide > 0) getString(R.string.mm, size.wide.roundToInt(), size.high.roundToInt()) else null,
        getString(R.string.dots, size.width, size.height),
        if (size.most < Int.MAX_VALUE) getString(R.string.up_to, Formatter.formatShortFileSize(this, size.most.toLong())) else null,
    ).joinToString(", ")

    /** The office there wants the whole photo, so the best help is to say so. */
    private fun tellUk() = Ask(this, R.string.uk_title, getString(R.string.uk_text), R.string.uk_rules, Ui.string.privacy_close) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UK_RULES)))
        } catch (e: RuntimeException) { // There is no browser.
            tell(R.string.no_browser)
        }
    }.show()

    private fun askOwnSize() {
        val ask = Ask(this, R.string.own_title, getString(R.string.own_text), R.string.own_use) {}
        val view = layoutInflater.inflate(R.layout.own, null)
        val fields = listOf(R.id.width, R.id.height, R.id.kb).map { view.findViewById<EditText>(it) }
        val units = listOf(R.id.unit_mm, R.id.unit_dots).map { view.findViewById<Button>(it) }
        fun typed() = OwnSize(number(fields[0]), number(fields[1]), units[0].isSelected, if (fields[2].text.isEmpty()) 0 else number(fields[2])).takeIf { it.valid }
        fun check() = ask.yes.run {
            isEnabled = typed() != null
            alpha = if (isEnabled) 1f else 0.4f
        }
        fun unit(chosen: Int) {
            units.forEachIndexed { i, it -> it.isSelected = i == chosen }
            check()
        }
        val last = ownSize
        if (last != null) listOf(last.width, last.height, last.kb).forEachIndexed { i, it -> if (it > 0) fields[i].setText("$it") }
        units.forEachIndexed { i, it -> it.setOnClickListener { unit(i) } }
        unit(if (last?.mm == false) 1 else 0)
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = check()
            override fun afterTextChanged(text: Editable?) = Unit
        }
        fields.forEach { it.addTextChangedListener(watcher) }
        ask.yes.setOnClickListener {
            val size = typed() ?: return@setOnClickListener
            ask.dismiss()
            ownSize = size
            place = sizes().size
            askPhoto(size.size(this))
        }
        ask.add(view)
        ask.show()
    }

    /** A number that is too long or missing is not valid as a size. */
    private fun number(field: EditText) = field.text.toString().toIntOrNull() ?: -1

    // The photo

    private fun askPhoto(size: Size) {
        val text = listOfNotNull(size.warning?.let(::getString), getString(R.string.tips)).joinToString("\n\n")
        val ask = Ask(this, R.string.photo_title, text, R.string.take, R.string.choose) {
            if (!takePhoto(CAMERA)) tell(R.string.no_camera)
        }
        ask.findViewById<Button>(Ui.id.ask_no).setOnClickListener {
            ask.dismiss()
            startActivityForResult(choosePhoto(), CHOOSE)
        }
        ask.show()
    }

    /** Android's photo picker, or the file picker on phones that do not have it. Both give us only the photo that you choose. */
    private fun choosePhoto() = if (Build.VERSION.SDK_INT >= 33) Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*")
    else Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uri = data?.chosen()?.firstOrNull()
        if (request == CAMERA && result != RESULT_OK) cameraPhoto.delete()
        else if (request == CAMERA) open { check(cameraPhoto.renameTo(photoFile)) }
        else if (uri != null) open { contentResolver.openInputStream(uri)!!.use { from -> photoFile.outputStream().use { from.copyTo(it) } } }
    }

    /** Puts the photo in its place with [get], and shows it in the frame. */
    private fun open(get: () -> Unit) {
        val chosen = place
        worker.execute {
            val opened = runCatching { get(); Photo(photoFile) }.isSuccess
            if (!opened) photoFile.delete()
            runOnUiThread {
                if (!opened) tell(R.string.no_photo)
                else if (!isDestroyed) startActivity(Intent(this, FrameActivity::class.java).putExtra("place", chosen))
            }
        }
    }
}
