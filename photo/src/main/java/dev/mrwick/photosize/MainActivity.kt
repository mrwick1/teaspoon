package dev.mrwick.photosize

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.widget.Toast
import dev.mrwick.files.Recents
import dev.mrwick.files.byName
import dev.mrwick.files.chosen
import dev.mrwick.files.clipOf
import dev.mrwick.ui.Ask
import dev.mrwick.ui.R as Ui
import dev.mrwick.ui.Row
import dev.mrwick.ui.StartScreen
import dev.mrwick.ui.setScreen
import java.text.DecimalFormat

/** More photos at a time would be too much for one intent. */
const val MOST_PHOTOS = 100

/** The start screen: the photos that you saved, and the button to choose photos. */
class MainActivity : Activity() {
    private lateinit var start: StartScreen
    private val saved by lazy { Recents(this) }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        start = StartScreen(this, heading = R.string.saved_heading, empty = R.string.empty, button = R.string.choose)
        start.button.setOnClickListener { startActivityForResult(choosePhotos(), 0) }
        start.clear.setOnClickListener {
            Ask(this, R.string.clear_title, getString(R.string.clear_text), Ui.string.clear) { saved.clear(); showSaved() }.show()
        }
        setScreen(start)
    }

    private fun showSaved(): Unit = start.show(saved.all().map { item ->
        Row(
            item.name, sizeText(item.size), saved.preview(item.key), locked = false, progress = null,
            open = { openPhoto(item.uri) },
            remove = { saved.remove(item.uri); showSaved() },
        )
    })

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val uris = data?.chosen().orEmpty()
        if (uris.size > MOST_PHOTOS) Toast.makeText(applicationContext, getString(R.string.too_many, MOST_PHOTOS), Toast.LENGTH_LONG).show()
        if (uris.isNotEmpty()) byName(uris) {
            val photos = Intent(this, PhotosActivity::class.java).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            photos.clipData = clipOf(it.take(MOST_PHOTOS))
            startActivity(photos)
        }
    }

    override fun onResume() {
        super.onResume()
        showSaved()
        start.showNewest()
    }
}

/** Shows [photo] in the photo app of the phone. */
fun Activity.openPhoto(photo: Uri) = try {
    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(photo, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
} catch (e: RuntimeException) { // No app for photos, or the photo is gone.
    Toast.makeText(applicationContext, R.string.cannot_open, Toast.LENGTH_LONG).show()
}

/** Android's photo picker, or the file picker on phones that do not have it. Both give us only the photos that you choose. */
private fun choosePhotos() = if (Build.VERSION.SDK_INT >= 33) {
    Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*").putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, minOf(MOST_PHOTOS, MediaStore.getPickImagesMaxLimit()))
} else {
    Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*").putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
}

/** Such as 198 KB or 3.2 MB. Here 1 KB is 1000 bytes. So the photo also fits where 1 KB is 1024 bytes. */
fun Context.sizeText(bytes: Long): String = if (bytes < 1_000_000) getString(R.string.kb, (bytes / 1000).coerceAtLeast(1))
else getString(R.string.mb, DecimalFormat("0.#").format(bytes / 1_000_000.0))
