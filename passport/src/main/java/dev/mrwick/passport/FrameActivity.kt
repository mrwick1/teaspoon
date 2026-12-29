package dev.mrwick.passport

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import dev.mrwick.files.Recents
import dev.mrwick.files.chooseFolder
import dev.mrwick.files.fingerprint
import dev.mrwick.files.folder
import dev.mrwick.files.nameOf
import dev.mrwick.files.needsFolder
import dev.mrwick.files.savePhoto
import dev.mrwick.files.savedIn
import dev.mrwick.files.share
import dev.mrwick.photos.Photo
import dev.mrwick.photos.WHOLE
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.addChoice
import dev.mrwick.ui.choiceList
import dev.mrwick.ui.placeParts
import dev.mrwick.ui.setScreen
import java.io.File
import java.time.LocalDate

/** The photo in the frame. The app puts the head between the lines, you correct it, and then you save the photo or a sheet of copies. */
class FrameActivity : Activity() {
    private lateinit var size: Size
    private lateinit var frame: FrameView
    private var photo: Bitmap? = null // A small copy for the screen.
    private var across = 0 // The dots of the real photo.
    private lateinit var crop: Crop // In dots of the small copy.
    private var face: Face? = null
    private val signature get() = size.head == null
    private var moved = false
    private var saving = false
    private var photoSaved = false
    private var saved: Uri? = null // The last thing that you saved: the photo or a sheet.
    private var savedText = ""
    private var afterFolder: (() -> Unit)? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        // Android ended the app after you saved. The start screen shows what you saved.
        if (state?.getBoolean("saved") == true || !photoFile.exists()) return finish()
        val place = intent.getIntExtra("place", 0)
        size = sizes().getOrNull(place) ?: ownSize?.size(this) ?: return finish()
        setScreen(layoutInflater.inflate(R.layout.frame, null))
        placeParts(resources.configuration)
        title = size.name
        findViewById<TextView>(Ui.id.title).text = title
        findViewById<View>(Ui.id.back).setOnClickListener { finish() }
        frame = findViewById(R.id.frame)
        frame.onMove = ::onMoved
        frame.onRest = ::refresh
        nudge(R.id.left, 1, 0)
        nudge(R.id.right, -1, 0)
        nudge(R.id.up, 0, 1)
        nudge(R.id.down, 0, -1)
        zoom(R.id.closer, 1 / 1.03f)
        zoom(R.id.farther, 1.03f)
        findViewById<View>(R.id.save).setOnClickListener { if (photoSaved) finish() else withFolder(::savePhoto) }
        findViewById<View>(R.id.sheet).setOnClickListener { askPaper() }
        findViewById<View>(R.id.share).setOnClickListener { share() }
        load(state?.getFloatArray("crop"))
        refresh()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putBoolean("saved", saved != null)
        if (photo != null) out.putFloatArray("crop", floatArrayOf(crop.left, crop.top, crop.width))
    }

    override fun onDestroy() {
        if (isFinishing) worker.execute { photoFile.delete() } // Your face stays only as long as we need it.
        super.onDestroy()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        placeParts(config)
    }

    private fun tell(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()

    /** Shows the photo, and finds the head. [old] is where you left the photo before Android ended the app. */
    private fun load(old: FloatArray?) = worker.execute {
        val (whole, small) = try {
            Photo(photoFile).let { it to it.flat(WHOLE, 0, 1_500_000) }
        } catch (e: Exception) {
            return@execute runOnUiThread { tell(getString(R.string.no_photo)); finish() }
        } catch (e: OutOfMemoryError) {
            return@execute runOnUiThread { tell(getString(R.string.no_photo)); finish() }
        }
        val found = if (signature) null else findFace(small) // A signature has no head and no wall.
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            photo = small
            across = whole.width
            crop = Crop(small.width.toFloat(), small.height.toFloat(), size)
            face = found
            if (old != null) {
                crop.set(old[0], old[1], old[2])
                moved = true
            } else if (found != null) crop.place(found)
            frame.show(small, size, crop)
            refresh()
        }
    }

    // Move

    private fun onMoved() {
        moved = true
        if (saved == null) return
        saved = null // What you see is not what you saved any more.
        photoSaved = false
        refresh()
    }

    private fun nudge(button: Int, x: Int, y: Int) = change(button) { crop.move(x * crop.width / 100, y * crop.height / 100) }

    private fun zoom(button: Int, by: Float) = change(button) { crop.zoom(by) }

    private fun change(button: Int, action: () -> Unit) = findViewById<View>(button).setOnClickListener {
        if (photo == null || saving) return@setOnClickListener
        action()
        onMoved()
        frame.invalidate()
        refresh()
    }

    // The screen

    private fun refresh() {
        val ready = photo != null && !saving
        val message = message()
        findViewById<TextView>(R.id.message).run { if (text.toString() != message) text = message } // A screen reader says each new text.
        findViewById<View>(R.id.moves).visibility = if (saved == null) View.VISIBLE else View.GONE
        findViewById<View>(R.id.share).visibility = if (saved == null) View.GONE else View.VISIBLE
        frame.isEnabled = !saving
        findViewById<Button>(R.id.sheet).run {
            visibility = if (size.wide > 0) View.VISIBLE else View.GONE
            isEnabled = ready
            alpha = if (ready) 1f else 0.4f
        }
        findViewById<Button>(R.id.save).run {
            setText(if (saving) R.string.saving else if (photoSaved) Ui.string.done else if (signature) R.string.save_signature else R.string.save)
            isEnabled = ready
            alpha = if (ready) 1f else 0.4f
        }
    }

    private fun message(): String {
        val photo = photo ?: return getString(if (signature) R.string.opening_signature else R.string.opening)
        if (saved != null) return savedText
        if (signature) return getString(if (crop.width * across / photo.width < size.width * 0.7f) R.string.blurry_signature else R.string.signature_fit)
        val problems = mutableListOf<Int>()
        if (crop.width * across / photo.width < size.width * 0.7f) problems += R.string.blurry
        when (wallOf(photo, crop)) {
            Wall.DARK -> problems += R.string.wall_dark
            Wall.UNEVEN -> problems += R.string.wall_uneven
            Wall.COLORED -> problems += R.string.wall_colored
            Wall.GOOD -> Unit
        }
        problems += headText()
        return problems.joinToString(" ") { getString(it) }
    }

    /** What to do now. For a person who cannot see the lines, it also says how to move the photo. */
    private fun headText(): Int {
        val face = face ?: return R.string.no_face
        val photo = photo!!
        val head = size.head!!
        val share = (face.chin - face.crown) * photo.height / crop.height
        val chin = (face.chin * photo.height - crop.top) / crop.height - size.top - size.aim
        val side = (face.middle * photo.width - crop.left) / crop.width - 0.5f
        val wrong = when {
            share > head.endInclusive + 0.02f -> R.string.head_big
            share < head.start - 0.02f -> R.string.head_small
            chin > 0.05f -> R.string.head_low
            chin < -0.05f -> R.string.head_high
            side > 0.06f -> R.string.head_right
            side < -0.06f -> R.string.head_left
            else -> null
        }
        // If the app could not put the head there itself, the photo has no more room on that side.
        return if (moved) wrong ?: R.string.head_good else if (wrong == null) R.string.check else R.string.no_room
    }

    // Save and share

    /** On a phone before Android 10, you choose a folder first. */
    private fun withFolder(action: () -> Unit) {
        if (!needsFolder || folder != null) return action()
        Ask(this, R.string.folder_title, getString(R.string.folder_text), R.string.folder_choose) {
            afterFolder = action
            startActivityForResult(chooseFolder, 0)
        }.show()
    }

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val chosen = data?.data ?: return
        contentResolver.takePersistableUriPermission(chosen, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        folder = chosen
        if (photo != null) afterFolder?.invoke()
    }

    private fun savePhoto() = save(getString(R.string.file_name, size.name, LocalDate.now().toString()), isPhoto = true) { made, to ->
        writeJpeg(made, to, size.dotsPerInch, size.most, size.least)
    }

    private fun askPaper() {
        val ask = Ask(this, R.string.paper_title, getString(R.string.paper_text), Ui.string.done) {}
        ask.yes.visibility = View.GONE // A tap on a paper is the answer.
        val list = choiceList()
        for ((paper, name) in listOf(Paper.PHOTO to R.string.paper_photo, Paper.A4 to R.string.paper_a4)) {
            val sheet = Sheet(size, paper)
            if (sheet.places.isEmpty()) continue
            val copies = sheet.places.size
            addChoice(list, getString(name), resources.getQuantityString(R.plurals.paper_copies, copies, copies)) {
                ask.dismiss()
                withFolder { saveSheet(sheet, getString(name)) }
            }
        }
        if (list.childCount == 0) return tell(getString(R.string.paper_small))
        ask.add(list)
        ask.show()
    }

    private fun saveSheet(sheet: Sheet, paper: String) = save(getString(R.string.sheet_name, size.name, paper, LocalDate.now().toString()), isPhoto = false) { made, to ->
        val page = draw(sheet, made)
        try { writeJpeg(page, to, 300) } finally { page.recycle() }
    }

    /** Cuts the photo, gives it to [write], and saves the file that comes out. */
    private fun save(name: String, isPhoto: Boolean, write: (Bitmap, File) -> Boolean) {
        saving = true
        refresh()
        val corners = crop.corners
        val list = Recents(this)
        worker.execute {
            val file = File(cacheDir, "new.jpg")
            var tooBig = false
            var uri: Uri? = null
            var bytes = 0L
            try {
                val made = cut(Photo(photoFile), corners, size)
                try {
                    if (write(made, file)) uri = savePhoto(file, "$name.jpg") else tooBig = true
                    bytes = file.length()
                    if (uri != null) remember(list, file, uri, made)
                } finally {
                    made.recycle()
                }
            } catch (e: Exception) { // No space, or the folder is gone.
            } catch (e: OutOfMemoryError) {
            }
            file.delete()
            val done = uri
            runOnUiThread {
                saving = false
                if (done != null) {
                    saved = done
                    photoSaved = photoSaved || isPhoto
                    val place = savedIn?.let { getString(R.string.saved_in, it) } ?: getString(R.string.saved_in_folder)
                    savedText = getString(if (!isPhoto) R.string.saved_sheet else if (signature) R.string.saved_signature else R.string.saved_photo, Formatter.formatShortFileSize(this, bytes), place)
                } else if (tooBig) tell(getString(if (signature) R.string.too_big_signature else R.string.too_big))
                else {
                    tell(getString(R.string.cannot_save))
                    folder = null // It may be gone, so ask again.
                }
                if (!isDestroyed) refresh()
            }
        }
    }

    private fun remember(list: Recents, file: File, uri: Uri, picture: Bitmap) = try {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use {
            val key = fingerprint(it)
            list.add(key, nameOf(uri), uri, 1, false, it, ours = true)
            list.setPreview(key, picture)
        }
    } catch (e: Exception) { // The photo is safe. Only the list does not have it.
    }

    private fun share() {
        if (!share(listOfNotNull(saved), "image/jpeg")) tell(getString(Ui.string.cannot_share))
    }
}
